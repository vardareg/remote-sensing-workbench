package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.RasterMetadata;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.artifact.ArtifactAccessException.Reason.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;

@SpringBootTest
class ArtifactStoreIntegrationTest {

    @TempDir
    static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("iyte.artifacts.root", () -> root.toString());
    }

    @Autowired
    private ArtifactService service;

    @Autowired
    private ArtifactRepository repository;

    @Autowired
    private ArtifactStore store;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JsonMapper mapper;

    private final Map<String, String> metadata = Map.of("testRun", UUID.randomUUID().toString());

    @AfterEach
    void cleanPublishedRows() {
        jdbc.update("""
                DELETE FROM artifact WHERE preview_of IN
                    (SELECT artifact_id FROM artifact WHERE metadata ->> 'testRun' = ?)
                """, metadata.get("testRun"));
        jdbc.update("DELETE FROM artifact WHERE metadata ->> 'testRun' = ?", metadata.get("testRun"));
    }

    @Test
    void publishesClosedFixtureWithDigestAndRasterMetadata(@TempDir Path directory) throws IOException {
        Path source = GeoTiffFixture.copyTo(directory);
        var raster = RasterMetadata.northUp(4326, 4, 3, List.of("green", "red", "NIR"),
                65535.0, 26.60, 38.35, 0.01, 0.02);
        var ref = service.publish(SOURCE_RASTER, "image/tiff", metadata, raster, out -> Files.copy(source, out));

        assertEquals(ref, service.resolve(ref.artifactId(), SOURCE_RASTER));
        try (var input = service.open(ref, SOURCE_RASTER)) {
            assertArrayEquals(Files.readAllBytes(source), input.readAllBytes());
        }
        assertEquals(730, ref.sizeBytes());
        assertEquals("SHA-256", ref.digestAlgorithm());
        assertEquals("a9a20ccfe558deda5dc895bb3414dfdb482f6d3d4290726fa13d24e7ae289407", ref.digest());
        assertEquals(metadata, ref.metadata());
        var entry = repository.find(ref.artifactId()).orElseThrow();
        assertEquals(ref, entry.reference());
        assertEquals(raster, entry.raster());
        assertEquals(-1, Files.mismatch(source, root.resolve("objects").resolve(entry.storageKey())));
    }

    @Test
    void failedPreviewInsertRollsBackCanonicalRow() {
        var id = ArtifactId.generate();
        var ref = new DataReference(id, SOURCE_RASTER, "image/tiff", 730, "SHA-256", "ab".repeat(32), metadata);
        var raster = RasterMetadata.northUp(4326, 4, 3, List.of("green", "red", "NIR"),
                65535.0, 26.60, 38.35, 0.01, 0.02);
        var entry = new ArtifactRepository.Entry(ref, id.value().toString(), raster);
        // Force the second insert to violate the unique storage-key constraint.
        var collision = new ArtifactRepository.Payload(ArtifactId.generate(), entry.storageKey(),
                100, "SHA-256", "cd".repeat(32));
        assertThrows(DataIntegrityViolationException.class, () -> repository.insertWithPreview(entry, collision));
        assertTrue(repository.find(id).isEmpty());
        assertTrue(repository.findPreview(id).isEmpty());
    }

    @Test
    void rejectedJsonMetadataLeavesNoResolvableRow() throws IOException {
        Path objects = Files.createDirectories(root.resolve("objects"));
        List<Path> before;
        try (var files = Files.list(objects)) {
            before = files.toList();
        }
        // PostgreSQL jsonb rejects a NUL character even when escaped in JSON.
        var invalid = Map.of("testRun", metadata.get("testRun"), "label", "invalid\0label");
        assertThrows(DataIntegrityViolationException.class, () ->
                service.publish(UPLOADED_GEOTIFF, "image/tiff", invalid, null, output -> output.write(42)));

        try (var files = Files.list(objects)) {
            var added = files.filter(file -> !before.contains(file)).toList();
            assertEquals(1, added.size());
            Path orphan = added.getFirst();
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(orphan));
            var id = new ArtifactId(UUID.fromString(orphan.getFileName().toString()));
            assertTrue(repository.find(id).isEmpty());
            assertFailure(NOT_FOUND, () -> service.resolve(id, UPLOADED_GEOTIFF));
        }
    }

    @Test
    void existingTargetSurvivesFinalizationCollision() throws IOException {
        var id = ArtifactId.generate();
        String key;
        try (var staged = store.stage(out -> out.write(42))) {
            key = staged.finish(id);
        }
        try (var staged = store.stage(out -> out.write(99))) {
            assertThrows(FileAlreadyExistsException.class, () -> staged.finish(id));
        }
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(root.resolve("objects").resolve(key)));
    }

    @Test
    void concurrentIdenticalUploadsHaveIndependentObjectsAndRecords() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> publishDuring(barrier));
            var second = executor.submit(() -> publishDuring(barrier));
            var a = first.get(15, TimeUnit.SECONDS);
            var b = second.get(15, TimeUnit.SECONDS);
            assertNotEquals(a.artifactId(), b.artifactId());
            assertEquals(a.digest(), b.digest());
            var left = verifyUpload(a);
            var right = verifyUpload(b);
            assertFalse(Files.isSameFile(left, right));
        }
    }

    private DataReference publishDuring(CyclicBarrier barrier) throws IOException {
        return service.publish(UPLOADED_GEOTIFF, "image/tiff", metadata, null, output -> {
            output.write(1);
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM artifact WHERE metadata ->> 'testRun' = ?",
                    Integer.class, metadata.get("testRun")));
            try {
                barrier.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } catch (BrokenBarrierException | TimeoutException e) {
                throw new IOException(e);
            }
            output.write(2);
        });
    }

    private Path verifyUpload(DataReference ref) throws IOException {
        var entry = repository.find(ref.artifactId()).orElseThrow();
        assertEquals(ref, entry.reference());
        Path object = root.resolve("objects").resolve(entry.storageKey());
        assertArrayEquals(new byte[]{1, 2}, Files.readAllBytes(object));
        return object;
    }

    @Test
    void resolvesByIdAndChecksEveryClaimAgainstTheCatalogue() throws IOException {
        var ref = upload("input.tif", 42);
        var id = ref.artifactId();
        assertEquals(ref, service.resolve(id, UPLOADED_GEOTIFF));
        assertEquals(ref, service.resolve(ref, UPLOADED_GEOTIFF));
        assertFailure(TYPE_MISMATCH, () -> service.resolve(id, SOURCE_RASTER));
        assertFailure(NOT_FOUND, () -> service.resolve(ArtifactId.generate(), UPLOADED_GEOTIFF));

        var claims = List.of(
                new DataReference(id, SOURCE_RASTER, ref.mediaType(), 1, "SHA-256", ref.digest(), ref.metadata()),
                new DataReference(id, ref.type(), "image/png", 1, "SHA-256", ref.digest(), ref.metadata()),
                new DataReference(id, ref.type(), ref.mediaType(), 2, "SHA-256", ref.digest(), ref.metadata()),
                new DataReference(id, ref.type(), ref.mediaType(), 1, "SHA-512", ref.digest(), ref.metadata()),
                new DataReference(id, ref.type(), ref.mediaType(), 1, "SHA-256", "00".repeat(32), ref.metadata()),
                new DataReference(id, ref.type(), ref.mediaType(), 1, "SHA-256", ref.digest(), Map.of()));
        for (var claim : claims) {
            assertFailure(CONFLICTING_REFERENCE, () -> service.resolve(claim, UPLOADED_GEOTIFF));
            assertFailure(CONFLICTING_REFERENCE, () -> service.open(claim, UPLOADED_GEOTIFF));
        }
    }

    @Test
    void filenamesRemainDisplayOnlyAndPublicJsonContainsNoStorageDetails() throws IOException {
        var first = upload("scene.tif", 1);
        for (String filename : List.of("scene.tif", "../../scene.tif", "C:\\private\\scene.tif",
                root.resolve("scene.tif").toString())) {
            var next = upload(filename, 2);
            assertNotEquals(first.artifactId(), next.artifactId());
            assertEquals("scene.tif", next.metadata().get("originalFilename"));
            var resolved = service.resolve(next.artifactId(), UPLOADED_GEOTIFF);
            String json = mapper.writeValueAsString(resolved);
            assertFalse(json.contains("storageKey"));
            assertFalse(json.contains(root.toString()));
            assertFalse(json.contains(".staging"));
            assertFalse(json.contains("objects/"));
            assertFalse(json.contains(".."));
            assertFalse(json.contains("private"));
            assertEquals(next, mapper.readValue(json, DataReference.class));
            try (var input = service.open(next, UPLOADED_GEOTIFF)) {
                assertArrayEquals(new byte[]{2}, input.readAllBytes());
            }
        }
        try (var input = service.open(first, UPLOADED_GEOTIFF)) {
            assertArrayEquals(new byte[]{1}, input.readAllBytes());
        }
        assertFalse(Files.exists(root.resolve("scene.tif")));
    }

    @Test
    void rechecksBytesBeforeEveryReadEvenAfterSuccessfulResolution() throws IOException {
        var ref = upload("scene.tif", 42);
        var resolved = service.resolve(ref.artifactId(), UPLOADED_GEOTIFF);
        Path file = payload(ref);
        Files.write(file, new byte[]{43});
        assertFailure(DIGEST_MISMATCH, () -> service.open(resolved, UPLOADED_GEOTIFF));
        assertFailure(DIGEST_MISMATCH, () -> service.resolve(ref.artifactId(), UPLOADED_GEOTIFF));
        Files.write(file, new byte[0]);
        assertFailure(SIZE_MISMATCH, () -> service.open(resolved, UPLOADED_GEOTIFF));
        Files.delete(file);
        assertFailure(MISSING_PAYLOAD, () -> service.open(resolved, UPLOADED_GEOTIFF));
        assertFailure(MISSING_PAYLOAD, () -> service.resolve(ref.artifactId(), UPLOADED_GEOTIFF));
    }

    @Test
    void rejectsUnsupportedCatalogueAlgorithmBeforeReading() throws IOException {
        var ref = upload("input.tif", 42);
        jdbc.update("UPDATE artifact SET digest_algorithm = ? WHERE artifact_id = ?",
                "unknown", ref.artifactId().value());
        assertFailure(UNSUPPORTED_DIGEST, () -> service.resolve(ref.artifactId(), UPLOADED_GEOTIFF));
    }

    @Test
    void rejectsRedirectedStorageEvenWhenContentMatches() throws IOException {
        var ref = upload("scene.tif", 42);
        var other = upload("other.tif", 42);
        Path file = payload(ref);
        Files.delete(file);
        Files.createSymbolicLink(file, payload(other));
        assertFailure(READ_FAILED, () -> service.open(ref, UPLOADED_GEOTIFF));
        jdbc.update("UPDATE artifact SET storage_key = ? WHERE artifact_id = ?",
                "../objects/" + other.artifactId().value(), ref.artifactId().value());
        assertFailure(INVALID_STORAGE_KEY, () -> service.resolve(ref, UPLOADED_GEOTIFF));
    }

    @Test
    void verifiedStreamKeepsTheCheckedFileOpen() throws IOException {
        var ref = upload("scene.tif", 42);
        Path file = payload(ref);
        try (var input = service.open(ref, UPLOADED_GEOTIFF)) {
            Files.move(file, file.resolveSibling(file.getFileName() + ".old"));
            Files.write(file, new byte[]{43});
            assertArrayEquals(new byte[]{42}, input.readAllBytes());
        }
        assertFailure(DIGEST_MISMATCH, () -> service.open(ref, UPLOADED_GEOTIFF));
    }

    private DataReference upload(String filename, int value) throws IOException {
        return service.publish(UPLOADED_GEOTIFF, "image/tiff",
                Map.of("testRun", metadata.get("testRun"), "originalFilename", filename), null,
                out -> out.write(value));
    }

    private Path payload(DataReference ref) {
        return root.resolve("objects").resolve(repository.find(ref.artifactId()).orElseThrow().storageKey());
    }

    private void assertFailure(ArtifactAccessException.Reason reason, Executable operation) {
        var failure = assertThrows(ArtifactAccessException.class, operation);
        assertEquals(reason, failure.reason());
        assertFalse(failure.getMessage().contains(root.toString()));
    }
}
