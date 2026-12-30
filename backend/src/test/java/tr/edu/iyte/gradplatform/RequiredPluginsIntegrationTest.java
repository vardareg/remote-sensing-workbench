package tr.edu.iyte.gradplatform;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import tr.edu.iyte.gradplatform.plugin.analysis.BandMathTool;
import tr.edu.iyte.gradplatform.plugin.analysis.ResultJoinTool;
import tr.edu.iyte.gradplatform.plugin.analysis.SpectralProfileTool;
import tr.edu.iyte.gradplatform.plugin.contract.Plugin;
import tr.edu.iyte.gradplatform.plugin.contract.PluginCategory;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;
import tr.edu.iyte.gradplatform.plugin.ingestion.GenericGeoTIFFIngestor;
import tr.edu.iyte.gradplatform.plugin.processing.LightweightEngine;
import tr.edu.iyte.gradplatform.plugin.processing.MockEngine;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.*;

@SpringBootTest
class RequiredPluginsIntegrationTest {
    @Autowired ApplicationContext context;
    @Autowired PluginRegistry registry;

    @Test
    void discoversAllRequiredBeansWithoutTestProviders() {
        check("generic-geotiff-ingestor", DATA_INGESTOR, GenericGeoTIFFIngestor.class);
        check("mock-engine", PROCESSING_ENGINE, MockEngine.class);
        check("lightweight-engine", PROCESSING_ENGINE, LightweightEngine.class);
        check("band-math", ANALYSIS_TOOL, BandMathTool.class);
        check("spectral-profile", ANALYSIS_TOOL, SpectralProfileTool.class);
        check("result-join", ANALYSIS_TOOL, ResultJoinTool.class);
        assertThat(registry.providers(RASTER_PREPARE)).contains(
                context.getBean(MockEngine.class), context.getBean(LightweightEngine.class));
        assertThat(registry.find(new PluginId("test.tagged-copy"))).isEmpty();
    }

    private void check(String id, PluginCategory category, Class<? extends Plugin> implementation) {
        var plugin = registry.find(new PluginId(id)).orElseThrow();
        assertThat(plugin).isSameAs(context.getBean(implementation));
        assertThat(registry.byCategory(category)).contains(plugin);
    }
}
