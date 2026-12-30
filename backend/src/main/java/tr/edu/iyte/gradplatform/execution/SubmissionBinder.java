package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;
import tr.edu.iyte.gradplatform.workflow.*;
import tr.edu.iyte.gradplatform.workflow.WorkflowValidator.Issue;

/** Read-only preparation for submission. No job or snapshot is persisted here. */
@Service
public class SubmissionBinder {
    public record BoundStage(PluginId plugin, PluginVersion version, Map<String, Object> parameters,
                             Map<String, String> provenance) {
        public BoundStage(PluginId plugin, PluginVersion version, Map<String, Object> parameters) {
            this(plugin, version, parameters, Map.of());
        }

        public BoundStage {
            parameters = Map.copyOf(parameters);
            provenance = provenance == null ? Map.of() : Map.copyOf(provenance);
        }
    }

    public record Binding(PipelineDefinition definition, Map<String, DataReference> inputs,
                          Map<String, BoundStage> stages, Optional<ProcessingEngineResolver.Binding> engine) {
        public Binding {
            inputs = Map.copyOf(inputs);
            stages = Map.copyOf(stages);
        }

        public boolean needsFloat64() {
            return stages.values().stream().anyMatch(stage -> CalculationPolicy.SATELLITE_FLOAT64.name()
                    .equals(stage.provenance().get(CalculationPolicy.KEY))
                    && "float32".equals(stage.provenance().get("previousSampleType")));
        }
    }

    private final PipelineRevisionService revisions;
    private final WorkflowValidator validator;
    private final PluginRegistry registry;
    private final ProcessingEngineResolver engines;
    private final ArtifactService artifacts;
    private final List<GraphPreflight> preflight;

    public SubmissionBinder(PipelineRevisionService revisions, WorkflowValidator validator, PluginRegistry registry,
                            ProcessingEngineResolver engines, ArtifactService artifacts, List<GraphPreflight> preflight) {
        this.preflight = List.copyOf(preflight);
        this.revisions = revisions;
        this.validator = validator;
        this.registry = registry;
        this.engines = engines;
        this.artifacts = artifacts;
    }

    public Binding bind(String pipelineId, long revision, Map<String, ArtifactId> supplied,
                        Optional<PluginId> requested) throws IOException {
        PipelineRevisionService.Revision saved;
        try {
            saved = revisions.revision(pipelineId, revision);
        } catch (PipelineRevisionService.NotFound missing) {
            throw new SubmissionRejected("REVISION_NOT_FOUND", "revision", "No such pipeline revision");
        }
        return bindDefinition(saved.definition(), supplied, requested, saved.policy());
    }

    public Binding bindDefinition(PipelineDefinition definition, Map<String, ArtifactId> supplied,
                                  Optional<PluginId> requested) throws IOException {
        return bindDefinition(definition, supplied, requested, CalculationPolicy.SATELLITE_FLOAT64);
    }

