package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;

class ArtifactServiceTest {

    @TempDir
    Path root;

    private final ArtifactRepository repository = mock(ArtifactRepository.class);

    @Test
    void interruptedWriteNeverReachesFinalStorageOrCatalogue() throws IOException {
        var service = new ArtifactService(new LocalArtifactStore(root), repository);
        var interrupted = new IOException("interrupted");
        assertSame(interrupted, assertThrows(IOException.class, () ->
                service.publish(UPLOADED_GEOTIFF, "image/tiff", Map.of(), null, output -> {
                    output.write(42);
                    assertFalse(Files.exists(root.resolve("objects")));
                    verifyNoInteractions(repository);
                    throw interrupted;
                })));
        verifyNoInteractions(repository);
        assertStagingEmpty();
        assertFalse(Files.exists(root.resolve("objects")));
    }

    @Test
    void failedInsertLeavesOnlyCompleteUnreferencedBytes() throws IOException {
        var service = new ArtifactService(new LocalArtifactStore(root), repository);
        var failure = new DataAccessResourceFailureException("database unavailable");
        var retained = new AtomicReference<OutputStream>();
        doAnswer(call -> {
            ArtifactRepository.Entry entry = call.getArgument(0);
            assertThrows(IOException.class, () -> retained.get().write(99));
            assertArrayEquals(new byte[]{1, 2}, Files.readAllBytes(root.resolve("objects").resolve(entry.storageKey())));
            assertStagingEmpty();
            throw failure;
        }).when(repository).insert(any());

        assertSame(failure, assertThrows(DataAccessResourceFailureException.class, () ->
                service.publish(UPLOADED_GEOTIFF, "image/tiff", Map.of(), null, output -> {
                    retained.set(output);
                    output.write(new byte[]{1, 2});
                })));
    }

    @Test
    void missingRasterMetadataFailsBeforeWriting() {
        var store = mock(ArtifactStore.class);
        var service = new ArtifactService(store, repository);
        assertThrows(IllegalArgumentException.class, () ->
                service.publish(SOURCE_RASTER, "image/tiff", Map.of(), null, output -> fail()));
        verifyNoInteractions(store, repository);
    }

    @ParameterizedTest
    @ValueSource(strings = {".staging", "objects"})
    void rejectsRedirectedPublicationDirectories(String directory, @TempDir Path other) throws IOException {
        Files.createSymbolicLink(root.resolve(directory), other);
        var service = new ArtifactService(new LocalArtifactStore(root), repository);
        assertThrows(IOException.class, () -> service.publish(UPLOADED_GEOTIFF, "image/tiff",
                Map.of(), null, out -> out.write(42)));
        verifyNoInteractions(repository);
        try (var files = Files.list(other)) {
            assertEquals(0, files.count());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void inconsistentRasterNeverReachesFinalStorage(int width, @TempDir Path source) throws IOException {
        var fixture = GeoTiffFixture.copyTo(source);
        var raster = RasterMetadata.northUp(4326, width, 3, List.of("green"), null, 26, 38, 0.01, 0.01);
        var service = new ArtifactService(new LocalArtifactStore(root), repository);
        assertThrows(IOException.class, () -> service.publish(SOURCE_RASTER, "image/tiff",
                Map.of(), raster, out -> Files.copy(fixture, out)));
        verifyNoInteractions(repository);
        assertStagingEmpty();
        assertFalse(Files.exists(root.resolve("objects")));
    }

    private void assertStagingEmpty() throws IOException {
        try (var files = Files.list(root.resolve(".staging"))) {
            assertEquals(0, files.count());
        }
    }
}
