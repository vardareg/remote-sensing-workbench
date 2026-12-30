package tr.edu.iyte.gradplatform.workflow;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

@Service
public class WorkflowValidator {
    private final PluginRegistry registry;
    private final CapabilityCatalogue catalogue;
    private final TypeCompatibilityService compatibility;

    public WorkflowValidator(PluginRegistry registry, CapabilityCatalogue catalogue,
                             TypeCompatibilityService compatibility) {
        this.registry = registry;
        this.catalogue = catalogue;
        this.compatibility = compatibility;
    }

    public record Issue(String code, String location, String message) {}

    private record Contract(PluginCategory category, List<PortDefinition> ports, ParameterSchema schema,
                            List<OperationDefinition> operations) {}

    // Pipeline IDs are indexed with their revision and appear in resource URLs.
    private static final int MAX_PIPELINE_ID_LENGTH = 255;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*+");

    /** Validate a reusable definition without selecting a provider or reading artifacts. */
    public List<Issue> validate(PipelineDefinition definition) {
        return inspect(definition).issues();
    }

    public record Inspection(List<Issue> issues, Set<PortReference> optionalInputs,
                             Map<PortReference, String> requiredIndices, WorkflowTopology topology) {}

    public static Issue indexMismatch(PortReference target, String expected, String received) {
        return new Issue("INDEX_MISMATCH", "stages/" + segment(target.stageId()) + "/ports/" + target.portName(),
                "Input " + target.portName() + " expects " + expected + " but received " + received + ".");
    }

    /** Reuse the validated port contracts when binding a saved revision. */
    public Inspection inspect(PipelineDefinition definition) {
        var optionalInputs = new HashSet<PortReference>();
        var issues = new ArrayList<Issue>();
        if (definition.id().length() > MAX_PIPELINE_ID_LENGTH) {
            issues.add(new Issue("INVALID_ID", "id", "Pipeline ID exceeds " + MAX_PIPELINE_ID_LENGTH + " characters"));
        } else {
            checkId(definition.id(), "id", issues);
        }
        if (definition.stages().isEmpty()) {
            issues.add(new Issue("EMPTY_GRAPH", "stages", "At least one stage is required"));
        }
        if (definition.inputs().isEmpty()) {
            issues.add(new Issue("NO_INPUTS", "inputs", "Declare at least one external input"));
        }
        if (definition.results().isEmpty()) {
            issues.add(new Issue("NO_RESULTS", "results", "Declare at least one result"));
        }

        var stages = new LinkedHashSet<String>();
        var resolvedStages = new HashSet<String>();
        var ports = new LinkedHashMap<PortReference, PortDefinition>();
        var requiredIndices = new LinkedHashMap<PortReference, String>();
        var producedIndices = new LinkedHashMap<PortReference, String>();
        for (var stage : definition.stages()) {
            var location = "stages/" + segment(stage.id());
            if (!register(stage.id(), "stages", stages, issues)) {
                continue;
            }
            var resolved = resolve(stage.reference());
            if (resolved.isEmpty()) {
                issues.add(switch (stage.reference()) {
                    case StageReference.Plugin plugin -> new Issue("MISSING_PLUGIN", location,
                            "No registered plugin " + plugin.id().value());
                    case StageReference.Capability capability -> new Issue("UNKNOWN_CAPABILITY", location,
                            "Unknown capability " + capability.id().value());
                });
                continue;
            }
            var contract = resolved.get();
            if (contract.category() != stage.category()) {
                issues.add(new Issue("CATEGORY_MISMATCH", location, "Expected " + contract.category()));
                continue;
            }
            if (stage.reference() instanceof StageReference.Plugin
                    && contract.category() == PluginCategory.PROCESSING_ENGINE) {
                issues.add(new Issue("CAPABILITY_REQUIRED", location, "Reference a processing capability instead of an engine"));
                continue;
            }
            resolvedStages.add(stage.id());
            var errors = contract.schema().validationErrors(stage.parameters());
            errors.forEach((name, message) ->
                    issues.add(new Issue("INVALID_PARAMETER", location + "/parameters/" + segment(name), message)));
            for (var port : contract.ports()) {
                var ref = new PortReference(stage.id(), port.name());
                ports.put(ref, port);
                if (port.requiredIndex() != null) requiredIndices.put(ref, port.requiredIndex());
                if (errors.isEmpty() && port.direction() == PortDirection.OUTPUT && port.type() == DataType.DERIVED_RASTER) {
                    var settings = contract.schema().resolve(stage.parameters());
                    var index = contract.operations().stream()
                            .filter(op -> op.outputPort().equals(port.name()) && op.displayType().equals("INDEX")
                                    && settings.entrySet().containsAll(op.preset().entrySet()))
                            .map(OperationDefinition::operationId).findFirst();
                    producedIndices.put(ref, index.orElse("a non-index output (" + port.name() + ")"));
                }
                if (port.direction() == PortDirection.INPUT && !port.required()) {
                    optionalInputs.add(ref);
                }
            }
        }
        var topology = new Bindings(stages, resolvedStages, ports, issues).check(definition, producedIndices);
        return new Inspection(List.copyOf(issues), Set.copyOf(optionalInputs), Map.copyOf(requiredIndices), topology);
    }

