package tr.edu.iyte.gradplatform.plugin.registry;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.execution.DefaultPreparationProvider;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.processing.MockEngine;

import static org.assertj.core.api.Assertions.assertThat;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.*;
import static tr.edu.iyte.gradplatform.plugin.registry.RegistryFixtures.*;

class DefaultPreparationProviderTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withBean(CapabilityCatalogue.class)
            .withBean(MockEngine.class)
            .withBean(PluginRegistry.class)
            .withBean(DefaultPreparationProvider.class);

    @Test
    void missingDefaultFailsEvenWithASingleProvider() {
        fails(context, "Missing iyte.execution.default-provider");
    }

    @Test
    void unknownDefaultDoesNotFallBack() {
        fails(configured("absent"), "Unknown default provider: absent");
    }

    @Test
    void wrongCategoryFails() {
        fails(configured("tool").withBean(Tool.class, () ->
                new Tool(descriptor("tool", ANALYSIS_TOOL, PORTS, Set.of()))),
                "Default provider must be a ProcessingEngine: tool");
    }

    @Test
    void engineWithoutPreparationDeclarationFails() {
        fails(configured("other").withBean(Engine.class, () ->
                new Engine(descriptor("other", PROCESSING_ENGINE, PORTS, Set.of()))),
                "Missing capability declaration: other for raster.prepare");
    }

    @Test
    void registryRejectsIncompatibleDefaultPorts() {
        var wrong = new PortDefinition("wrong", PortDirection.OUTPUT, DataType.PREPARED_RASTER, true);
        fails(configured("broken").withBean(Engine.class, () ->
                new Engine(descriptor("broken", PROCESSING_ENGINE, List.of(INPUT, wrong), Set.of(RASTER_PREPARE)))),
                "Incompatible ports: broken for raster.prepare");
    }

    private static class OfflineEngine implements Fixture, ProcessingEngine {
        public PluginDescriptor descriptor() { return engineDescriptor("offline"); }
        public PluginReadiness readiness() { return PluginReadiness.unavailable("Maintenance"); }
    }

    @Test
    void readinessDoesNotChangeTheConfiguredDefault() {
        configured("offline").withBean(OfflineEngine.class).run(result ->
                assertThat(result.getBean(DefaultPreparationProvider.class).id()).isEqualTo(new PluginId("offline")));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 30001})
    void rejectsOutOfRangeDelay(int delay) {
        fails(configured("mock-engine").withPropertyValues("iyte.mock-engine.delay-ms=" + delay),
                "iyte.mock-engine.delay-ms must be between 0 and 30000");
    }

    private ApplicationContextRunner configured(String id) {
        return context.withPropertyValues("iyte.execution.default-provider=" + id);
    }

    private void fails(ApplicationContextRunner runner, String message) {
        runner.run(result -> assertThat(result.getStartupFailure()).rootCause().hasMessageStartingWith(message));
    }
}
