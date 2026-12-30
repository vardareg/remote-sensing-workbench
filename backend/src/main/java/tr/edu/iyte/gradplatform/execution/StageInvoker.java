package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.artifact.ArtifactAccessException;
import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.artifact.ScopedArtifactAccess;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;
import tr.edu.iyte.gradplatform.workflow.PipelineResult;
import tr.edu.iyte.gradplatform.workflow.PipelineStage;
import tr.edu.iyte.gradplatform.workflow.PortReference;
import tr.edu.iyte.gradplatform.workflow.StageReference;

import static tr.edu.iyte.gradplatform.execution.ExecutionInvariant.require;

@Component
class StageInvoker {
    private final PluginRegistry registry;
    private final PluginInvoker invoker;
    private final ArtifactService artifacts;

    StageInvoker(PluginRegistry registry, PluginInvoker invoker, ArtifactService artifacts) {
        this.registry = registry;
        this.invoker = invoker;
        this.artifacts = artifacts;
    }

    Map<String, DataReference> invoke(java.util.UUID jobId, PipelineStage stage,
                                      SubmissionBinder.Binding binding,
                                      Map<String, DataReference> inputs, Set<PortReference> usedOutputs,
                                      IntConsumer progress) throws IOException {
        var bound = binding.stages().get(stage.id());
        var plugin = registry.find(bound.plugin()).orElseThrow(() ->
                new PluginUnavailableException(bound.plugin(), "Bound plugin is missing"));
        var descriptor = registry.descriptor(bound.plugin()).orElseThrow();
        if (!descriptor.version().equals(bound.version()) || !descriptor.equals(plugin.descriptor())) {
            throw new PluginUnavailableException(bound.plugin(), "Bound plugin changed");
        }
        require(stage.category() == descriptor.category(), "Stage category changed");
        if (stage.reference() instanceof StageReference.Capability capability) {
            var engine = binding.engine().orElseThrow(() -> new ExecutionInvariant("Missing engine binding"));
            require(engine.capability().equals(capability.id()) && descriptor.capabilities().contains(capability.id())
                    && engine.provider().equals(bound.plugin()) && engine.version().equals(bound.version()),
                    "Engine binding does not match stage");
            if (!(plugin instanceof ProcessingEngine provider)
                    || !provider.configuration().resolve().equals(engine.configuration())) {
                throw new PluginUnavailableException(bound.plugin(), "Bound engine settings changed");
            }
        } else if (stage.reference() instanceof StageReference.Plugin direct) {
            require(direct.id().equals(bound.plugin()), "Plugin binding does not match stage");
        }

        // Check even inputs that the plugin itself may never open.
        for (var port : descriptor.ports()) {
            if (port.direction() == PortDirection.INPUT) {
                var input = inputs.get(port.name());
                require(input != null || !port.required(), "Missing required stage input");
                if (input != null) {
                    artifacts.resolve(input, port.type());
                }
            }
        }
        var access = new ScopedArtifactAccess(artifacts, descriptor, inputs, bound.provenance());
        // PluginInvoker checks readiness immediately before calling the plugin.
        var outputs = invoker.invoke(jobId, plugin, inputs, bound.parameters(), access, progress);
        verifyOutputs(stage.id(), descriptor, outputs, usedOutputs);
        return outputs;
    }

    private void verifyOutputs(String stageId, PluginDescriptor descriptor, Map<String, DataReference> outputs,
                               Set<PortReference> usedOutputs) throws IOException {
        for (var port : descriptor.ports()) {
            if (port.direction() != PortDirection.OUTPUT) {
                continue;
            }
            var output = outputs.get(port.name());
            if (output == null) {
                // Even an optional port is mandatory when the saved graph consumes it.
                if (port.required() || usedOutputs.contains(new PortReference(stageId, port.name()))) {
                    throw new PluginOutputException("Missing bound output " + port.name());
                }
                continue;
            }
            try {
                artifacts.resolve(output, port.type());
            } catch (ArtifactAccessException invalid) {
                switch (invalid.reason()) {
                    case NOT_FOUND, TYPE_MISMATCH, CONFLICTING_REFERENCE ->
                            throw new PluginOutputException("Invalid published reference for " + port.name(), invalid);
                    default -> throw invalid;
                }
            }
        }
    }

    // Earlier stages may have finished long before the final stage. Recheck their
    // result bytes outside the write transaction and pin the IDs for the commit.
    Map<PipelineResult, ArtifactId> resolveResults(List<PipelineResult> results, String lastStage,
            Map<String, DataReference> outputs, Map<PortReference, DataReference> committed) throws IOException {
        var resolved = new LinkedHashMap<PipelineResult, ArtifactId>();
        for (var result : results) {
            var source = result.source();
            boolean current = source.stageId().equals(lastStage);
            var ref = current ? outputs.get(source.portName()) : committed.get(source);
            require(ref != null && ref.type() == result.type(), "Missing or mistyped pipeline result");
            if (!current) {
                artifacts.resolve(ref, result.type());
            }
            resolved.put(result, ref.artifactId());
        }
        return resolved;
    }
}
