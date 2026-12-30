package tr.edu.iyte.gradplatform.plugin.registry;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.plugin.registry.TestRasterProviders.*;

class PluginDiscoveryIntegrationTest {
    private static AnnotationConfigApplicationContext start(Class<?>... configurations) {
        var context = new AnnotationConfigApplicationContext();
        context.register(CapabilityCatalogue.class, PluginRegistry.class, TypeCompatibilityService.class,
                PluginInvoker.class);
        context.register(configurations);
        context.refresh();
        return context;
    }

    @Test
    void discoversAndInvokesOneTestBeanById() throws IOException {
        try (var context = start(CopyConfiguration.class)) {
            var registry = context.getBean(PluginRegistry.class);
            var copy = registry.find(COPY).orElseThrow();
            assertEquals(List.of(copy), registry.all());
            assertEquals(List.of(copy), registry.providers(RASTER_PREPARE));
            assertTrue(registry.find(INVERT).isEmpty());
            assertOutput(context.getBean(PluginInvoker.class), copy, new byte[]{0, 42, -1});
        }
    }

    @Test
    void addingOnlyAConfigurationMakesBothImplementationsAvailableThroughTheSameContract() throws IOException {
        try (var context = start(InvertConfiguration.class, CopyConfiguration.class)) {
            var registry = context.getBean(PluginRegistry.class);
            var providers = registry.providers(RASTER_PREPARE);
            assertEquals(List.of(COPY, INVERT), providers.stream().map(p -> p.descriptor().id()).toList());
            assertEquals(providers, registry.byCategory(PluginCategory.PROCESSING_ENGINE));
            var invoker = context.getBean(PluginInvoker.class);
            assertOutput(invoker, providers.getFirst(), new byte[]{0, 42, -1});
            assertOutput(invoker, providers.getLast(), new byte[]{-1, -43, 0});
        }
    }

    private static void assertOutput(PluginInvoker invoker, Plugin plugin, byte[] expected) throws IOException {
        var engine = assertInstanceOf(ProcessingEngine.class, plugin);
        var artifacts = new TestArtifacts();
        var source = reference(DataType.SOURCE_RASTER, "application/octet-stream", Map.of("band", "red"),
                artifacts.samples);
        var outputs = invoker.invoke(engine, Map.of("sourceRaster", source), Map.of(), artifacts, ignored -> {});

        assertArrayEquals(expected, artifacts.bytes.toByteArray());
        assertEquals(Map.of("preparedRaster", artifacts.published), outputs);
        var result = outputs.get("preparedRaster");
        assertNotEquals(source.artifactId(), result.artifactId());
        assertEquals(DataType.PREPARED_RASTER, result.type());
        assertEquals(source.mediaType(), result.mediaType());
        assertEquals(source.metadata(), result.metadata());
    }

    private static class TestArtifacts implements ArtifactAccess {
        private final byte[] samples = {0, 42, -1};
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private DataReference published;

        @Override
        public InputStream openInput(String inputPort) {
            assertEquals("sourceRaster", inputPort);
            return new ByteArrayInputStream(samples);
        }

        @Override
        public DataReference publish(String outputPort, String mediaType, Map<String, String> metadata,
                                     ContentWriter writer) throws IOException {
            assertEquals("preparedRaster", outputPort);
            assertNull(published);
            writer.writeTo(bytes);
            published = reference(DataType.PREPARED_RASTER, mediaType, metadata, bytes.toByteArray());
            return published;
        }
    }

    private static DataReference reference(DataType type, String mediaType, Map<String, String> metadata, byte[] bytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return new DataReference(ArtifactId.generate(), type, mediaType, bytes.length, "SHA-256",
                    HexFormat.of().formatHex(digest), metadata);
        } catch (NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }
}
