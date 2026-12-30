package tr.edu.iyte.gradplatform.plugin.registry;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.*;
import static tr.edu.iyte.gradplatform.plugin.registry.RegistryFixtures.*;

class PluginRegistryTest {
    private final CapabilityCatalogue catalogue = new CapabilityCatalogue();

    @Test
    void indexesEveryCategoryAndProviderInGlobalIdOrderRegardlessOfBeanOrder() {
        var alpha = engine("alpha");
        var zulu = engine("zulu");
        var tool = new Tool(descriptor("inspect", ANALYSIS_TOOL, PORTS, Set.of()));
        var ingestor = new Ingestor(descriptor("ingest", DATA_INGESTOR, PORTS, Set.of()));
        var beans = List.<Plugin>of(zulu, ingestor, alpha, tool);

        for (var order : List.of(beans, beans.reversed())) {
            var registry = new PluginRegistry(order, catalogue);
            assertEquals(List.of(alpha, ingestor, tool, zulu), registry.all());
            assertEquals(List.of(alpha, zulu), registry.byCategory(PROCESSING_ENGINE));
            assertEquals(List.of(tool), registry.byCategory(ANALYSIS_TOOL));
            assertEquals(List.of(ingestor), registry.byCategory(DATA_INGESTOR));
            assertEquals(List.of(alpha, zulu), registry.providers(RASTER_PREPARE));
            for (var bean : beans) {
                assertSame(bean, registry.find(bean.descriptor().id()).orElseThrow());
            }
        }
    }

    @Test
    void snapshotsMembershipAndExposesOnlyImmutableResults() {
        var engine = engine("first");
        var beans = new ArrayList<Plugin>(List.of(engine));
        var registry = new PluginRegistry(beans, catalogue);
        beans.clear();
        assertEquals(List.of(engine), registry.all());
        assertThrows(UnsupportedOperationException.class, registry.all()::clear);
        assertThrows(UnsupportedOperationException.class, registry.byCategory(PROCESSING_ENGINE)::clear);
        assertThrows(UnsupportedOperationException.class, registry.providers(RASTER_PREPARE)::clear);
        assertTrue(registry.find(new PluginId("missing")).isEmpty());
        assertTrue(registry.byCategory(ANALYSIS_TOOL).isEmpty());
        assertTrue(registry.providers(new CapabilityId("unknown")).isEmpty());
    }

    @Test
    void rejectsDuplicateIdsAcrossVersionsAndCategories() {
        var first = engine("shared");
        var upgraded = new Engine(new PluginDescriptor(new PluginId("shared"), new PluginVersion("2.0.0"),
                "Upgrade", "Second version", PROCESSING_ENGINE, PORTS, Set.of(RASTER_PREPARE), EMPTY));
        var tool = new Tool(descriptor("shared", ANALYSIS_TOOL, PORTS, Set.of()));
        for (var duplicate : List.<Plugin>of(engine("shared"), upgraded, tool)) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> new PluginRegistry(List.of(first, duplicate), catalogue));
            assertTrue(failure.getMessage().contains("Duplicate plugin ID: shared"));
        }
    }
}
