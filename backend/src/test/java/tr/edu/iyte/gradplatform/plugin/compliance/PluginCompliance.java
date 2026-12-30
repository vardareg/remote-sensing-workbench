package tr.edu.iyte.gradplatform.plugin.compliance;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.plugins.tiff.TIFFImageReadParam;
import javax.imageio.stream.MemoryCacheImageInputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

@SpringBootTest
@DirtiesContext
abstract class PluginCompliance {
    @TempDir
    static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @Autowired PluginRegistry registry;
    @Autowired PluginInvoker invoker;
    @Autowired ArtifactService artifacts;
    @Autowired JdbcTemplate jdbc;

    private final ConcurrentLinkedQueue<ArtifactId> published = new ConcurrentLinkedQueue<>();

    @AfterEach
    void cleanup() {
        for (var id : published) {
            jdbc.update("DELETE FROM artifact WHERE preview_of = ?", id.value());
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", id.value());
        }
    }

    record Contract(PluginId id, PluginVersion version, PluginCategory category,
                    List<PortDefinition> ports, Set<CapabilityId> capabilities, ParameterSchema schema) {}

    record Call(Map<String, DataReference> inputs, Map<String, Object> parameters) {}

    abstract Contract contract();
    abstract Call fixture(boolean variant) throws IOException;
    abstract void verifyResult(Call call, Map<String, DataReference> outputs) throws IOException;

    Plugin plugin() {
        return registry.find(contract().id()).orElseThrow();
    }

    @Test
    void registeredDescriptorMatchesContractAndPluginIsReady() {
        var expected = contract();
        var plugin = plugin();
        var descriptor = registry.descriptor(expected.id()).orElseThrow();
        assertEquals(descriptor, plugin.descriptor());
        assertEquals(expected.id(), descriptor.id());
        assertEquals(expected.version(), descriptor.version());
        assertEquals(expected.category(), descriptor.category());
        assertTrue(expected.category().matches(plugin));
        assertTrue(registry.byCategory(expected.category()).contains(plugin));
        assertEquals(expected.ports().size(), descriptor.ports().size());
        assertEquals(Set.copyOf(expected.ports()), Set.copyOf(descriptor.ports()));
        assertEquals(expected.capabilities(), descriptor.capabilities());
        expected.capabilities().forEach(id -> assertTrue(registry.providers(id).contains(plugin)));
        assertEquals(expected.schema(), descriptor.parameterSchema());
        assertEquals(PluginReadiness.available(), PluginReadiness.check(plugin));
    }

    @Test
    void rejectsUnknownParametersAndMissingOrMistypedInputs() throws IOException {
        var call = fixture(false);
        var settings = new HashMap<>(call.parameters());
        settings.put("undeclared", 1);
        reject(call.inputs(), settings, "Unknown parameter: undeclared");
        for (var port : contract().ports()) {
            if (port.direction() != INPUT) {
                continue;
            }
            var inputs = new HashMap<>(call.inputs());
            var ref = inputs.remove(port.name());
            assertNotNull(ref, "Supply a fixture for " + port.name());
            if (port.required()) {
                reject(inputs, call.parameters(), "Missing INPUT port: " + port.name());
            }
            var wrongType = port.type() == DataType.SOURCE_RASTER ? DataType.PREPARED_RASTER : DataType.SOURCE_RASTER;
            inputs.put(port.name(), new DataReference(ref.artifactId(), wrongType, ref.mediaType(),
                    ref.sizeBytes(), ref.digestAlgorithm(), ref.digest(), ref.metadata()));
            reject(inputs, call.parameters(), "Incorrect type for INPUT port: " + port.name());
        }
    }

    private void reject(Map<String, DataReference> inputs, Map<String, Object> parameters, String message) {
        var plugin = plugin();
        var access = new ScopedArtifactAccess(artifacts, plugin.descriptor(), inputs);
        var failure = assertThrows(IllegalArgumentException.class,
                () -> invoker.invoke(plugin, inputs, parameters, access, ignored -> {}));
        assertEquals(message, failure.getMessage());
    }

