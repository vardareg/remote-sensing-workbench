package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.RasterInput;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.ingestion.GenericGeoTIFFIngestor;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;

class ScopedArtifactAccessTest {
    @TempDir Path root;
    private final ArtifactRepository repository = mock(ArtifactRepository.class);
    private final PluginDescriptor descriptor = new GenericGeoTIFFIngestor().descriptor();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void invokerRevokesRetainedAccessAndClosesUnreturnedStreams(boolean fail) throws Exception {
        var service = new ArtifactService(new LocalArtifactStore(root), repository);
        var ref = input(service);
        var inputs = Map.of("upload", ref);
        var access = new ScopedArtifactAccess(service, descriptor, inputs);
        var deferred = access.bindRaster("upload");
        var retained = new AtomicReference<InputStream>();
        var plugin = new Plugin() {
            public PluginDescriptor descriptor() { return descriptor; }

            public Map<String, DataReference> execute(Map<String, DataReference> bound, Map<String, Object> settings,
                                                       ExecutionContext context) throws IOException {
                retained.set(context.artifacts().openInput("upload"));
                assertThat(retained.get().read()).isEqualTo(42);
                if (fail) {
                    throw new IOException("stop");
                }
                return Map.of("sourceRaster", new DataReference(ArtifactId.generate(), SOURCE_RASTER,
                        "image/tiff", 1, ref.digestAlgorithm(), ref.digest(), Map.of()));
            }
        };
        var invoker = new PluginInvoker(new TypeCompatibilityService());
        var error = catchThrowable(() -> invoker.invoke(plugin, inputs, Map.of(), access, ignored -> {}));
        if (fail) {
            assertThat(error).isInstanceOf(IOException.class).hasMessage("stop");
        } else {
            assertThat(error).isNull();
        }
        assertThatThrownBy(() -> retained.get().read()).isInstanceOf(IOException.class);
        assertThatIllegalStateException().isThrownBy(() -> access.openInput("upload"));
        assertThatIllegalStateException().isThrownBy(() -> BoundRaster.resolve(deferred));
        assertThatIllegalStateException().isThrownBy(() -> access.inputRasterMetadata("upload"));
        assertThatIllegalStateException().isThrownBy(() -> access.publish("sourceRaster", "image/tiff",
                Map.of(), output -> fail("Writer reached")));
    }

    @Test
    void aPluginCannotSupplyItsOwnStorageBinding() {
        var unbound = new RasterInput() {};
        assertThatIllegalArgumentException().isThrownBy(() -> BoundRaster.resolve(unbound));
    }

    @Test
    void verifiesPortClaimAndBytesBeforeUse() throws Exception {
        var service = new ArtifactService(new LocalArtifactStore(root), repository);
        var ref = input(service);
        try (var scope = new ScopedArtifactAccess(service, descriptor, Map.of("upload", ref))) {
            assertThatIllegalArgumentException().isThrownBy(() -> scope.openInput("unbound"));
            var attempt = new java.util.concurrent.FutureTask<>(() -> scope.openInput("upload"));
            Thread.startVirtualThread(attempt);
            assertThatThrownBy(attempt::get).hasCauseInstanceOf(IllegalStateException.class);
            var path = root.resolve("objects").resolve(ref.artifactId().value().toString());
            Files.write(path, new byte[]{43});
            assertThatThrownBy(() -> scope.openInput("upload")).hasMessageContaining("DIGEST_MISMATCH");
            Files.write(path, new byte[0]);
            assertThatThrownBy(() -> scope.openInput("upload")).hasMessageContaining("SIZE_MISMATCH");
        }
        var fake = new DataReference(ref.artifactId(), ref.type(), ref.mediaType(), 0,
                ref.digestAlgorithm(), ref.digest(), ref.metadata());
        try (var scope = new ScopedArtifactAccess(service, descriptor, Map.of("upload", fake))) {
            assertThatThrownBy(() -> scope.openInput("upload")).hasMessageContaining("CONFLICTING_REFERENCE");
        }
    }

    private DataReference input(ArtifactService service) throws IOException {
        var ref = service.publish(UPLOADED_GEOTIFF, "image/tiff", Map.of(), null, out -> out.write(42));
        var entry = new ArtifactRepository.Entry(ref, ref.artifactId().value().toString(), null);
        when(repository.find(ref.artifactId())).thenReturn(Optional.of(entry));
        return ref;
    }
}