    private Optional<Contract> resolve(StageReference reference) {
        return switch (reference) {
            case StageReference.Plugin plugin -> registry.descriptor(plugin.id())
                    .map(d -> new Contract(d.category(), d.ports(), d.parameterSchema(), d.operations()));
            case StageReference.Capability capability -> catalogue.find(capability.id())
                    .map(c -> new Contract(c.category(), c.ports(), c.parameterSchema(), List.of()));
        };
    }

    // Escape variable path segments so a parameter name cannot add a location level.
    public static String segment(String value) {
        return value.replace("~", "~0").replace("/", "~1");
    }

    private static boolean register(String id, String group, Set<String> seen, List<Issue> issues) {
        checkId(id, group + "/" + segment(id), issues);
        if (!seen.add(id)) {
            issues.add(new Issue("DUPLICATE_ID", group + "/" + segment(id), "Duplicate identifier in " + group));
            return false;
        }
        return true;
    }

    public static boolean validPipelineId(String id) {
        return id != null && id.length() <= MAX_PIPELINE_ID_LENGTH && ID.matcher(id).matches();
    }

    private static void checkId(String id, String location, List<Issue> issues) {
        if (!ID.matcher(id).matches()) {
            issues.add(new Issue("INVALID_ID", location, "Expected alphanumeric segments separated by '.', '_' or '-'"));
        }
    }

    private record Candidate(String name, DataType type) {}

    private record Connection(PortReference source, PortReference target) {}

    private final class Bindings {
        private final Set<String> stages;
        private final Set<String> resolvedStages;
        private final Map<PortReference, PortDefinition> ports;
        private final List<Issue> issues;
        private final Set<PortReference> bound = new HashSet<>();
        private final Set<PortReference> pending = new HashSet<>();
        private final Set<Candidate> uncertainTargets = new HashSet<>();
        private final Set<Candidate> unknownStageInputs = new HashSet<>();
        private final Set<Candidate> unknownStageOutputs = new HashSet<>();
        private final Set<String> starts = new HashSet<>();
        private final Set<String> ends = new HashSet<>();

        Bindings(Set<String> stages, Set<String> resolvedStages, Map<PortReference, PortDefinition> ports,
                 List<Issue> issues) {
            this.stages = stages;
            this.resolvedStages = resolvedStages;
            this.ports = ports;
            this.issues = issues;
        }

