package tr.edu.iyte.gradplatform.plugin.contract;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PluginInvokerTest {
    private final PluginInvoker invoker = new PluginInvoker(new TypeCompatibilityService());
    private final List<PortDefinition> ports = new ArrayList<>(List.of(
            new PortDefinition("source", PortDirection.INPUT, DataType.SOURCE_RASTER, true),
            new PortDefinition("result", PortDirection.OUTPUT, DataType.PREPARED_RASTER, true)));
    private final Set<CapabilityId> capabilities = new HashSet<>(Set.of(new CapabilityId("test.copy")));
    private final PluginDescriptor descriptor = new PluginDescriptor(
            new PluginId("test-copy"), new PluginVersion("1.0.0"), "Copy", "Test copy engine",
            PluginCategory.PROCESSING_ENGINE, ports, capabilities, new ParameterSchema(Map.of(
                    "step", new ParameterDefinition(ParameterType.INTEGER, false, 10, Set.of(), 1.0, 99.0))));

    private static DataReference reference(DataType type) {
        return new DataReference(ArtifactId.generate(), type, "image/tiff", 1, "SHA-256", "ab".repeat(32), Map.of());
    }

    @Test
    void descriptorSnapshotsPortsAndCapabilities() {
        ports.clear();
        capabilities.clear();
        assertEquals(2, descriptor.ports().size());
        assertEquals(Set.of(new CapabilityId("test.copy")), descriptor.capabilities());
        assertThrows(UnsupportedOperationException.class, descriptor.ports()::clear);
        assertThrows(UnsupportedOperationException.class, descriptor.capabilities()::clear);
    }

    @Test
    void rejectsBadBindingsAndSettingsBeforeExecution() throws IOException {
        var engine = mock(ProcessingEngine.class);
        when(engine.descriptor()).thenReturn(descriptor);
        var access = mock(ArtifactAccess.class);
        var source = reference(DataType.SOURCE_RASTER);
        for (var inputs : List.of(Map.<String, DataReference>of(), Map.of("source", source, "extra", source),
                Map.of("source", reference(DataType.UPLOADED_GEOTIFF)))) {
            assertThrows(IllegalArgumentException.class,
                    () -> invoker.invoke(engine, inputs, Map.of(), access, ignored -> {}));
        }
        assertThrows(IllegalArgumentException.class,
                () -> invoker.invoke(engine, Map.of("source", source), Map.of("step", 100), access, ignored -> {}));
        verify(engine, never()).execute(anyMap(), anyMap(), any());
        verifyNoInteractions(access);
    }

    @Test
    void rejectsMissingUndeclaredAndIncorrectlyTypedOutputs() throws IOException {
        var engine = mock(ProcessingEngine.class);
        when(engine.descriptor()).thenReturn(descriptor);
        when(engine.readiness()).thenReturn(PluginReadiness.available());
        var source = reference(DataType.SOURCE_RASTER);
        var result = reference(DataType.PREPARED_RASTER);
        for (var outputs : List.of(Map.<String, DataReference>of(), Map.of("result", result, "extra", result),
                Map.of("result", source))) {
            when(engine.execute(anyMap(), anyMap(), any())).thenReturn(outputs);
            assertThrows(IllegalArgumentException.class, () -> invoker.invoke(engine, Map.of("source", source),
                    Map.of(), mock(ArtifactAccess.class), ignored -> {}));
        }
    }

    @Test
    void onlyForwardsIncreasingIntermediateProgress() {
        var reports = new ArrayList<Integer>();
        var context = new ExecutionContext(null, mock(ArtifactAccess.class), reports::add);
        assertThrows(IllegalArgumentException.class, () -> context.reportProgress(0));
        context.reportProgress(1);
        context.reportProgress(1);
        context.reportProgress(99);
        assertThrows(IllegalArgumentException.class, () -> context.reportProgress(98));
        assertThrows(IllegalArgumentException.class, () -> context.reportProgress(100));
        assertEquals(List.of(1, 99), reports);
    }

    @Test
    void concurrentCallsOnOneInstanceKeepInputsSettingsArtifactsAndProgressIsolated() throws Exception {
        var engine = new CopyEngine(descriptor);
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> exercise(engine, barrier, Map.of(), 10));
            var second = executor.submit(() -> exercise(engine, barrier, Map.of("step", 70), 70));
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
        assertSame(descriptor, engine.descriptor());
    }

    private DataReference exercise(ProcessingEngine engine, CyclicBarrier barrier, Map<String, Integer> settings,
                          int expectedStep) throws IOException {
        var source = reference(DataType.SOURCE_RASTER);
        var result = reference(DataType.PREPARED_RASTER);
        var reports = new ArrayList<Integer>();
        var access = mock(ArtifactAccess.class);
        when(access.openInput("source")).thenAnswer(call -> {
            barrier.await(5, TimeUnit.SECONDS);
            return new ByteArrayInputStream(new byte[]{(byte) expectedStep});
        });
        when(access.publish(eq("result"), eq("image/tiff"), eq(Map.of("from", source.artifactId().value().toString())),
                any())).thenAnswer(call -> {
            var bytes = new ByteArrayOutputStream();
            call.getArgument(3, ContentWriter.class).writeTo(bytes);
            assertArrayEquals(new byte[]{(byte) expectedStep}, bytes.toByteArray());
            return result;
        });

        var outputs = invoker.invoke(engine, Map.of("source", source), settings, access, reports::add);
        assertEquals(Map.of("result", result), outputs);
        assertEquals(List.of(expectedStep, 99), reports);
        assertThrows(UnsupportedOperationException.class, outputs::clear);
        return outputs.get("result");
    }

    private record CopyEngine(PluginDescriptor descriptor) implements ProcessingEngine {
        @Override
        public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                  ExecutionContext context) throws IOException {
            assertThrows(UnsupportedOperationException.class, inputs::clear);
            assertThrows(UnsupportedOperationException.class, settings::clear);
            try (var input = context.artifacts().openInput("source")) {
                context.reportProgress((int) settings.get("step"));
                var metadata = Map.of("from", inputs.get("source").artifactId().value().toString());
                var result = context.artifacts().publish("result", "image/tiff", metadata, input::transferTo);
                context.reportProgress(99);
                return new HashMap<>(Map.of("result", result));
            }
        }
    }
}