    private Binding bindDefinition(PipelineDefinition definition, Map<String, ArtifactId> supplied,
                                   Optional<PluginId> requested, CalculationPolicy policy) throws IOException {
        var inspection = validator.inspect(definition);
        if (!inspection.issues().isEmpty()) {
            throw new SubmissionRejected(inspection.issues());
        }

        var graph = inspection.topology();
        var issues = new ArrayList<Issue>();
        var inputs = resolveInputs(definition, inspection.optionalInputs(), supplied, issues);
        checkIndexInputs(definition, inspection.requiredIndices(), inputs, issues);
        var stages = new HashMap<String, BoundStage>();
        var uploads = inputs.values().stream().map(DataReference::origin).filter(DataType::isUpload)
                .collect(java.util.stream.Collectors.toSet());
        var engine = resolveEngine(definition, requested, uploads, issues);
        var connected = new HashMap<String, Map<String, String>>();
        try {
            if (issues.isEmpty()) {
                for (var check : preflight) {
                    check.resolve(graph, inputs, reader -> downstreamBands(reader, graph)).forEach((stage, facts) -> {
                        if (connected.putIfAbsent(stage, facts) != null) {
                            throw new IllegalArgumentException("Conflicting preflight plans for " + stage);
                        }
                    });
                }
            }
        } catch (IllegalArgumentException invalid) {
            throw new SubmissionRejected("INCOMPATIBLE_INPUT", "inputs", invalid.getMessage());
        }
        for (var stage : definition.stages()) {
            PluginId id;
            if (stage.reference() instanceof StageReference.Plugin plugin) {
                id = plugin.id();
                var readiness = PluginReadiness.check(registry.find(id).orElseThrow());
                if (!readiness.ready()) {
                    issues.add(new Issue("PLUGIN_UNAVAILABLE", "stages/" + stage.id(),
                            id.value() + ": " + readiness.reason()));
                    continue;
                }
            } else if (engine.isPresent()) {
                id = engine.get().provider();
            } else {
                continue;
            }
            var descriptor = registry.descriptor(id).orElseThrow();
            var settings = descriptor.parameterSchema().resolve(stage.parameters());
            Map<String, String> facts = connected.getOrDefault(stage.id(), Map.of());
            if (facts.isEmpty() && issues.isEmpty() && registry.find(id).orElseThrow() instanceof InputPreflight check) {
                try {
                    facts = check.preflight(upstream(stage.id(), graph, inputs), settings,
                            stage.category() == PluginCategory.DATA_INGESTOR
                                    ? downstreamBands(stage.id(), graph) : Set.of(),
                            consumerOutputs(stage.id(), graph));
                } catch (IllegalArgumentException invalid) {
                    issues.add(new Issue("INCOMPATIBLE_INPUT", "stages/" + stage.id(), invalid.getMessage()));
                    continue;
                }
            }
            stages.put(stage.id(), new BoundStage(id, descriptor.version(), settings, facts));
        }
        if (!issues.isEmpty()) {
            throw new SubmissionRejected(issues);
        }
        if (policy == CalculationPolicy.SATELLITE_FLOAT64) {
            for (var check : preflight) {
                try {
                    check.previousSampleTypes(graph, inputs, key -> stages.get(key).provenance()).forEach((id, previous) -> {
                        var stage = stages.get(id);
                        var facts = new HashMap<>(stage.provenance());
                        facts.put(CalculationPolicy.KEY, policy.name());
                        facts.put("previousSampleType", previous);
                        stages.put(id, new BoundStage(stage.plugin(), stage.version(), stage.parameters(), facts));
                    });
                } catch (IllegalArgumentException invalid) {
                    throw new SubmissionRejected("INCOMPATIBLE_INPUT", "inputs", invalid.getMessage());
                }
            }
        }
        return new Binding(definition, inputs, stages, engine);
    }

    private void checkIndexInputs(PipelineDefinition definition, Map<PortReference, String> required,
                                  Map<String, DataReference> inputs, List<Issue> issues) {
        if (required.isEmpty()) return;
        for (var input : definition.inputs()) {
            var expected = required.get(input.target());
            var ref = inputs.get(input.name());
            if (expected == null || ref == null) continue;
            try {
                // resolveInputs already verified the bytes. Read the catalogue grid without another payload scan.
                var bands = artifacts.rasterMetadataOnly(ref.artifactId(), input.type()).bandNames();
                var actual = bands.size() == 1 && bands.getFirst().equals(ref.metadata().get("operation"))
                        ? bands.getFirst() : "an unverified index";
                if (!expected.equals(actual)) issues.add(WorkflowValidator.indexMismatch(input.target(), expected, actual));
            } catch (ArtifactAccessException failure) {
                issues.add(new Issue("ARTIFACT_" + failure.reason(), "inputs/" + input.name(), failure.getMessage()));
            }
        }
    }

