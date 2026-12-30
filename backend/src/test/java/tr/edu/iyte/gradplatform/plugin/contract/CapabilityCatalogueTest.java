package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import tr.edu.iyte.gradplatform.model.DataType;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CapabilityCatalogueTest {
    private static final CapabilityId PREPARE = new CapabilityId("raster.prepare");
    private static final PortDefinition SOURCE =
            new PortDefinition("sourceRaster", PortDirection.INPUT, DataType.SOURCE_RASTER, true);
    private static final PortDefinition PREPARED =
            new PortDefinition("preparedRaster", PortDirection.OUTPUT, DataType.PREPARED_RASTER, true);
    private static final ParameterSchema EMPTY = new ParameterSchema(Map.of());

    private final CapabilityCatalogue catalogue = new CapabilityCatalogue();
    private final CapabilityContract contract = catalogue.require(PREPARE);

    @Test
    void exposesOneImmutableContractWithoutSelectingAnEngine() {
        assertEquals(List.of(contract), catalogue.contracts());
        assertEquals(PREPARE, contract.id());
        assertEquals(PluginCategory.PROCESSING_ENGINE, contract.category());
        assertEquals(List.of(SOURCE, PREPARED), contract.ports());
        assertEquals(EMPTY, contract.parameterSchema());
        assertThrows(UnsupportedOperationException.class, catalogue.contracts()::clear);
        assertThrows(UnsupportedOperationException.class, contract.ports()::clear);
        assertThrows(IllegalArgumentException.class, () -> catalogue.require(new CapabilityId("unknown")));
    }

    @Test
    void acceptsDifferentProvidersRegardlessOfPortOrder() {
        contract.validateProvider(engine("first", List.of(SOURCE, PREPARED), EMPTY));
        contract.validateProvider(engine("second", List.of(PREPARED, SOURCE), EMPTY));
    }

    @Test
    void requiresExplicitCapabilityDeclaration() {
        var engine = mock(ProcessingEngine.class);
        when(engine.descriptor()).thenReturn(descriptor("implicit", PluginCategory.PROCESSING_ENGINE,
                List.of(SOURCE, PREPARED), Set.of(), EMPTY));
        assertThrows(IllegalArgumentException.class, () -> contract.validateProvider(engine));
    }

    @Test
    void rejectsWrongDescriptorCategoryEvenForAnEngine() {
        var engine = mock(ProcessingEngine.class);
        when(engine.descriptor()).thenReturn(descriptor("wrong-category", PluginCategory.ANALYSIS_TOOL,
                List.of(SOURCE, PREPARED), Set.of(PREPARE), EMPTY));
        assertThrows(IllegalArgumentException.class, () -> contract.validateProvider(engine));
    }

    @Test
    void requiresProcessingEngineImplementationEvenWithMatchingDescriptor() {
        var tool = mock(AnalysisTool.class);
        when(tool.descriptor()).thenReturn(descriptor("wrong-interface", PluginCategory.PROCESSING_ENGINE,
                List.of(SOURCE, PREPARED), Set.of(PREPARE), EMPTY));
        assertThrows(IllegalArgumentException.class, () -> contract.validateProvider(tool));
    }

    static Stream<List<PortDefinition>> incompatiblePorts() {
        return Stream.of(
                List.of(SOURCE), List.of(PREPARED), List.of(SOURCE, SOURCE), List.of(PREPARED, PREPARED),
                List.of(SOURCE, PREPARED, SOURCE), List.of(SOURCE, PREPARED, PREPARED),
                List.of(new PortDefinition("source", PortDirection.INPUT, DataType.SOURCE_RASTER, true), PREPARED),
                List.of(SOURCE, new PortDefinition("result", PortDirection.OUTPUT, DataType.PREPARED_RASTER, true)),
                List.of(new PortDefinition("sourceRaster", PortDirection.OUTPUT, DataType.SOURCE_RASTER, true), PREPARED),
                List.of(SOURCE, new PortDefinition("preparedRaster", PortDirection.INPUT, DataType.PREPARED_RASTER, true)),
                List.of(new PortDefinition("sourceRaster", PortDirection.INPUT, DataType.UPLOADED_GEOTIFF, true), PREPARED),
                List.of(SOURCE, new PortDefinition("preparedRaster", PortDirection.OUTPUT, DataType.DERIVED_RASTER, true)),
                List.of(new PortDefinition("sourceRaster", PortDirection.INPUT, DataType.SOURCE_RASTER, false), PREPARED),
                List.of(SOURCE, new PortDefinition("preparedRaster", PortDirection.OUTPUT, DataType.PREPARED_RASTER, false))
        );
    }

    @ParameterizedTest
    @MethodSource("incompatiblePorts")
    void requiresExactNamesDirectionsTypesAndCardinality(List<PortDefinition> ports) {
        var provider = engine("invalid-ports", ports, EMPTY);
        assertThrows(IllegalArgumentException.class, () -> contract.validateProvider(provider));
    }

    @Test
    void rejectsOperationalSettingsInProviderSchemaAndWorkflowParameters() {
        var visible = new ParameterSchema(Map.of("delayMs",
                new ParameterDefinition(ParameterType.INTEGER, false, 0, Set.of(), 0.0, 500.0)));
        var provider = engine("exposed-delay", List.of(SOURCE, PREPARED), visible);
        assertThrows(IllegalArgumentException.class, () -> contract.validateProvider(provider));
        assertThrows(IllegalArgumentException.class, () -> contract.parameterSchema().resolve(Map.of("delayMs", 10)));
    }

    private static ProcessingEngine engine(String id, List<PortDefinition> ports, ParameterSchema schema) {
        var engine = mock(ProcessingEngine.class);
        when(engine.descriptor()).thenReturn(descriptor(id, PluginCategory.PROCESSING_ENGINE,
                ports, Set.of(PREPARE), schema));
        return engine;
    }

    private static PluginDescriptor descriptor(String id, PluginCategory category, List<PortDefinition> ports,
                                               Set<CapabilityId> capabilities, ParameterSchema schema) {
        return new PluginDescriptor(new PluginId(id), new PluginVersion("1.0.0"), "Test provider",
                "Capability conformance fixture", category, ports, capabilities, schema);
    }
}
