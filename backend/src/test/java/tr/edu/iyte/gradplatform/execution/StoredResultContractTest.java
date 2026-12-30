package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.util.Map;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ResultBundleManifest;

import static org.assertj.core.api.Assertions.assertThat;

class StoredResultContractTest {
    @Test
    void readsTheSameChildReferencesFromPreMoveJobAndBundleJson() throws IOException {
        // Synthetic binding and manifest serialized by 6015a40, before the shared model package.
        var json = new JsonMapper();
        try (var fixture = getClass().getResourceAsStream("/fixtures/stored-result-join.json")) {
            var stored = json.readTree(fixture);
            var binding = json.treeToValue(stored.get("binding"), SubmissionBinder.Binding.class);
            var bundle = json.treeToValue(stored.get("manifest"), ResultBundleManifest.class);
            assertThat(binding.inputs()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "ndvi", bundle.ndvi(), "ndwi", bundle.ndwi(), "profile", bundle.profile()));
            assertThat(json.readTree(json.writeValueAsBytes(binding))).isEqualTo(stored.get("binding"));
            assertThat(json.readTree(json.writeValueAsBytes(bundle))).isEqualTo(stored.get("manifest"));
        }
    }
}
