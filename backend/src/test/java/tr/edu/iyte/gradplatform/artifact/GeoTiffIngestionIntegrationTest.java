package tr.edu.iyte.gradplatform.artifact;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.execution.DefaultPreparationProvider;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.ingestion.InvalidGeoTiffException;
import tr.edu.iyte.gradplatform.plugin.processing.MockEngine;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class GeoTiffIngestionIntegrationTest {
    @TempDir
    static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("iyte.artifacts.root", root::toString);
    }

    @LocalServerPort
    private int port;
    @Autowired
    private ArtifactService service;
    @Autowired
    private ArtifactRepository repository;
    @Autowired
    private PluginRegistry registry;
    @Autowired
    private PluginInvoker invoker;
    @Autowired
    private JsonMapper mapper;
    @Autowired
    private JdbcTemplate jdbc;

    private final List<UUID> published = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        published.forEach(id -> {
            jdbc.update("DELETE FROM artifact WHERE preview_of = ?", id);
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", id);
        });
    }

    @Test
    void interruptedMockDelayPreservesInterruptAndPublishesNothing(@TempDir Path directory) throws Exception {
        var source = ingest(upload(Files.readAllBytes(GeoTiffFixture.copyTo(directory))));
        var engine = new MockEngine(new CapabilityCatalogue(), 30_000);
        var inputs = Map.of("sourceRaster", source);
        var access = new ScopedArtifactAccess(service, engine.descriptor(), inputs);
        var before = objectCount();
        Thread.currentThread().interrupt();
        try {
            var failure = assertThrows(IOException.class, () ->
                    invoker.invoke(engine, inputs, Map.of(), access, ignored -> {}));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(before, objectCount());
    }

    @Test
    void defaultEnginePublishesIndependentDeterministicCopies(@TempDir Path directory,
                                                              @Autowired DefaultPreparationProvider provider)
            throws Exception {
        var bytes = Files.readAllBytes(GeoTiffFixture.copyTo(directory));
        var source = ingest(upload(bytes));
        assertEquals(new PluginId("mock-engine"), provider.id());
        var engine = registry.find(provider.id()).orElseThrow();
        var inputs = Map.of("sourceRaster", source);
        var access = new ScopedArtifactAccess(service, engine.descriptor(), inputs);
        assertThrows(IllegalArgumentException.class, () -> access.inputRasterMetadata("preparedRaster"));
        assertThrows(IllegalArgumentException.class, () ->
                invoker.invoke(engine, inputs, Map.of("delayMs", 100), access, ignored -> {}));
        for (int i = 0; i < 2; i++) {
            var scope = new ScopedArtifactAccess(service, engine.descriptor(), inputs);
            var prepared = invoker.invoke(engine, inputs, Map.of(), scope, ignored -> {}).get("preparedRaster");
            assertFalse(published.contains(prepared.artifactId().value()));
            published.add(prepared.artifactId().value());
            assertEquals(PREPARED_RASTER, prepared.type());
            assertEquals(source.digest(), prepared.digest());
            assertEquals(source.metadata(), prepared.metadata());
            var metadata = service.metadata(prepared.artifactId());
            assertEquals(service.metadata(source.artifactId()).raster(), metadata.raster());
            assertTrue(metadata.hasPreview());
            try (var input = service.open(prepared, PREPARED_RASTER)) {
                assertArrayEquals(bytes, input.readAllBytes());
            }
        }
    }

    @Test
    void uploadAndRegisteredIngestionCreateIndependentArtifacts(@TempDir Path directory, TestReporter report)
            throws Exception {
        var bytes = Files.readAllBytes(GeoTiffFixture.copyTo(directory));
        var upload = upload(bytes);
        assertNull(repository.find(upload.artifactId()).orElseThrow().raster());
        assertEquals("scene.tif", upload.metadata().get("originalFilename"));
        var source = ingest(upload);
        assertNotEquals(upload.artifactId(), source.artifactId());
        assertEquals(SOURCE_RASTER, source.type());
        assertEquals("a9a20ccfe558deda5dc895bb3414dfdb482f6d3d4290726fa13d24e7ae289407", upload.digest());
        assertEquals(upload.digest(), source.digest());
        report.publishEntry(Map.of("uploadId", upload.artifactId().value().toString(),
                "sourceId", source.artifactId().value().toString()));
        assertEquals("EPSG:4326", source.metadata().get("crs"));
        var raster = repository.find(source.artifactId()).orElseThrow().raster();
        assertEquals(4, raster.width());
        assertEquals(3, raster.height());
        assertEquals(List.of("green", "red", "NIR"), raster.bandNames());
        assertEquals(65535.0, raster.noData());
        assertEquals(4326, raster.srid());
        assertArrayEquals(new double[]{26.60, 38.29, 26.64, 38.35},
                new double[]{raster.west(), raster.south(), raster.east(), raster.north()}, 1e-12);
        assertEquals(upload, service.resolve(upload.artifactId(), UPLOADED_GEOTIFF));
        for (var ref : List.of(upload, source)) {
            try (var input = service.open(ref, ref.type())) {
                assertArrayEquals(bytes, input.readAllBytes());
            }
        }
    }

    @Test
    void servesNorthUpPngAndGeographicMetadataWithoutChangingRaster(@TempDir Path directory) throws Exception {
        var bytes = Files.readAllBytes(GeoTiffFixture.copyTo(directory));
        var upload = upload(bytes);
        var source = ingest(upload);
        var id = source.artifactId();
        var auxiliary = repository.findPreview(id).orElseThrow();
        assertNotEquals(id, auxiliary.id());
        assertTrue(repository.find(auxiliary.id()).isEmpty());
        assertEquals(404, get(auxiliary.id(), "").statusCode());
        System.out.printf("M2 fixture upload=%s source=%s preview=%s%n",
                upload.artifactId().value(), id.value(), auxiliary.id().value());

        var response = get(id, "");
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        var body = mapper.readTree(response.body());
        assertEquals(id.value().toString(), body.get("artifactId").asString());
        assertEquals("SOURCE_RASTER", body.get("type").asString());
        assertEquals("image/tiff", body.get("mediaType").asString());
        assertEquals(source.digest(), body.get("digest").asString());
        assertEquals("/api/artifacts/" + id.value() + "/preview", body.get("previewUrl").asString());
        assertFalse(body.toString().contains(root.toString()));
        assertFalse(body.toString().contains("storageKey"));
        assertFalse(body.toString().contains(auxiliary.id().value().toString()));
        var raster = mapper.treeToValue(body.get("raster"), RasterMetadata.class);
        assertEquals(4326, raster.srid());
        assertArrayEquals(new double[]{26.60, 38.29, 26.64, 38.35},
                new double[]{raster.west(), raster.south(), raster.east(), raster.north()}, 1e-12);

        var png = get(id, "/preview");
        assertEquals(200, png.statusCode());
        assertEquals("image/png", png.headers().firstValue("Content-Type").orElseThrow());
        var image = ImageIO.read(new ByteArrayInputStream(png.body()));
        assertNotNull(image);
        assertEquals(4, image.getWidth());
        assertEquals(3, image.getHeight());
        assertEquals(0xff000000, image.getRGB(0, 0));
        assertEquals(0xff4d4d4d, image.getRGB(3, 0));
        assertEquals(0xffcccccc, image.getRGB(0, 2));
        assertEquals(0xffffffff, image.getRGB(2, 2));
        assertEquals(0, image.getRGB(3, 2));
        try (var input = service.open(source, SOURCE_RASTER)) {
            assertArrayEquals(bytes, input.readAllBytes());
        }
    }

    @Test
    void missingAndCorruptPreviewsNeverReturnScientificBytes(@TempDir Path directory) throws Exception {
        var upload = upload(Files.readAllBytes(GeoTiffFixture.copyTo(directory)));
        assertEquals(404, get(ArtifactId.generate(), "").statusCode());
        assertEquals(404, get(upload.artifactId(), "/preview").statusCode());
        var info = mapper.readTree(get(upload.artifactId(), "").body());
        assertTrue(info.get("previewUrl").isNull());
        var source = ingest(upload);
        var preview = repository.findPreview(source.artifactId()).orElseThrow();
        Path file = root.resolve("objects").resolve(preview.storageKey());
        var bytes = Files.readAllBytes(file);
        bytes[0] ^= 1;
        Files.write(file, bytes);
        var corrupted = get(source.artifactId(), "/preview");
        assertEquals(409, corrupted.statusCode());
        assertTrue(mapper.readTree(get(source.artifactId(), "").body()).get("previewUrl").isNull());
        assertEquals("DIGEST_MISMATCH", mapper.readTree(corrupted.body()).get("detail").asString());
        Files.delete(file);
        var missing = get(source.artifactId(), "/preview");
        assertEquals(404, missing.statusCode());
        assertTrue(mapper.readTree(get(source.artifactId(), "").body()).get("previewUrl").isNull());
        assertFalse(mapper.readTree(missing.body()).toString().contains(root.toString()));
        assertEquals(source, service.resolve(source.artifactId(), SOURCE_RASTER));
    }

    private HttpResponse<byte[]> get(ArtifactId id, String suffix) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + port + "/api/artifacts/" + id.value() + suffix);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    @Test
    void invalidContentFailsOnlyDuringIngestionAndPreservesUpload(@TempDir Path directory) throws Exception {
        var fixture = Files.readAllBytes(GeoTiffFixture.copyTo(directory));
        // The pinned little-endian fixture stores the geographic CRS in the third GeoKey.
        var wrongCrs = ByteBuffer.wrap(fixture.clone()).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(4326, wrongCrs.getShort(594));
        wrongCrs.putShort(594, (short) 3857);
        var brokenTags = ByteBuffer.wrap(fixture.clone()).order(ByteOrder.LITTLE_ENDIAN);
        brokenTags.putInt(brokenTags.getInt(4) + 6, Integer.MAX_VALUE);
        for (byte[] bytes : List.of(new byte[]{1, 2, 3}, Arrays.copyOf(fixture, fixture.length - 1),
                wrongCrs.array(), brokenTags.array())) {
            var upload = upload(bytes);
            long before = objectCount();
            var failure = assertThrows(InvalidGeoTiffException.class, () -> ingest(upload));
            assertEquals("INVALID_GEOTIFF", failure.getMessage());
            assertEquals(before, objectCount());
            assertEquals(upload, service.resolve(upload.artifactId(), UPLOADED_GEOTIFF));
        }
    }

    @Test
    void emptyUploadIsRejectedBeforePublication() throws Exception {
        long before = objectCount();
        assertEquals(400, post(new byte[0]).statusCode());
        assertEquals(before, objectCount());
    }

    @Test
    void uploadLimitMatchesTheIngestionLimit() throws Exception {
        int limit = 1024 * 1024;
        assertEquals(limit, upload(new byte[limit]).sizeBytes());
        long before = objectCount();
        assertEquals(413, post(new byte[limit + 1]).statusCode());
        assertEquals(before, objectCount());
    }

    private long objectCount() throws IOException {
        if (!Files.exists(root.resolve("objects"))) {
            return 0;
        }
        try (var files = Files.list(root.resolve("objects"))) {
            return files.count();
        }
    }

    private DataReference ingest(DataReference upload) throws IOException {
        var plugin = registry.find(new PluginId("generic-geotiff-ingestor")).orElseThrow();
        assertInstanceOf(DataIngestor.class, plugin);
        assertTrue(registry.byCategory(PluginCategory.DATA_INGESTOR).contains(plugin));
        var inputs = Map.of("upload", upload);
        var access = new ScopedArtifactAccess(service, plugin.descriptor(), inputs);
        assertThrows(IllegalArgumentException.class, () -> access.openInput("sourceRaster"));
        assertThrows(IllegalArgumentException.class, () -> access.publish("upload", "image/tiff", Map.of(), out -> fail()));
        var outputs = invoker.invoke(plugin, inputs, Map.of(), access, ignored -> {});
        var source = outputs.get("sourceRaster");
        published.add(source.artifactId().value());
        return source;
    }

    private DataReference upload(byte[] bytes) throws Exception {
        var response = post(bytes);
        assertEquals(201, response.statusCode(), response.body());
        var body = mapper.readTree(response.body());
        var id = UUID.fromString(body.get("artifactId").asString());
        published.add(id);
        assertEquals(2, body.size());
        assertEquals("UPLOADED_GEOTIFF", body.get("type").asString());
        return service.resolve(new ArtifactId(id), UPLOADED_GEOTIFF);
    }

    private HttpResponse<String> post(byte[] bytes) throws Exception {
        var body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofString("--iyte\r\nContent-Disposition: form-data; name=\"file\"; "
                        + "filename=\"../../scene.tif\"\r\nContent-Type: image/tiff\r\n\r\n"),
                HttpRequest.BodyPublishers.ofByteArray(bytes),
                HttpRequest.BodyPublishers.ofString("\r\n--iyte--\r\n"));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/uploads"))
                .header("Content-Type", "multipart/form-data; boundary=iyte").POST(body).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