    @Test
    void simultaneousCallsPublishIndependentImmutableResults() throws Exception {
        var plugin = plugin();
        var descriptor = plugin.descriptor();
        var first = fixture(false);
        var second = fixture(true);
        var barrier = new CyclicBarrier(2);
        var ids = new HashSet<ArtifactId>();
        for (var call : List.of(first, second)) {
            call.inputs().values().forEach(ref -> ids.add(ref.artifactId()));
        }
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> invoke(plugin, first, barrier));
            var right = pool.submit(() -> invoke(plugin, second, barrier));
            var a = left.get(45, TimeUnit.SECONDS);
            var b = right.get(45, TimeUnit.SECONDS);
            // A later call must leave both earlier publications readable and unchanged.
            var repeated = invoke(plugin, first, null);
            verifyPublication(first, a, ids);
            verifyPublication(second, b, ids);
            verifyPublication(first, repeated, ids);
        }
        assertEquals(descriptor, plugin.descriptor());
        assertEquals(PluginReadiness.available(), PluginReadiness.check(plugin));
    }

    private void verifyPublication(Call call, Map<String, DataReference> outputs, Set<ArtifactId> ids)
            throws IOException {
        for (var input : call.inputs().values()) {
            assertEquals(input, artifacts.resolve(input, input.type()));
        }
        for (var port : contract().ports()) {
            if (port.direction() == OUTPUT && port.required()) {
                assertTrue(outputs.containsKey(port.name()), port.name());
            }
        }
        for (var entry : outputs.entrySet()) {
            var port = contract().ports().stream()
                    .filter(p -> p.direction() == OUTPUT && p.name().equals(entry.getKey())).findFirst().orElseThrow();
            var output = entry.getValue();
            assertTrue(ids.add(output.artifactId()), "Reused artifact ID");
            assertEquals(port.type(), output.type());
            assertEquals(output, artifacts.resolve(output, port.type()));
            assertThrows(UnsupportedOperationException.class, () -> output.metadata().put("changed", "true"));
        }
        assertThrows(UnsupportedOperationException.class, outputs::clear);
        verifyResult(call, outputs);
    }

    Map<String, DataReference> invoke(Plugin plugin, Call call, CyclicBarrier barrier) throws IOException {
        var access = new PublicationAccess(new ScopedArtifactAccess(artifacts, plugin.descriptor(), call.inputs()),
                barrier);
        var outputs = invoker.invoke(java.util.UUID.randomUUID(), plugin, call.inputs(), call.parameters(),
                access, ignored -> {});
        assertEquals(access.results, outputs);
        return outputs;
    }

    // Rendezvous inside execute(), before either plugin call can publish its first output.
    private final class PublicationAccess implements ArtifactAccess {
        private final ScopedArtifactAccess delegate;
        private final CyclicBarrier barrier;
        private final Map<String, DataReference> results = new HashMap<>();

        PublicationAccess(ScopedArtifactAccess delegate, CyclicBarrier barrier) {
            this.delegate = delegate;
            this.barrier = barrier;
        }

        @Override
        public InputStream openInput(String port) throws IOException {
            return delegate.openInput(port);
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public RasterMetadata inputRasterMetadata(String port) throws IOException {
            return delegate.inputRasterMetadata(port);
        }

        @Override
        public DataReference publish(String port, String mediaType, Map<String, String> metadata,
                                     ContentWriter writer) throws IOException {
            return publish(port, mediaType, metadata, null, writer);
        }

        @Override
        public DataReference publish(String port, String mediaType, Map<String, String> metadata,
                                     RasterMetadata raster, ContentWriter writer) throws IOException {
            if (results.isEmpty() && barrier != null) {
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                } catch (BrokenBarrierException | TimeoutException failure) {
                    throw new AssertionError("Plugin calls did not overlap", failure);
                }
            }
            var ref = delegate.publish(port, mediaType, metadata, raster, writer);
            published.add(ref.artifactId());
            assertNull(results.put(port, ref));
            return ref;
        }
    }

    DataReference recordFixture(DataReference ref) {
        published.add(ref.artifactId());
        return ref;
    }

    DataReference preparedRaster(String provider, byte[] bytes) throws IOException {
        var engine = registry.find(new PluginId(provider)).orElseThrow();
        var call = new Call(Map.of("sourceRaster", sourceRaster(upload(bytes))), Map.of());
        return invoke(engine, call, null).get("preparedRaster");
    }

    DataReference sourceRaster(boolean variant) throws IOException {
        return sourceRaster(upload(variant));
    }

    private DataReference sourceRaster(DataReference upload) throws IOException {
        var ingestor = registry.find(new PluginId("generic-geotiff-ingestor")).orElseThrow();
        var call = new Call(Map.of("upload", upload), Map.of());
        return invoke(ingestor, call, null).get("sourceRaster");
    }

    byte[] fixtureBytes() throws IOException {
        try (var stream = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            assertNotNull(stream);
            return stream.readAllBytes();
        }
    }

    DataReference upload(boolean variant) throws IOException {
        var bytes = fixtureBytes();
        if (variant) {
            // First green sample in the pinned little-endian GeoTIFF strip.
            var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(1000, buffer.getShort(658));
            buffer.putShort(658, (short) 1500);
        }
        return upload(bytes);
    }

    private DataReference upload(byte[] bytes) throws IOException {
        var ref = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff", Map.of(), null,
                out -> out.write(bytes));
        published.add(ref.artifactId());
        return ref;
    }

    IIOImage reopen(DataReference ref) throws IOException {
        var reader = ImageIO.getImageReadersByFormatName("TIFF").next();
        try (var input = artifacts.open(ref, ref.type());
             var stream = new MemoryCacheImageInputStream(input)) {
            reader.setInput(stream);
            var params = (TIFFImageReadParam) reader.getDefaultReadParam();
            params.setReadUnknownTags(true);
            return reader.readAll(0, params);
        } finally {
            reader.dispose();
        }
    }

    void assertCopy(DataReference input, DataReference output) throws IOException {
        assertEquals(input.mediaType(), output.mediaType());
        assertEquals(input.digest(), output.digest());
        try (var original = artifacts.open(input, input.type());
             var copy = artifacts.open(output, output.type())) {
            assertArrayEquals(original.readAllBytes(), copy.readAllBytes());
        }
    }
}
