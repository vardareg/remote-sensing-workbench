package tr.edu.iyte.gradplatform.execution;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

@Service
public class ProcessingEngineResolver {
    public enum Selection { EXPLICIT, DEFAULT }

    public record Binding(CapabilityId capability, PluginId provider, PluginVersion version,
                          Selection selection, Map<String, Object> configuration) {
        public Binding {
            configuration = Map.copyOf(configuration);
        }
    }

    private final PluginRegistry registry;
    private final DefaultPreparationProvider defaults;

    public ProcessingEngineResolver(PluginRegistry registry, DefaultPreparationProvider defaults) {
        this.registry = registry;
        this.defaults = defaults;
    }

    public Binding resolve(CapabilityId capability, Optional<PluginId> requested) {
        return resolve(capability, requested, Set.of());
    }

    public Binding resolve(CapabilityId capability, Optional<PluginId> requested, Set<DataType> uploads) {
        var id = requested.orElseGet(defaults::id);
        var plugin = registry.find(id).orElseThrow(() ->
                new SubmissionRejected("UNKNOWN_PROVIDER", "provider", "Unknown provider " + id.value()));
        if (!(plugin instanceof ProcessingEngine engine)) {
            throw new SubmissionRejected("WRONG_PROVIDER_CATEGORY", "provider",
                    id.value() + " is not a processing engine");
        }
        // Registration already verified the contract of every declared capability.
        var descriptor = registry.descriptor(id).orElseThrow();
        if (!descriptor.capabilities().contains(capability)) {
            throw new SubmissionRejected("UNSUPPORTED_CAPABILITY", "provider",
                    id.value() + " does not provide " + capability.value());
        }
        if (!engine.supportedUploads().containsAll(uploads)) {
            throw new SubmissionRejected("INCOMPATIBLE_PROVIDER", "provider",
                    id.value() + " cannot prepare the selected inputs. Choose a compatible engine.");
        }
        var readiness = PluginReadiness.check(engine);
        if (!readiness.ready()) {
            throw new SubmissionRejected("PROVIDER_UNAVAILABLE", "provider", id.value() + ": " + readiness.reason());
        }
        try {
            var configuration = engine.configuration().resolve();
            return new Binding(capability, id, descriptor.version(),
                    requested.isPresent() ? Selection.EXPLICIT : Selection.DEFAULT, configuration);
        } catch (RuntimeException failure) {
            throw new SubmissionRejected("INVALID_PROVIDER_CONFIGURATION", "provider",
                    "Invalid server configuration for " + id.value());
        }
    }
}
