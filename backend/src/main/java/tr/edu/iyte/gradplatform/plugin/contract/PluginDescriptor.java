package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.List;
import java.util.Objects;
import java.util.Set;

public record PluginDescriptor(
        PluginId id,
        PluginVersion version,
        String displayName,
        String description,
        PluginCategory category,
        List<PortDefinition> ports,
        Set<CapabilityId> capabilities,
        ParameterSchema parameterSchema,
        List<OperationDefinition> operations
) {
    public PluginDescriptor(PluginId id, PluginVersion version, String displayName, String description,
                            PluginCategory category, List<PortDefinition> ports, Set<CapabilityId> capabilities,
                            ParameterSchema parameterSchema) {
        this(id, version, displayName, description, category, ports, capabilities, parameterSchema, List.of());
    }

    public PluginDescriptor {
        operations = List.copyOf(operations);
        var ids = new java.util.HashSet<String>();
        for (var operation : operations) {
            if (!ids.add(operation.operationId())
                    || ports.stream().noneMatch(p -> p.direction() == PortDirection.INPUT && p.name().equals(operation.inputPort()))
                    || ports.stream().noneMatch(p -> p.direction() == PortDirection.OUTPUT && p.name().equals(operation.outputPort()))) {
                throw new IllegalArgumentException("Duplicate operation or missing port");
            }
        }
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(category, "category");
        Objects.requireNonNull(parameterSchema, "parameterSchema");
        if (displayName == null || displayName.isBlank() || description == null || description.isBlank()) {
            throw new IllegalArgumentException("Plugin display name and description are required");
        }
        ports = List.copyOf(ports);
        capabilities = Set.copyOf(capabilities);
    }
}
