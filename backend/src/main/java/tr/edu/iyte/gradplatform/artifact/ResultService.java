package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;

import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;

@Service
public class ResultService {
    private final ArtifactService artifacts;
    private final JsonMapper json;

    public ResultService(ArtifactService artifacts, JsonMapper json) {
        this.artifacts = artifacts;
        this.json = json;
    }

    public record Bundle(ArtifactService.Metadata ndvi, ArtifactService.Metadata ndwi,
                         ArtifactService.Metadata profile) {}

    public Bundle bundle(ArtifactId id) throws IOException {
        try (var input = artifacts.open(id, DataType.RESULT_BUNDLE)) {
            var manifest = json.readValue(input, ResultBundleManifest.class);
            return new Bundle(artifacts.metadata(manifest.ndvi()), artifacts.metadata(manifest.ndwi()),
                    artifacts.metadata(manifest.profile()));
        }
    }

    public byte[] thresholdReport(ArtifactId id) throws IOException {
        try (var input = artifacts.open(id, DataType.THRESHOLD_REPORT)) {
            return input.readAllBytes();
        }
    }

    public byte[] profile(ArtifactId id) throws IOException {
        try (var input = artifacts.open(id, DataType.SPECTRAL_PROFILE)) {
            return input.readAllBytes();
        }
    }
}
