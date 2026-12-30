package tr.edu.iyte.gradplatform.plugin.registry;

import java.util.List;
import java.util.Map;
import java.util.Set;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;

final class RegistryFixtures {
    static final PortDefinition INPUT = new PortDefinition("sourceRaster", PortDirection.INPUT,
            DataType.SOURCE_RASTER, true);
    static final PortDefinition OUTPUT = new PortDefinition("preparedRaster", PortDirection.OUTPUT,
            DataType.PREPARED_RASTER, true);
    static final List<PortDefinition> PORTS = List.of(INPUT, OUTPUT);
    static final ParameterSchema EMPTY = new ParameterSchema(Map.of());

    private RegistryFixtures() {
    }

    interface Fixture extends Plugin {
        @Override
        default Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                   ExecutionContext context) {
            throw new AssertionError("Discovery must not execute a plugin");
        }
    }

    record Engine(PluginDescriptor descriptor) implements Fixture, ProcessingEngine {}
    record Tool(PluginDescriptor descriptor) implements Fixture, AnalysisTool {}
    record Ingestor(PluginDescriptor descriptor) implements Fixture, DataIngestor {}
    record Ambiguous(PluginDescriptor descriptor) implements Fixture, ProcessingEngine, AnalysisTool {}

    static Engine engine(String id) {
        return new Engine(engineDescriptor(id));
    }

    static PluginDescriptor engineDescriptor(String id) {
        return descriptor(id, PluginCategory.PROCESSING_ENGINE, PORTS, Set.of(RASTER_PREPARE));
    }

    static PluginDescriptor descriptor(String id, PluginCategory category, List<PortDefinition> ports,
                                       Set<CapabilityId> capabilities) {
        return new PluginDescriptor(new PluginId(id), new PluginVersion("1.0.0"), "Fixture", "Registry test",
                category, ports, capabilities, EMPTY);
    }
}
