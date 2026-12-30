package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.List;
import java.util.Objects;

/** Workflow-visible requirements shared by every provider of a capability. */
public record CapabilityContract(
        CapabilityId id,
        PluginCategory category,
        List<PortDefinition> ports,
        ParameterSchema parameterSchema
) {
    public CapabilityContract {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(category, "category");
        ports = List.copyOf(ports);
        Objects.requireNonNull(parameterSchema, "parameterSchema");
    }

    public void validateProvider(Plugin provider) {
        if (!category.matches(provider)) {
            throw new IllegalArgumentException("Expected " + category + " provider for " + id.value());
        }
        validateDescriptor(provider.descriptor());
    }

    public void validateDescriptor(PluginDescriptor descriptor) {
        var label = descriptor.id().value() + " for " + id.value();
        if (!descriptor.capabilities().contains(id)) {
            throw new IllegalArgumentException("Missing capability declaration: " + label);
        }
        if (descriptor.category() != category) {
            throw new IllegalArgumentException("Expected " + category + " provider: " + label);
        }
        // Ports bind by name. Declaration order has no effect on the workflow.
        if (descriptor.ports().size() != ports.size() || !descriptor.ports().containsAll(ports)) {
            throw new IllegalArgumentException("Incompatible ports: " + label + ", expected " + ports);
        }
        if (!parameterSchema.equals(descriptor.parameterSchema())) {
            throw new IllegalArgumentException("Incompatible workflow parameters: " + label);
        }
    }
}
