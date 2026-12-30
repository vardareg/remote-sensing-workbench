package tr.edu.iyte.gradplatform.workflow;

import java.util.Objects;

import tr.edu.iyte.gradplatform.model.DataType;

public record PipelineResult(String name, DataType type, PortReference source) implements WorkflowObject {
    public PipelineResult {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(source, "source");
    }
}
