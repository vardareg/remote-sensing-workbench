package tr.edu.iyte.gradplatform.workflow;

import java.util.Objects;

import tr.edu.iyte.gradplatform.model.DataType;

public record PipelineInput(String name, DataType type, PortReference target) implements WorkflowObject {
    public PipelineInput {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(target, "target");
    }
}
