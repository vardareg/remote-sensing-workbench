package tr.edu.iyte.gradplatform.workflow;

import java.util.Objects;

public record PortReference(String stageId, String portName) implements WorkflowObject {
    public PortReference {
        Objects.requireNonNull(stageId, "stageId");
        Objects.requireNonNull(portName, "portName");
    }
}
