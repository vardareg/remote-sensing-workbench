package tr.edu.iyte.gradplatform.workflow;

import java.util.Objects;

public record PipelineEdge(String id, PortReference source, PortReference target) implements WorkflowObject {
    public PipelineEdge {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
    }
}
