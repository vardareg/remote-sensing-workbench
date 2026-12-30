package tr.edu.iyte.gradplatform.workflow;

import com.fasterxml.jackson.annotation.JsonAnySetter;

/** Reject undeclared JSON fields such as client-supplied port types even with a lenient mapper. */
interface WorkflowObject {
    @JsonAnySetter
    default void rejectUnknownField(String name, Object value) {
        throw new IllegalArgumentException("Unknown workflow field: " + name);
    }
}
