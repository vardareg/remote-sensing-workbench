package tr.edu.iyte.gradplatform.workflow;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import tr.edu.iyte.gradplatform.plugin.contract.CapabilityId;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes({
        @JsonSubTypes.Type(value = StageReference.Plugin.class, name = "plugin"),
        @JsonSubTypes.Type(value = StageReference.Capability.class, name = "capability")
})
public sealed interface StageReference extends WorkflowObject {
    record Plugin(PluginId id) implements StageReference {
        public Plugin {
            Objects.requireNonNull(id, "id");
        }
    }

    record Capability(CapabilityId id) implements StageReference {
        public Capability {
            Objects.requireNonNull(id, "id");
        }
    }
}
