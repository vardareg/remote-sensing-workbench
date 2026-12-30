package tr.edu.iyte.gradplatform.analysis;

import java.io.IOException;
import java.util.Map;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

@Service
public class InteractiveAnalysisService {
    private static final PluginId PROFILE = new PluginId("spectral-profile");

    private final PluginRegistry registry;
    private final PluginInvoker invoker;
    private final ArtifactService artifacts;

    public InteractiveAnalysisService(PluginRegistry registry, PluginInvoker invoker, ArtifactService artifacts) {
        this.registry = registry;
        this.invoker = invoker;
        this.artifacts = artifacts;
    }

    public DataReference spectralProfile(ArtifactId id, double longitude, double latitude) throws IOException {
        var tool = registry.find(PROFILE).filter(AnalysisTool.class::isInstance)
                .orElseThrow(() -> new PluginUnavailableException(PROFILE, "Analysis tool unavailable"));
        try (var raster = artifacts.openRaster(id, DataType.PREPARED_RASTER)) {
            var inputs = Map.of("raster", raster.reference());
            var access = new ScopedArtifactAccess(artifacts, tool.descriptor(), raster);
            var parameters = Map.of("longitude", longitude, "latitude", latitude);
            var output = invoker.invoke(tool, inputs, parameters, access, ignored -> {}).get("result");
            if (output == null || output.type() != DataType.SPECTRAL_PROFILE) {
                throw new PluginOutputException("Expected a spectral profile");
            }
            return artifacts.resolve(output, DataType.SPECTRAL_PROFILE);
        }
    }
}
