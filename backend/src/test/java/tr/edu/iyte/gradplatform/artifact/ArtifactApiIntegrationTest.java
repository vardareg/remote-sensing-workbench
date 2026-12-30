package tr.edu.iyte.gradplatform.artifact;

import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.plugins.tiff.BaselineTIFFTagSet;
import javax.imageio.plugins.tiff.GeoTIFFTagSet;
import javax.imageio.plugins.tiff.TIFFDirectory;
import javax.imageio.plugins.tiff.TIFFField;
import javax.imageio.plugins.tiff.TIFFTag;
import javax.imageio.plugins.tiff.TIFFTagSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.GeoTiffIO;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static javax.imageio.plugins.tiff.GeoTIFFTagSet.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class ArtifactApiIntegrationTest {
    @TempDir
    static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("iyte.artifacts.root", root::toString);
    }

    @LocalServerPort int port;
    @Autowired ArtifactService artifacts;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<UUID> created = new ArrayList<>();
    private final Map<String, String> metadata = Map.of("testRun", UUID.randomUUID().toString());

    @AfterEach
    void cleanup() {
        http.close();
        for (UUID id : created) {
            jdbc.update("DELETE FROM artifact WHERE preview_of = ?", id);
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", id);
        }
    }

    private byte[] fixtureBytes() throws Exception {
        try (var stream = GeoTiffFixture.class.getResourceAsStream("/fixtures/green-red-nir.tif")) {
            assertNotNull(stream);
            return stream.readAllBytes();
        }
    }

    private DataReference publishSource(byte[] bytes, List<String> bands) throws Exception {
        var raster = RasterMetadata.northUp(4326, 4, 3, bands, 65535.0, 26.60, 38.35, 0.01, 0.02);
        var ref = artifacts.publish(DataType.SOURCE_RASTER, "image/tiff", metadata, raster, out -> out.write(bytes));
        created.add(ref.artifactId().value());
        return ref;
    }

    private DataReference publishDerivedSingleBand() throws Exception {
        var sourceImage = GeoTiffIO.read(new ByteArrayInputStream(fixtureBytes()));
        var sourceTags = TIFFDirectory.createFromMetadata(sourceImage.getMetadata());
        var model = new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_GRAY),
                false, false, Transparency.OPAQUE, DataBuffer.TYPE_FLOAT);
        var writable = model.createCompatibleWritableRaster(4, 3);
        float[] samples = {
                -0.4f, -0.1f, 0.2f, 0.6f,
                -0.2f, 0.0f, 0.35f, 0.72f,
                0.1f, 0.45f, 0.8f, -9999f
        };
        writable.setSamples(0, 0, 4, 3, 0, samples);

        var tags = new TIFFDirectory(new TIFFTagSet[]{
                BaselineTIFFTagSet.getInstance(), GeoTIFFTagSet.getInstance()}, null);
        for (int id : List.of(TAG_MODEL_PIXEL_SCALE, TAG_MODEL_TIE_POINT, TAG_GEO_KEY_DIRECTORY,
                TAG_GEO_DOUBLE_PARAMS, TAG_GEO_ASCII_PARAMS)) {
            if (sourceTags.containsTIFFField(id)) {
                tags.addTIFFField(sourceTags.getTIFFField(id));
            }
        }
        tags.addTIFFField(new TIFFField(new TIFFTag("GDAL_METADATA", 42112, 1 << TIFFTag.TIFF_ASCII),
                TIFFTag.TIFF_ASCII, 1, new String[]{
                        "<GDALMetadata><Item name=\"DESCRIPTION\" sample=\"0\" role=\"description\">NDVI</Item></GDALMetadata>"
                }));
        tags.addTIFFField(new TIFFField(new TIFFTag("GDAL_NODATA", 42113, 1 << TIFFTag.TIFF_ASCII),
                TIFFTag.TIFF_ASCII, 1, new String[]{"-9999"}));

        var image = new IIOImage(new BufferedImage(model, writable, false, null), null, tags.getAsMetadata());
        var raster = RasterMetadata.northUp(4326, 4, 3, List.of("NDVI"), -9999.0, 26.60, 38.35, 0.01, 0.02);
        var ref = artifacts.publish(DataType.DERIVED_RASTER, "image/tiff", metadata, raster,
                out -> GeoTiffIO.write(image, out));
        created.add(ref.artifactId().value());
        return ref;
    }

    private DataReference publishDerivedMultiBand() throws Exception {
        var bytes = fixtureBytes();
        var raster = RasterMetadata.northUp(4326, 4, 3, List.of("green", "red", "NIR"),
                65535.0, 26.60, 38.35, 0.01, 0.02);
        var ref = artifacts.publish(DataType.DERIVED_RASTER, "image/tiff", metadata, raster, out -> out.write(bytes));
        created.add(ref.artifactId().value());
        return ref;
    }

    private DataReference publishProfile() throws Exception {
        var ref = artifacts.publish(DataType.SPECTRAL_PROFILE, "application/json", metadata, null,
                out -> out.write("{}".getBytes(UTF_8)));
        created.add(ref.artifactId().value());
        return ref;
    }

    private UUID insertOversizedDerivedRow() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO artifact (artifact_id, logical_type, media_type, size_bytes, digest_algorithm,
                    digest, storage_key, width, height, band_names, footprint)
                VALUES (?, 'DERIVED_RASTER', 'image/tiff', 1, 'SHA-256', ?, ?, 513, 512, ARRAY['NDVI'],
                    ST_GeomFromEWKT('SRID=4326;POLYGON((26.6 38.29,26.64 38.29,26.64 38.35,26.6 38.35,26.6 38.29))'))
                """, id, "ef".repeat(32), "oversized-" + id);
        created.add(id);
        return id;
    }

    private HttpResponse<byte[]> getBytes(String path, String ifNoneMatch) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (ifNoneMatch != null) {
            builder.header("If-None-Match", ifNoneMatch);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private JsonNode assertProblem(HttpResponse<byte[]> response, int expectedStatus, String expectedCode) {
        String body = new String(response.body(), UTF_8);
        assertEquals(expectedStatus, response.statusCode(), body);
        var contentType = response.headers().firstValue("Content-Type").orElse("");
        assertTrue(contentType.contains("application/problem+json"), "Expected ProblemDetail content type, got: " + contentType);
        var node = json.readTree(body);
        assertEquals(expectedStatus, node.get("status").asInt(), body);
        assertEquals(expectedCode, node.get("code").asString(), body);
        return node;
    }

    private static void assertPrivateRevalidate(HttpResponse<?> response) {
        String cc = response.headers().firstValue("Cache-Control").orElse("");
        assertTrue(cc.contains("private"), cc);
        assertTrue(cc.contains("no-cache"), cc);
        assertTrue(cc.contains("must-revalidate"), cc);
    }

    @Test
    void valuesReturnsGridEtagNotModifiedAndRejectsInvalidArtifacts() throws Exception {
        var derived = publishDerivedSingleBand();
        var source = publishSource(fixtureBytes(), List.of("green", "red", "NIR"));
        var multiBand = publishDerivedMultiBand();
        var profile = publishProfile();
        var oversized = insertOversizedDerivedRow();

        var ok = getBytes("/api/artifacts/" + derived.artifactId().value() + "/values", null);
        String okBody = new String(ok.body(), UTF_8);
        assertEquals(200, ok.statusCode(), okBody);
        assertPrivateRevalidate(ok);
        String etag = ok.headers().firstValue("ETag").orElseThrow();
        assertTrue(etag.startsWith("\"") && etag.endsWith("\""), etag);
        var body = json.readTree(okBody);
        assertEquals("NDVI", body.get("band").asString());
        assertEquals(4, body.get("width").asInt());
        assertEquals(3, body.get("height").asInt());
        assertEquals(4326, body.get("srid").asInt());
        assertEquals(12, body.get("values").size());
        assertEquals(-0.4, body.at("/values/0").asDouble(), 1e-6);
        assertEquals(0.0, body.at("/values/5").asDouble(), 1e-6);
        assertTrue(body.at("/values/11").isNull());

        var notModified = getBytes("/api/artifacts/" + derived.artifactId().value() + "/values", etag);
        assertEquals(304, notModified.statusCode());
        assertEquals(etag, notModified.headers().firstValue("ETag").orElseThrow());
        assertPrivateRevalidate(notModified);
        assertEquals(0, notModified.body().length);

        var stale = getBytes("/api/artifacts/" + derived.artifactId().value() + "/values", "\"stale\"");
        assertEquals(200, stale.statusCode());

        assertEquals(404, getBytes("/api/artifacts/" + UUID.randomUUID() + "/values", null).statusCode());
        assertEquals(409, getBytes("/api/artifacts/" + source.artifactId().value() + "/values", null).statusCode());
        assertEquals(409, getBytes("/api/artifacts/" + profile.artifactId().value() + "/values", null).statusCode());
        assertEquals(409, getBytes("/api/artifacts/" + multiBand.artifactId().value() + "/values", null).statusCode());

        var tooLarge = getBytes("/api/artifacts/" + oversized + "/values", null);
        assertProblem(tooLarge, 413, "GRID_TOO_LARGE");
    }

    @Test
    void previewSupportsDefaultBandCompositeSharedStretchAndConditionalGet() throws Exception {
        var source = publishSource(fixtureBytes(), List.of("green", "red", "NIR"));
        var profile = publishProfile();
        String base = "/api/artifacts/" + source.artifactId().value() + "/preview";

        var def = getBytes(base, null);
        assertEquals(200, def.statusCode());
        assertEquals("image/png", def.headers().firstValue("Content-Type").orElse(""));
        assertPrivateRevalidate(def);
        String defEtag = def.headers().firstValue("ETag").orElseThrow();
        var defImg = ImageIO.read(new ByteArrayInputStream(def.body()));
        assertEquals(4, defImg.getWidth());
        assertEquals(3, defImg.getHeight());

        var def304 = getBytes(base, defEtag);
        assertEquals(304, def304.statusCode());
        assertEquals(defEtag, def304.headers().firstValue("ETag").orElseThrow());
        assertPrivateRevalidate(def304);
        assertEquals(0, def304.body().length);

        assertEquals(404, getBytes("/api/artifacts/" + UUID.randomUUID() + "/preview", null).statusCode());
        assertEquals(409, getBytes("/api/artifacts/" + profile.artifactId().value() + "/preview?band=green", null).statusCode());

        // Single-band selection (case-insensitive) and shared stretch without band params (defaults to band 0)
        var nir = getBytes(base + "?band=nir", null);
        assertEquals(200, nir.statusCode());
        assertEquals(4, ImageIO.read(new ByteArrayInputStream(nir.body())).getWidth());

        var greenBand = getBytes(base + "?band=green&stretch=band", null);
        var greenShared = getBytes(base + "?band=green&stretch=shared", null);
        var sharedNoBand = getBytes(base + "?stretch=shared", null);
        var sharedSameRgb = getBytes(base + "?r=green&g=green&b=green&stretch=shared", null);
        assertEquals(200, greenBand.statusCode());
        assertEquals(200, greenShared.statusCode());
        assertEquals(200, sharedNoBand.statusCode());
        assertEquals(200, sharedSameRgb.statusCode());

        String sharedNoBandEtag = sharedNoBand.headers().firstValue("ETag").orElseThrow();
        assertNotEquals(defEtag, sharedNoBandEtag);
        assertEquals(200, getBytes(base + "?stretch=shared", defEtag).statusCode());
        assertEquals(304, getBytes(base + "?stretch=shared", sharedNoBandEtag).statusCode());

        var gbImg = ImageIO.read(new ByteArrayInputStream(greenBand.body()));
        var gsImg = ImageIO.read(new ByteArrayInputStream(greenShared.body()));
        var snbImg = ImageIO.read(new ByteArrayInputStream(sharedNoBand.body()));
        var srgbImg = ImageIO.read(new ByteArrayInputStream(sharedSameRgb.body()));
        assertNotEquals(gbImg.getRGB(1, 1), gsImg.getRGB(1, 1));
        assertEquals(gsImg.getRGB(1, 1), snbImg.getRGB(1, 1));
        assertEquals(gsImg.getRGB(1, 1), srgbImg.getRGB(1, 1));
        assertNotEquals(defImg.getRGB(1, 1), snbImg.getRGB(1, 1));

        // Composite per-band vs shared stretch (shared uses all bands in the file)
        var compBand = getBytes(base + "?r=NIR&g=red&b=green&stretch=band", null);
        var compShared = getBytes(base + "?r=NIR&g=red&b=green&stretch=shared", null);
        assertEquals(200, compBand.statusCode());
        assertEquals(200, compShared.statusCode());
        assertNotEquals(compBand.headers().firstValue("ETag").orElseThrow(),
                compShared.headers().firstValue("ETag").orElseThrow());
        var cbImg = ImageIO.read(new ByteArrayInputStream(compBand.body()));
        var csImg = ImageIO.read(new ByteArrayInputStream(compShared.body()));
        int pb = cbImg.getRGB(2, 1);
        int sh = csImg.getRGB(2, 1);
        assertEquals((pb >> 16) & 255, (pb >> 8) & 255);
        assertEquals((pb >> 8) & 255, pb & 255);
        assertTrue(((sh >> 16) & 255) > ((sh >> 8) & 255) && ((sh >> 8) & 255) > (sh & 255));
        assertEquals(0, (csImg.getRGB(3, 2) >>> 24) & 255);
    }

    @Test
    void previewRejectsInvalidPartialConflictingUnknownAndAmbiguousParamsWithoutEchoingInput() throws Exception {
        var source = publishSource(fixtureBytes(), List.of("green", "red", "NIR"));
        var ambiguousBytes = new String(fixtureBytes(), ISO_8859_1)
                .replace(">red<", ">nir<")
                .getBytes(ISO_8859_1);
        var ambiguous = publishSource(ambiguousBytes, List.of("green", "nir", "NIR"));
        String base = "/api/artifacts/" + source.artifactId().value() + "/preview";

        var badStretch = assertProblem(getBytes(base + "?stretch=secret-bad-stretch", null), 422, "INVALID_STRETCH");
        assertFalse(badStretch.toString().contains("secret-bad-stretch"));

        assertProblem(getBytes(base + "?r=red&g=green", null), 422, "INVALID_BAND");
        assertProblem(getBytes(base + "?column=0&row=0&width=1&height=1", null), 422, "INVALID_WINDOW");
        assertProblem(getBytes(base + "?width=1&height=1", null), 422, "INVALID_WINDOW");
        assertProblem(getBytes(base + "?r=red", null), 422, "INVALID_BAND");
        assertProblem(getBytes(base + "?band=green&r=red&g=green&b=NIR", null), 422, "INVALID_BAND");

        var unknownBand = assertProblem(getBytes(base + "?band=secret-band-xyz", null), 422, "INVALID_BAND");
        assertFalse(unknownBand.toString().contains("secret-band-xyz"));

        var unknownChannel = assertProblem(getBytes(base + "?r=secret-chan-xyz&g=red&b=green", null), 422, "INVALID_BAND");
        assertFalse(unknownChannel.toString().contains("secret-chan-xyz"));

        var ambig = assertProblem(getBytes("/api/artifacts/" + ambiguous.artifactId().value() + "/preview?band=Nir", null),
                422, "INVALID_BAND");
        assertFalse(ambig.toString().contains("Nir"));
    }

    @Test
    void pixelReturnsInBoundsValueAndRejectsOutOfBoundsOrNonFiniteCoordinates() throws Exception {
        var derived = publishDerivedSingleBand();
        String base = "/api/artifacts/" + derived.artifactId().value() + "/pixel";

        var ok = getBytes(base + "?longitude=26.605&latitude=38.34", null);
        String okBody = new String(ok.body(), UTF_8);
        assertEquals(200, ok.statusCode(), okBody);
        var pixel = json.readTree(okBody);
        assertEquals("NDVI", pixel.get("band").asString());
        assertEquals(0, pixel.get("column").asInt());
        assertEquals(0, pixel.get("row").asInt());
        assertEquals(-0.4, pixel.get("value").asDouble(), 1e-6);

        for (String query : List.of(
                "?longitude=26.64&latitude=38.32",
                "?longitude=26.59&latitude=38.32",
                "?longitude=26.61&latitude=38.36",
                "?longitude=26.61&latitude=38.28",
                "?longitude=NaN&latitude=38.32",
                "?longitude=Infinity&latitude=38.32",
                "?longitude=26.61&latitude=-Infinity")) {
            assertProblem(getBytes(base + query, null), 422, "INVALID_COORDINATE");
        }
    }
}
