package tr.edu.iyte.gradplatform.plugin.registry;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.BeansException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.*;
import static tr.edu.iyte.gradplatform.plugin.registry.RegistryFixtures.*;

class PluginStartupTest {
    private static AnnotationConfigApplicationContext context() {
        var context = new AnnotationConfigApplicationContext();
        context.register(CapabilityCatalogue.class, PluginRegistry.class);
        return context;
    }

    @Test
    void startsWithoutMandatoryImplementations() {
        try (var context = context()) {
            context.refresh();
            assertTrue(context.getBean(PluginRegistry.class).all().isEmpty());
        }
    }

    @Test
    void springRegistrationOrderDoesNotSelectAProvider() {
        var first = engine("alpha");
        var second = engine("beta");
        var beans = List.of(first, second);
        for (var order : List.of(beans, beans.reversed())) {
            try (var context = context()) {
                context.registerBean("one", ProcessingEngine.class, order::getFirst);
                context.registerBean("two", ProcessingEngine.class, order::getLast);
                context.refresh();
                var registry = context.getBean(PluginRegistry.class);
                assertEquals(beans, registry.all());
                assertEquals(beans, registry.providers(RASTER_PREPARE));
                assertSame(first, registry.find(first.descriptor().id()).orElseThrow());
            }
        }
    }

    static Stream<Arguments> invalidBeans() {
        return Stream.of(
                invalid("Duplicate plugin ID", () -> engine("existing")),
                invalid("Missing plugin descriptor", () -> new Engine(null)),
                invalid("Invalid plugin identifier", () -> engine("bad id")),
                invalid("Expected plugin version", () -> new Engine(new PluginDescriptor(new PluginId("bad"),
                        new PluginVersion("v1"), "Bad", "Invalid version", PROCESSING_ENGINE, PORTS, Set.of(), EMPTY))),
                invalid("display name", () -> new Tool(new PluginDescriptor(new PluginId("bad"),
                        new PluginVersion("1.0.0"), " ", "Blank name", ANALYSIS_TOOL, PORTS, Set.of(), EMPTY))),
                invalid("Inconsistent plugin category", () -> new Tool(engine("mismatch").descriptor())),
                invalid("Inconsistent plugin category", () -> new Ambiguous(engine("ambiguous").descriptor())),
                invalid("Missing [INPUT]", () -> tool(List.of(OUTPUT))),
                invalid("Missing [OUTPUT]", () -> tool(List.of(INPUT))),
                invalid("Duplicate port", () -> tool(List.of(INPUT, INPUT, OUTPUT))),
                invalid("Invalid port name", () -> tool(List.of(
                        new PortDefinition("bad name", PortDirection.INPUT, DataType.SOURCE_RASTER, true), OUTPUT))),
                invalid("Parameter names", () -> new Tool(new PluginDescriptor(new PluginId("bad"),
                        new PluginVersion("1.0.0"), "Bad", "Invalid schema", ANALYSIS_TOOL, PORTS, Set.of(),
                        new ParameterSchema(Map.of(" ", delay()))))),
                invalid("Invalid capability identifier", () -> new Engine(descriptor("bad", PROCESSING_ENGINE,
                        PORTS, Set.of(new CapabilityId("bad id"))))),
                invalid("Unknown capability", () -> new Engine(descriptor("bad", PROCESSING_ENGINE,
                        PORTS, Set.of(new CapabilityId("unknown"))))),
                invalid("Expected PROCESSING_ENGINE", () -> new Tool(descriptor("bad", ANALYSIS_TOOL,
                        PORTS, Set.of(RASTER_PREPARE)))),
                invalid("Incompatible ports", () -> new Engine(descriptor("bad", PROCESSING_ENGINE,
                        List.of(INPUT, new PortDefinition("wrong", PortDirection.OUTPUT, DataType.PREPARED_RASTER, true)),
                        Set.of(RASTER_PREPARE)))),
                invalid("Incompatible workflow parameters", () -> new Engine(new PluginDescriptor(new PluginId("bad"),
                        new PluginVersion("1.0.0"), "Bad", "Exposed delay", PROCESSING_ENGINE, PORTS,
                        Set.of(RASTER_PREPARE), new ParameterSchema(Map.of("delayMs", delay())))))
        );
    }

    private static Arguments invalid(String message, Supplier<Plugin> bean) {
        return arguments(message, bean);
    }

    private static Tool tool(List<PortDefinition> ports) {
        return new Tool(descriptor("tool", ANALYSIS_TOOL, ports, Set.of()));
    }

    private static ParameterDefinition delay() {
        return new ParameterDefinition(ParameterType.INTEGER, false, 0, Set.of(), 0.0, 500.0);
    }

    @ParameterizedTest(name = "{index} - {0}")
    @MethodSource("invalidBeans")
    void invalidBeanAbortsStartupEvenAlongsideValidProvider(String message, Supplier<Plugin> bean) {
        try (var context = context()) {
            context.registerBean("valid", ProcessingEngine.class, () -> engine("existing"));
            context.registerBean("invalid", Plugin.class, bean);
            var failure = assertThrows(BeansException.class, context::refresh);
            assertInstanceOf(IllegalArgumentException.class, failure.getMostSpecificCause());
            assertTrue(failure.getMostSpecificCause().getMessage().contains(message), failure::getMessage);
            assertFalse(context.isActive());
        }
    }
}
