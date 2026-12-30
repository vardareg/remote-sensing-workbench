package tr.edu.iyte.gradplatform.plugin.contract;

import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.function.IntConsumer;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.model.DataReference;

@Service
public class PluginInvoker {
    private final TypeCompatibilityService compatibility;

    public PluginInvoker(TypeCompatibilityService compatibility) {
        this.compatibility = compatibility;
    }

    public Map<String, DataReference> invoke(Plugin plugin, Map<String, DataReference> inputs,
                                             Map<String, ?> parameters, ArtifactAccess artifacts,
                                             IntConsumer progress) throws IOException {
        return invoke(null, plugin, inputs, parameters, artifacts, progress);
    }

    public Map<String, DataReference> invoke(java.util.UUID jobId, Plugin plugin, Map<String, DataReference> inputs,
                                             Map<String, ?> parameters, ArtifactAccess artifacts,
                                             IntConsumer progress) throws IOException {
        var descriptor = plugin.descriptor();
        var settings = descriptor.parameterSchema().resolve(parameters);
        var boundInputs = Map.copyOf(inputs);
        validatePorts(descriptor, PortDirection.INPUT, boundInputs);

        var context = new ExecutionContext(jobId, artifacts, progress);
        var readiness = PluginReadiness.check(plugin);
        if (!readiness.ready()) {
            throw new PluginUnavailableException(descriptor.id(), readiness.reason());
        }
        Map<String, DataReference> returned;
        try (artifacts) {
            returned = plugin.execute(boundInputs, settings, context);
        }
        try {
            var outputs = Map.copyOf(returned);
            validatePorts(descriptor, PortDirection.OUTPUT, outputs);
            return outputs;
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new PluginOutputException("Invalid output map from " + descriptor.id().value(), invalid);
        }
    }

    private void validatePorts(PluginDescriptor descriptor, PortDirection direction,
                               Map<String, DataReference> references) {
        var unknown = new HashSet<>(references.keySet());
        for (var port : descriptor.ports()) {
            if (port.direction() != direction) {
                continue;
            }
            var reference = references.get(port.name());
            if (reference == null) {
                if (port.required()) {
                    throw new IllegalArgumentException("Missing " + direction + " port: " + port.name());
                }
            } else {
                if (!compatibility.isCompatible(reference.type(), port.type())) {
                    throw new IllegalArgumentException("Incorrect type for " + direction + " port: " + port.name());
                }
                unknown.remove(port.name());
            }
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("Undeclared " + direction + " ports: " + unknown);
        }
    }
}