        WorkflowTopology check(PipelineDefinition definition, Map<PortReference, String> producedIndices) {
            var topology = new WorkflowTopology(definition);
            var inputs = new HashSet<String>();
            for (var input : definition.inputs()) {
                register(input.name(), "inputs", inputs, issues);
                var location = "inputs/" + segment(input.name());
                starts.add(input.target().stageId());
                var target = port(input.target(), PortDirection.INPUT, location + "/target");
                if (target != null) {
                    bind(input.target(), location);
                    checkType(input.type(), target.type(), location);
                } else {
                    unresolvedInput(input.target(), input.type());
                }
            }

            var edges = new HashSet<String>();
            var connections = new HashSet<Connection>();
            for (var edge : definition.edges()) {
                register(edge.id(), "edges", edges, issues);
                var location = "edges/" + segment(edge.id());
                if (!connections.add(new Connection(edge.source(), edge.target()))) {
                    issues.add(new Issue("DUPLICATE_EDGE", location, "This connection already exists"));
                    continue;
                }
                var source = port(edge.source(), PortDirection.OUTPUT, location + "/source");
                var target = port(edge.target(), PortDirection.INPUT, location + "/target");
                if (source != null && target != null) {
                    bind(edge.target(), location);
                    topology.connect(edge);
                    checkType(source.type(), target.type(), location);
                    var index = producedIndices.get(edge.source());
                    if (target.requiredIndex() != null && index != null && !target.requiredIndex().equals(index)) {
                        issues.add(indexMismatch(edge.target(), target.requiredIndex(), index));
                    }
                } else {
                    // A broken link cannot prove a cycle or a second binding. Its
                    // two halves may still explain an otherwise disconnected path.
                    if (target == null) {
                        unresolvedInput(edge.target(), source == null ? null : source.type());
                    } else {
                        pending.add(edge.target());
                    }
                    if (source == null) {
                        unresolvedOutput(edge.source(), target == null ? null : target.type());
                    }
                    starts.add(edge.target().stageId());
                    ends.add(edge.source().stageId());
                }
            }

            var results = new HashSet<String>();
            for (var result : definition.results()) {
                register(result.name(), "results", results, issues);
                var location = "results/" + segment(result.name());
                ends.add(result.source().stageId());
                var source = port(result.source(), PortDirection.OUTPUT, location + "/source");
                if (source != null) {
                    checkType(source.type(), result.type(), location);
                } else {
                    unresolvedOutput(result.source(), result.type());
                }
            }

            ports.forEach((ref, port) -> {
                if (port.direction() == PortDirection.INPUT) {
                    if (bound.contains(ref) || pending.contains(ref)) {
                        return;
                    }
                    if (unknownStageInputs.contains(new Candidate(ref.portName(), port.type()))) {
                        starts.add(ref.stageId());
                    } else if (port.required() && !uncertainTargets.contains(new Candidate(ref.stageId(), port.type()))) {
                        issues.add(new Issue("MISSING_BINDING", "stages/" + segment(ref.stageId()) + "/ports/" + ref.portName(),
                                "Required input has no binding"));
                    }
                } else if (unknownStageOutputs.contains(new Candidate(ref.portName(), port.type()))) {
                    ends.add(ref.stageId());
                }
            });
            // An absent boundary already has its own diagnostic. Broken links
            // must not turn it into a partial reachability check.
            starts.retainAll(stages);
            ends.retainAll(stages);
            if (definition.inputs().isEmpty()) {
                starts.clear();
            }
            if (definition.results().isEmpty()) {
                ends.clear();
            }
            topology.check(stages, starts, ends, issues);
            return topology;
        }

        private void bind(PortReference ref, String location) {
            if (!bound.add(ref)) {
                issues.add(new Issue("MULTIPLE_BINDINGS", location + "/target", "Input already has a binding"));
            }
        }

        private PortDefinition port(PortReference ref, PortDirection expected, String location) {
            if (!stages.contains(ref.stageId())) {
                issues.add(new Issue("UNKNOWN_STAGE", location, "Unknown stage " + ref.stageId()));
                return null;
            }
            if (!resolvedStages.contains(ref.stageId())) {
                return null;
            }
            var port = ports.get(ref);
            if (port == null) {
                issues.add(new Issue("UNKNOWN_PORT", location, "Unknown port " + ref.portName()));
            } else if (port.direction() != expected) {
                issues.add(new Issue("WRONG_DIRECTION", location, "Expected " + expected + " port " + ref.portName()));
            } else {
                return port;
            }
            return null;
        }

        // A typo can explain a missing binding only if the other end could supply its type.
        private void unresolvedInput(PortReference target, DataType sourceType) {
            for (var type : DataType.values()) {
                if (sourceType == null || compatibility.isCompatible(sourceType, type)) {
                    if (stages.contains(target.stageId())) {
                        uncertainTargets.add(new Candidate(target.stageId(), type));
                    } else {
                        unknownStageInputs.add(new Candidate(target.portName(), type));
                    }
                }
            }
        }

        private void unresolvedOutput(PortReference source, DataType targetType) {
            if (!stages.contains(source.stageId())) {
                for (var type : DataType.values()) {
                    if (targetType == null || compatibility.isCompatible(type, targetType)) {
                        unknownStageOutputs.add(new Candidate(source.portName(), type));
                    }
                }
            }
        }

        private void checkType(DataType source, DataType target, String location) {
            if (!compatibility.isCompatible(source, target)) {
                issues.add(new Issue("TYPE_MISMATCH", location, "Cannot bind " + source + " to " + target));
            }
        }
    }
}
