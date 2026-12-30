package tr.edu.iyte.gradplatform.plugin.registry;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;

class PluginLifecycleTest {
    private static ProcessingEngine engine(String id) {
        var engine = mock(ProcessingEngine.class);
        var descriptor = RegistryFixtures.engine(id).descriptor();
        when(engine.descriptor()).thenReturn(descriptor);
        return engine;
    }

    private static AnnotationConfigApplicationContext context(ProcessingEngine... engines) {
        var context = new AnnotationConfigApplicationContext();
        context.register(CapabilityCatalogue.class, PluginRegistry.class, PluginInvoker.class,
                TypeCompatibilityService.class);
        for (int i = 0; i < engines.length; i++) {
            var engine = engines[i];
            context.registerBean("engine" + i, ProcessingEngine.class, () -> engine);
        }
        return context;
    }

    @Test
    void validatesEveryDescriptorBeforeInitializingAnyPlugin() throws Exception {
        var first = engine("alpha");
        var duplicate = engine("alpha");
        try (var context = context(first, duplicate)) {
            var failure = assertThrows(BeansException.class, context::refresh);
            assertTrue(failure.getMostSpecificCause().getMessage().contains("Duplicate plugin ID"));
        }
        for (var plugin : List.of(first, duplicate)) {
            verify(plugin, never()).initialize();
            verify(plugin, never()).onShutdown();
        }
    }

    @Test
    void initializesInIdOrderAndShutsDownOnceInReverseOrder() throws Exception {
        var first = engine("alpha");
        var second = engine("beta");
        var order = inOrder(first, second);
        try (var context = context(second, first)) {
            context.refresh();
            order.verify(first).initialize();
            order.verify(second).initialize();
            verify(first, never()).onShutdown();
            verify(second, never()).onShutdown();
        }
        order.verify(second).onShutdown();
        order.verify(first).onShutdown();
        for (var plugin : List.of(first, second)) {
            verify(plugin).initialize();
            verify(plugin).onShutdown();
        }
    }

    @Test
    void startupFailureRollsBackOnlyInitializedPluginsEvenIfCleanupFails() throws Exception {
        var first = engine("alpha");
        var second = engine("beta");
        var failing = engine("gamma");
        var later = engine("omega");
        var cause = new IOException("Cannot initialize");
        doThrow(cause).when(failing).initialize();
        doThrow(new IOException("Cannot close")).when(second).onShutdown();

        try (var context = context(later, failing, second, first)) {
            var failure = assertThrows(BeansException.class, context::refresh);
            assertSame(cause, failure.getMostSpecificCause());
            assertFalse(context.isActive());
        }
        var order = inOrder(first, second, failing);
        order.verify(first).initialize();
        order.verify(second).initialize();
        order.verify(failing).initialize();
        order.verify(second).onShutdown();
        order.verify(first).onShutdown();
        verify(failing, never()).onShutdown();
        verify(later, never()).initialize();
        verify(later, never()).onShutdown();
    }

    @Test
    void laterSpringFailureAlsoClosesInitializedPlugins() throws Exception {
        var engine = engine("alpha");
        try (var context = context(engine)) {
            context.registerBean("broken", Object.class, () -> {
                context.getBean(PluginRegistry.class);
                throw new IllegalStateException("Later failure");
            });
            var failure = assertThrows(BeansException.class, context::refresh);
            assertEquals("Later failure", failure.getMostSpecificCause().getMessage());
        }
        verify(engine).initialize();
        verify(engine).onShutdown();
    }

    @Test
    void rechecksReadinessOnBoundInstanceWithoutChangingDiscoveryOrSubstituting() throws IOException {
        var engine = engine("alpha");
        var alternative = engine("beta");
        var access = mock(ArtifactAccess.class);
        var inputs = Map.of("sourceRaster", reference(DataType.SOURCE_RASTER));
        var outputs = Map.of("preparedRaster", reference(DataType.PREPARED_RASTER));
        when(engine.readiness()).thenReturn(PluginReadiness.available());
        when(engine.execute(anyMap(), anyMap(), any())).thenReturn(outputs);

        try (var context = context(engine, alternative)) {
            context.refresh();
            var registry = context.getBean(PluginRegistry.class);
            var invoker = context.getBean(PluginInvoker.class);
            var descriptor = engine.descriptor();
            var bound = registry.find(descriptor.id()).orElseThrow();
            assertTrue(bound.readiness().ready());

            when(engine.readiness()).thenReturn(PluginReadiness.unavailable("Storage offline"));
            var failure = assertThrows(PluginUnavailableException.class,
                    () -> invoker.invoke(bound, inputs, Map.of(), access, ignored -> {}));
            assertTrue(failure.getMessage().contains("alpha"));
            assertTrue(failure.getMessage().contains("Storage offline"));
            verify(engine, never()).execute(anyMap(), anyMap(), any());
            verify(alternative, never()).execute(anyMap(), anyMap(), any());
            verifyNoInteractions(access);
            assertSame(descriptor, bound.descriptor());
            assertSame(bound, registry.find(descriptor.id()).orElseThrow());
            assertEquals(List.of(engine, alternative), registry.providers(RASTER_PREPARE));

            when(engine.readiness()).thenReturn(PluginReadiness.available());
            assertEquals(outputs, invoker.invoke(bound, inputs, Map.of(), access, ignored -> {}));
            verify(engine).execute(anyMap(), anyMap(), any());
        }
    }

    @Test
    void simplePluginsAreReadyByDefaultAndUnavailableStatusRequiresAReason() {
        assertEquals(PluginReadiness.available(), RegistryFixtures.engine("simple").readiness());
        assertThrows(IllegalArgumentException.class, () -> PluginReadiness.unavailable(null));
        assertThrows(IllegalArgumentException.class, () -> PluginReadiness.unavailable(" "));
        assertThrows(IllegalArgumentException.class, () -> new PluginReadiness(true, "Offline"));
    }

    private static DataReference reference(DataType type) {
        return new DataReference(ArtifactId.generate(), type, "image/tiff", 1, "SHA-256", "ab".repeat(32), Map.of());
    }
}
