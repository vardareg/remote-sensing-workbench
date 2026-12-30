package tr.edu.iyte.gradplatform.workflow;

import java.util.Map;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static tr.edu.iyte.gradplatform.workflow.PipelineFixtures.*;

@TestConfiguration(proxyBeanMethods = false)
public class TestAnalysisTools {
    @Bean AnalysisTool profile() { return new Tool(PROFILE); }
    @Bean AnalysisTool water() { return new Tool(NDWI); }
    @Bean AnalysisTool vegetation() { return new Tool(NDVI); }
    @Bean AnalysisTool join() { return new Tool(JOIN); }

    private record Tool(PluginDescriptor descriptor) implements AnalysisTool {
        @Override
        public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                  ExecutionContext context) {
            throw new AssertionError("Validation and submission must not run tools");
        }
    }
}
