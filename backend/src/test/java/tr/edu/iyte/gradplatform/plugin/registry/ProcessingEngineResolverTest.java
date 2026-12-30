package tr.edu.iyte.gradplatform.plugin.registry;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.catalogue.EditorCatalogue;
import tr.edu.iyte.gradplatform.execution.*;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.processing.MockEngine;
import tr.edu.iyte.gradplatform.plugin.processing.LightweightEngine;

import static org.assertj.core.api.Assertions.*;
import static tr.edu.iyte.gradplatform.execution.ProcessingEngineResolver.Selection.*;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.plugin.registry.RegistryFixtures.*;

class ProcessingEngineResolverTest {
    private final CapabilityCatalogue catalogue = new CapabilityCatalogue();
    private final MockEngine mock = new MockEngine(catalogue, 123);
    private final Alternative alternative = new Alternative();

    private static class Alternative implements Fixture, ProcessingEngine {
        PluginReadiness status = PluginReadiness.available();
        Map<String, Object> settings = Map.of();

        public PluginDescriptor descriptor() { return engineDescriptor("alternative"); }
        public PluginReadiness readiness() { return status; }
        public Configuration configuration() {
            var enabled = new ParameterDefinition(ParameterType.BOOLEAN, false, true, Set.of(), null, null);
            return new Configuration(new ParameterSchema(Map.of("enabled", enabled)), settings);
        }
    }

    @Test
    void rejectsAnIncompatibleDefaultAndExplicitChoiceWithoutSubstitution() {
        var lightweight = new LightweightEngine(catalogue);
        var registry = new PluginRegistry(List.of(mock, lightweight), catalogue);
        var resolver = new ProcessingEngineResolver(registry,
                new DefaultPreparationProvider(registry, catalogue, "mock-engine"));
        var product = Set.of(DataType.UPLOADED_PRODUCT);
        for (var preference : List.of(Optional.<PluginId>empty(), Optional.of(mock.descriptor().id()))) {
            assertThatThrownBy(() -> resolver.resolve(RASTER_PREPARE, preference, product))
                    .isInstanceOfSatisfying(SubmissionRejected.class,
                            error -> assertThat(error.issues().getFirst().code()).isEqualTo("INCOMPATIBLE_PROVIDER"));
        }
        var choice = Optional.of(lightweight.descriptor().id());
        assertThat(resolver.resolve(RASTER_PREPARE, choice, product).provider()).isEqualTo(choice.get());
        assertThat(resolver.resolve(RASTER_PREPARE, Optional.empty(), Set.of(DataType.UPLOADED_GEOTIFF)).provider())
                .isEqualTo(mock.descriptor().id());
    }

    @Test
    void explicitAndDefaultSelectionIgnoreRegistrationAndIdOrder() {
        var plugins = List.<Plugin>of(mock, alternative);
        for (var order : List.of(plugins, plugins.reversed())) {
            var registry = new PluginRegistry(order, catalogue);
            var defaults = new DefaultPreparationProvider(registry, catalogue, "mock-engine");
            var resolver = new ProcessingEngineResolver(registry, defaults);
            assertThat(resolver.resolve(RASTER_PREPARE, Optional.empty())).isEqualTo(
                    new ProcessingEngineResolver.Binding(RASTER_PREPARE, defaults.id(), new PluginVersion("1.0.0"),
                            DEFAULT, Map.of("delayMs", 123)));
            var chosen = resolver.resolve(RASTER_PREPARE, Optional.of(new PluginId("alternative")));
            assertThat(chosen.provider().value()).isEqualTo("alternative");
            assertThat(chosen.selection()).isEqualTo(EXPLICIT);
            assertThat(chosen.configuration()).containsExactly(entry("enabled", true));
            assertThatThrownBy(chosen.configuration()::clear).isInstanceOf(UnsupportedOperationException.class);
            assertThat(resolver.resolve(RASTER_PREPARE, Optional.of(defaults.id())).selection()).isEqualTo(EXPLICIT);
        }
    }

    @Test
    void rejectsUnknownWrongCategoryUndeclaredAndInvalidConfiguration() {
        var registry = new PluginRegistry(List.of(mock, alternative,
                new Tool(descriptor("tool", PluginCategory.ANALYSIS_TOOL, PORTS, Set.of())),
                new Engine(descriptor("other", PluginCategory.PROCESSING_ENGINE, PORTS, Set.of()))), catalogue);
        var resolver = new ProcessingEngineResolver(registry,
                new DefaultPreparationProvider(registry, catalogue, "mock-engine"));
        reject(resolver, "absent", "UNKNOWN_PROVIDER");
        reject(resolver, "tool", "WRONG_PROVIDER_CATEGORY");
        reject(resolver, "other", "UNSUPPORTED_CAPABILITY");
        alternative.settings = Map.of("enabled", "invalid");
        reject(resolver, "alternative", "INVALID_PROVIDER_CONFIGURATION");
    }

    @Test
    void catalogueRefreshesReadinessAndSelectionNeverFallsBack() {
        var registry = new PluginRegistry(List.of(mock, alternative), catalogue);
        var defaults = new DefaultPreparationProvider(registry, catalogue, "alternative");
        var resolver = new ProcessingEngineResolver(registry, defaults);
        var editor = new EditorCatalogue(registry, catalogue, new TypeCompatibilityService(), defaults);
        var before = editor.snapshot().providers();
        assertThat(before).extracting(EditorCatalogue.Provider::id).containsExactly("alternative", "mock-engine");
        assertThat(before).extracting(EditorCatalogue.Provider::defaultProvider).containsExactly(true, false);
        alternative.status = PluginReadiness.unavailable("Maintenance");
        var offline = editor.snapshot().providers().getFirst();
        assertThat(before.getFirst().ready()).isTrue();
        assertThat(offline.ready()).isFalse();
        assertThat(offline.reason()).isEqualTo("Maintenance");
        assertThat(offline.defaultProvider()).isTrue();
        reject(resolver, null, "PROVIDER_UNAVAILABLE");
        reject(new ProcessingEngineResolver(registry, new DefaultPreparationProvider(registry, catalogue, "mock-engine")),
                "alternative", "PROVIDER_UNAVAILABLE");
        assertThat(resolver.resolve(RASTER_PREPARE, Optional.of(mock.descriptor().id())).provider())
                .isEqualTo(mock.descriptor().id());
    }

    private void reject(ProcessingEngineResolver resolver, String id, String code) {
        var requested = Optional.ofNullable(id).map(PluginId::new);
        var rejection = catchThrowableOfType(SubmissionRejected.class, () -> resolver.resolve(RASTER_PREPARE, requested));
        assertThat(rejection.issues()).singleElement().satisfies(issue -> assertThat(issue.code()).isEqualTo(code));
    }
}
