package tr.edu.iyte.gradplatform.catalogue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.execution.DefaultPreparationProvider;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.ingestion.GenericGeoTIFFIngestor;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class EditorCatalogueTest {
    @Test
    void listsCapabilitySchemasInIdOrderEvenWithoutAnyProviders() {
        var catalogue = mock(CapabilityCatalogue.class);
        var prepare = new CapabilityCatalogue().require(CapabilityCatalogue.RASTER_PREPARE);
        var schema = new ParameterSchema(Map.of("enabled",
                new ParameterDefinition(ParameterType.BOOLEAN, false, true, Set.of(), null, null)));
        var other = new CapabilityContract(new CapabilityId("another.prepare"), prepare.category(),
                prepare.ports(), schema);
        when(catalogue.contracts()).thenReturn(List.of(prepare, other));
        var snapshot = new EditorCatalogue(new PluginRegistry(List.of(), catalogue), catalogue,
                new TypeCompatibilityService(), mock(DefaultPreparationProvider.class)).snapshot();
        assertThat(snapshot.plugins()).isEmpty();
        assertThat(snapshot.capabilities()).extracting(EditorCatalogue.CapabilityEntry::id)
                .containsExactly("another.prepare", "raster.prepare");
        assertThat(snapshot.capabilities().getFirst().parameterSchema().get("enabled")).isEqualTo(
                new EditorCatalogue.Parameter(ParameterType.BOOLEAN, false, true, List.of(), null, null));
    }

    @Test
    void usesRegistrationSnapshotsAndOrdersNestedValuesRegardlessOfDiscoveryOrder() {
        var capabilities = new CapabilityCatalogue();
        var prepare = capabilities.require(CapabilityCatalogue.RASTER_PREPARE);
        var engine = mock(ProcessingEngine.class);
        when(engine.descriptor()).thenReturn(new PluginDescriptor(new PluginId("z.engine"),
                new PluginVersion("2.0.0"), "Engine", "Test provider", prepare.category(),
                prepare.ports().reversed(), Set.of(prepare.id()), prepare.parameterSchema()));
        var tool = mock(AnalysisTool.class);
        var schema = new ParameterSchema(Map.of(
                "index", new ParameterDefinition(ParameterType.STRING, true, null, Set.of("NDWI", "NDVI"), null, null),
                "band", new ParameterDefinition(ParameterType.INTEGER, false, 2, Set.of(10, 2, 1), 1.0, 10.0)));
        when(tool.descriptor()).thenReturn(new PluginDescriptor(new PluginId("a.tool"), new PluginVersion("1.0.0"),
                "Index", "Test tool", PluginCategory.ANALYSIS_TOOL, prepare.ports(), Set.of(), schema));
        var beans = List.<Plugin>of(engine, new GenericGeoTIFFIngestor(), tool);
        var forward = new PluginRegistry(beans, capabilities);
        var reverse = new PluginRegistry(beans.reversed(), capabilities);
        clearInvocations(engine, tool);

        var types = new TypeCompatibilityService();
        var defaults = new DefaultPreparationProvider(forward, capabilities, "z.engine");
        var snapshot = new EditorCatalogue(forward, capabilities, types, defaults).snapshot();
        assertThat(new EditorCatalogue(reverse, capabilities, types, defaults).snapshot()).isEqualTo(snapshot);
        verify(engine, times(2)).readiness();
        verify(engine, times(2)).supportedUploads();
        verify(engine, times(2)).recommendations();
        verifyNoMoreInteractions(engine, tool);
        assertThat(snapshot.plugins()).extracting(EditorCatalogue.PluginEntry::id)
                .containsExactly("a.tool", "generic-geotiff-ingestor", "z.engine");
        var parameters = snapshot.plugins().getFirst().parameterSchema();
        assertThat(parameters.keySet()).containsExactly("band", "index");
        assertThat(parameters.get("band")).isEqualTo(
                new EditorCatalogue.Parameter(ParameterType.INTEGER, false, 2, List.of(1, 2, 10), 1.0, 10.0));
        assertThat(parameters.get("index").allowedValues()).isEqualTo(List.of("NDVI", "NDWI"));
        var provider = snapshot.plugins().getLast();
        assertThat(provider.version()).isEqualTo("2.0.0");
        assertThat(provider.capabilities()).containsExactly("raster.prepare");
        assertThat(provider.ports()).isEqualTo(snapshot.capabilities().getFirst().ports());
    }
}
