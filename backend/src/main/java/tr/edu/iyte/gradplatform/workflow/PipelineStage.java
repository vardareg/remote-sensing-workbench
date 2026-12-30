package tr.edu.iyte.gradplatform.workflow;

import java.util.Map;
import java.util.Objects;

import tr.edu.iyte.gradplatform.plugin.contract.PluginCategory;

public record PipelineStage(
        String id,
        PluginCategory category,
        StageReference reference,
        Map<String, Object> parameters
) implements WorkflowObject {
    public PipelineStage {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(category, "category");
        Objects.requireNonNull(reference, "reference");
        parameters = PipelineDefinition.copyParameters(parameters);
    }
}