    private Set<DataType> consumerOutputs(String stage, WorkflowTopology graph) {
        var types = java.util.EnumSet.noneOf(DataType.class);
        for (var edge : graph.outgoing(stage)) {
            var next = graph.stage(edge.target().stageId());
            if (next.reference() instanceof StageReference.Plugin plugin) {
                registry.descriptor(plugin.id()).orElseThrow().ports().stream()
                        .filter(port -> port.direction() == PortDirection.OUTPUT)
                        .forEach(port -> types.add(port.type()));
            }
        }
        return Set.copyOf(types);
    }

    private Set<String> downstreamBands(String stage, WorkflowTopology graph) {
        var pending = new java.util.ArrayDeque<String>();
        var reachable = new java.util.HashSet<String>();
        var bands = new TreeSet<String>();
        pending.add(stage);
        while (!pending.isEmpty()) {
            var next = pending.remove();
            if (!reachable.add(next)) continue;
            for (var edge : graph.outgoing(next)) pending.add(edge.target().stageId());
            var downstream = graph.stage(next);
            if (!(downstream.reference() instanceof StageReference.Plugin plugin)) continue;
            var descriptor = registry.descriptor(plugin.id()).orElseThrow();
            var settings = descriptor.parameterSchema().resolve(downstream.parameters());
            for (var operation : descriptor.operations()) {
                if (settings.entrySet().containsAll(operation.preset().entrySet())) {
                    bands.addAll(operation.requiredBands());
                }
            }
        }
        return Set.copyOf(bands);
    }

    private static List<DataReference> upstream(String stage, WorkflowTopology graph,
                                                Map<String, DataReference> inputs) {
        return graph.upstreamInputs(stage).stream()
                .map(i -> inputs.get(i.name())).filter(java.util.Objects::nonNull).toList();
    }

    private Optional<ProcessingEngineResolver.Binding> resolveEngine(PipelineDefinition definition,
            Optional<PluginId> requested, Set<DataType> uploads, List<Issue> issues) {
        // All preparation stages share the single BUILD capability and selection.
        for (var stage : definition.stages()) {
            if (stage.reference() instanceof StageReference.Capability capability) {
                try {
                    return Optional.of(engines.resolve(capability.id(), requested, uploads));
                } catch (SubmissionRejected rejection) {
                    issues.addAll(rejection.issues());
                    return Optional.empty();
                }
            }
        }
        if (requested.isPresent()) {
            issues.add(new Issue("UNUSED_PROVIDER", "provider", "This pipeline has no preparation stage"));
        }
        return Optional.empty();
    }

    private Map<String, DataReference> resolveInputs(PipelineDefinition definition, Set<PortReference> optional,
            Map<String, ArtifactId> supplied, List<Issue> issues) throws IOException {
        // Different resolutions can share an upload. Never reuse verification across binds.
        record Source(ArtifactId id, DataType type) {}
        var verified = new HashMap<Source, DataReference>();
        var failures = new HashMap<Source, ArtifactAccessException>();
        var inputs = new HashMap<String, DataReference>();
        var extra = new TreeSet<>(supplied.keySet());
        for (var input : definition.inputs()) {
            extra.remove(input.name());
            var id = supplied.get(input.name());
            var location = "inputs/" + input.name();
            if (optional.contains(input.target()) && !supplied.containsKey(input.name())) {
                continue;
            }
            if (id == null) {
                issues.add(new Issue("MISSING_INPUT", location, "Supply an artifact for " + input.name()));
                continue;
            }
            var source = new Source(id, input.type());
            if (!verified.containsKey(source) && !failures.containsKey(source)) {
                try {
                    verified.put(source, artifacts.resolve(id, input.type()));
                } catch (ArtifactAccessException failure) {
                    failures.put(source, failure);
                }
            }
            var failure = failures.get(source);
            if (failure != null) {
                issues.add(new Issue("ARTIFACT_" + failure.reason(), location, failure.getMessage()));
            } else {
                inputs.put(input.name(), verified.get(source));
            }
        }
        for (var name : extra) {
            issues.add(new Issue("UNDECLARED_INPUT", "inputs/" + WorkflowValidator.segment(name),
                    "No declared input named " + name));
        }
        return inputs;
    }
}
