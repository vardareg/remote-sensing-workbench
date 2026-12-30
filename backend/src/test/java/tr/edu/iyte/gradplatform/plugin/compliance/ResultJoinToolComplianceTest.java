package tr.edu.iyte.gradplatform.plugin.compliance;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ResultBundleManifest;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

class ResultJoinToolComplianceTest extends PluginCompliance {
    @Autowired JsonMapper json;

    @Override
    Contract contract() {
        return new Contract(new PluginId("result-join"), new PluginVersion("1.0.0"),
                PluginCategory.ANALYSIS_TOOL, List.of(
                        new PortDefinition("ndvi", INPUT, DERIVED_RASTER, true, "NDVI"),
                        new PortDefinition("ndwi", INPUT, DERIVED_RASTER, true, "NDWI"),
                        new PortDefinition("profile", INPUT, SPECTRAL_PROFILE, true),
                        new PortDefinition("bundle", OUTPUT, RESULT_BUNDLE, true)),
                Set.of(), new ParameterSchema(Map.of()));
    }

    @Override
    Call fixture(boolean variant) throws IOException {
        var prepared = preparedRaster(variant ? "lightweight-engine" : "mock-engine", fixtureBytes());
        var inputs = Map.of("raster", prepared);
        var math = registry.find(new PluginId("band-math")).orElseThrow();
        var spectral = registry.find(new PluginId("spectral-profile")).orElseThrow();
        var ndvi = invoke(math, new Call(inputs, Map.of("operation", "NDVI")), null).get("result");
        var ndwi = invoke(math, new Call(inputs, Map.of("operation", "NDWI")), null).get("result");
        var point = new Call(inputs, Map.of("longitude", 26.625, "latitude", 38.32));
        var profile = invoke(spectral, point, null).get("result");
        return new Call(Map.of("ndvi", ndvi, "ndwi", ndwi, "profile", profile), Map.of());
    }

    @Override
    void verifyResult(Call call, Map<String, DataReference> outputs) throws IOException {
        var bundle = outputs.get("bundle");
        assertEquals("application/json", bundle.mediaType());
        try (var input = artifacts.open(bundle, RESULT_BUNDLE)) {
            var stored = json.readTree(input);
            // Exactly the named references, with no embedded raster or profile payloads.
            assertEquals(json.readTree(json.writeValueAsBytes(call.inputs())), stored);
            var manifest = json.treeToValue(stored, ResultBundleManifest.class);
            assertEquals(call.inputs().get("ndvi"), artifacts.resolve(manifest.ndvi(), DERIVED_RASTER));
            assertEquals(call.inputs().get("ndwi"), artifacts.resolve(manifest.ndwi(), DERIVED_RASTER));
            assertEquals(call.inputs().get("profile"), artifacts.resolve(manifest.profile(), SPECTRAL_PROFILE));
        }
    }

    @Test
    void manifestRejectsMissingAndMistypedChildren() throws IOException {
        var children = fixture(false).inputs();
        var ndvi = children.get("ndvi");
        var ndwi = children.get("ndwi");
        var profile = children.get("profile");
        assertThrows(IllegalArgumentException.class, () -> new ResultBundleManifest(null, ndwi, profile));
        assertThrows(IllegalArgumentException.class, () -> new ResultBundleManifest(ndvi, null, profile));
        assertThrows(IllegalArgumentException.class, () -> new ResultBundleManifest(ndvi, ndwi, null));
        assertThrows(IllegalArgumentException.class, () -> new ResultBundleManifest(profile, ndwi, profile));
        assertThrows(IllegalArgumentException.class, () -> new ResultBundleManifest(ndvi, profile, profile));
        assertThrows(IllegalArgumentException.class, () -> new ResultBundleManifest(ndvi, ndwi, ndvi));
    }
}
