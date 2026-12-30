package tr.edu.iyte.gradplatform.plugin.analysis;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ResultBundleManifest;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

@Component
public final class ResultJoinTool implements AnalysisTool {
    private static final PluginDescriptor DESCRIPTOR = new PluginDescriptor(
            new PluginId("result-join"), new PluginVersion("1.0.0"), "Result bundle",
            "Collect NDVI, NDWI and spectral profile references in a JSON manifest.",
            PluginCategory.ANALYSIS_TOOL, List.of(
                    new PortDefinition("ndvi", PortDirection.INPUT, DataType.DERIVED_RASTER, true, "NDVI"),
                    new PortDefinition("ndwi", PortDirection.INPUT, DataType.DERIVED_RASTER, true, "NDWI"),
                    new PortDefinition("profile", PortDirection.INPUT, DataType.SPECTRAL_PROFILE, true),
                    new PortDefinition("bundle", PortDirection.OUTPUT, DataType.RESULT_BUNDLE, true)),
            Set.of(), new ParameterSchema(Map.of()));

    private final JsonMapper json;

    public ResultJoinTool(JsonMapper json) {
        this.json = json;
    }

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        // Keep the historical manifest reader permissive. Enforce index identity only on new writes.
        for (var port : DESCRIPTOR.ports()) {
            if (port.requiredIndex() != null && !port.requiredIndex().equals(inputs.get(port.name()).metadata().get("operation"))) {
                throw new IllegalArgumentException("Input " + port.name() + " expects " + port.requiredIndex() + ".");
            }
        }
        var manifest = new ResultBundleManifest(inputs.get("ndvi"), inputs.get("ndwi"), inputs.get("profile"));
        var bytes = json.writeValueAsBytes(manifest);
        var bundle = context.artifacts().publish("bundle", "application/json", Map.of(),
                output -> output.write(bytes));
        return Map.of("bundle", bundle);
    }
}
