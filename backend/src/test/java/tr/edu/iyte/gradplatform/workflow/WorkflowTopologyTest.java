package tr.edu.iyte.gradplatform.workflow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static org.assertj.core.api.Assertions.*;
import static tr.edu.iyte.gradplatform.model.DataType.PREPARED_RASTER;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.ANALYSIS_TOOL;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.OUTPUT;

class WorkflowTopologyTest {
    private static final PluginId TOOL = new PluginId("pass-through");
    private static final PipelineStage A = stage("a");
    private static final PipelineStage B = stage("b");
    private static final PipelineInput INPUT = input("start", "a", "required");
    private static final PipelineResult RESULT = result("end", "b");
    private static final PipelineEdge AB = edge("ab", "a", "b", "required");

    private final CapabilityCatalogue catalogue = new CapabilityCatalogue();
    private final WorkflowValidator validator = new WorkflowValidator(
            new PluginRegistry(List.of(new PassThrough()), catalogue), catalogue, new TypeCompatibilityService());

    @Test
    void requiresStagesInputsAndResults() {
        assertThat(codes(graph(List.of(), List.of(), List.of(), List.of())))
                .containsExactly("EMPTY_GRAPH", "NO_INPUTS", "NO_RESULTS");
        assertThat(codes(graph(List.of(A, B), List.of(AB), List.of(), List.of(RESULT))))
                .contains("NO_INPUTS", "MISSING_BINDING");
        assertThat(codes(graph(List.of(A, B), List.of(AB), List.of(INPUT), List.of())))
                .containsExactly("NO_RESULTS");
    }

    @Test
    void checksAllIdentityNamespacesAndSeparatesEdgeIdsFromConnections() {
        var duplicates = graph(List.of(A, B, A), List.of(AB, edge("ab", "a", "b", "optional")),
                List.of(INPUT, input("start", "a", "optional")), List.of(RESULT, result("end", "a")));
        assertThat(validator.validate(duplicates)).extracting(WorkflowValidator.Issue::location)
                .containsExactly("stages/a", "inputs/start", "edges/ab", "results/end");
        var malformed = new PipelineDefinition("", 1, "Invalid", Map.of(), List.of(A, B, stage("a b")),
                List.of(edge("a/b", "a", "b", "required")), List.of(input(" ", "a", "required")),
                List.of(result("end.", "b")));
        assertThat(validator.validate(malformed)).filteredOn(issue -> issue.code().equals("INVALID_ID"))
                .extracting(WorkflowValidator.Issue::location)
                .containsExactly("id", "stages/a b", "inputs/ ", "edges/a~1b", "results/end.");
        assertThat(codes(twoStages(List.of(AB, edge("copy", "a", "b", "required")), List.of(INPUT))))
                .containsExactly("DUPLICATE_EDGE");
    }

    @Test
    void checksUnknownStagesAndPortsOnEdgesAndExternalBindings() {
        var invalid = graph(List.of(A, B), List.of(new PipelineEdge("bad", port("a", "unknown"), port("c", "required"))),
                List.of(input("start", "missing", "required")),
                List.of(new PipelineResult("end", PREPARED_RASTER, port("b", "missing"))));
        assertThat(validator.validate(invalid)).extracting(WorkflowValidator.Issue::code, WorkflowValidator.Issue::location)
                .contains(tuple("UNKNOWN_STAGE", "inputs/start/target"), tuple("UNKNOWN_PORT", "edges/bad/source"),
                        tuple("UNKNOWN_STAGE", "edges/bad/target"), tuple("UNKNOWN_PORT", "results/end/source"));
    }

    @Test
    void rejectsReversedPortsEvenWhenAllTypesMatch() {
        var invalid = graph(List.of(A, B), List.of(
                new PipelineEdge("inputs", port("a", "required"), port("b", "required")),
                edge("outputs", "a", "b", "out")), List.of(input("start", "a", "out")),
                List.of(new PipelineResult("end", PREPARED_RASTER, port("b", "optional"))));
        assertThat(validator.validate(invalid)).filteredOn(issue -> issue.code().equals("WRONG_DIRECTION"))
                .extracting(WorkflowValidator.Issue::location)
                .containsExactly("inputs/start/target", "edges/inputs/source", "edges/outputs/target", "results/end/source");
    }

    @Test
    void permitsEmptyOptionalInputsAndSharedOutputsButRequiresEveryMandatoryPort() {
        assertThat(codes(twoStages(List.of(AB), List.of(INPUT)))).isEmpty();
        var optional = edge("second", "a", "b", "optional");
        assertThat(codes(twoStages(List.of(AB, optional), List.of(INPUT)))).isEmpty();
        assertThat(codes(twoStages(List.of(AB), List.of(INPUT, input("extra", "b", "optional"))))).isEmpty();
        assertThat(validator.validate(twoStages(List.of(optional), List.of(INPUT))))
                .extracting(WorkflowValidator.Issue::code, WorkflowValidator.Issue::location)
                .containsExactly(tuple("MISSING_BINDING", "stages/b/ports/required"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"required", "optional"})
    void rejectsMultipleBindingsAcrossEverySourceCombination(String target) {
        var connection = edge("first", "a", "b", target);
        var external = input("other", "b", target);
        assertThat(codes(twoStages(List.of(connection), List.of(INPUT, external)))).contains("MULTIPLE_BINDINGS");
        assertThat(codes(twoStages(List.of(), List.of(INPUT, external, input("third", "b", target)))))
                .contains("MULTIPLE_BINDINGS");
        assertThat(codes(graph(List.of(A, B, stage("c")), List.of(connection, edge("second", "c", "b", target)),
                List.of(INPUT, input("third", "c", "required")), List.of(RESULT)))).contains("MULTIPLE_BINDINGS");
    }

    @Test
    void rejectsSelfAndLongerCyclesEvenWithValidBindingsAndPathsToResults() {
        assertThat(codes(twoStages(List.of(AB, edge("loop", "b", "b", "optional")), List.of(INPUT))))
                .containsExactly("SELF_CYCLE");
        var cycle = graph(List.of(A, B, stage("c")), List.of(AB, edge("bc", "b", "c", "required"),
                edge("ca", "c", "a", "optional")), List.of(INPUT), List.of(RESULT));
        assertThat(validator.validate(cycle)).extracting(WorkflowValidator.Issue::code, WorkflowValidator.Issue::location)
                .containsExactly(tuple("CYCLE", "edges/ca"));
    }

    @Test
    void walksDeepChainsWithoutRecursiveCalls() {
        var stages = new ArrayList<PipelineStage>();
        var edges = new ArrayList<PipelineEdge>();
        stages.add(A);
        var previous = A.id();
        for (int i = 0; i < 5000; i++) {
            var next = "node-" + i;
            stages.add(stage(next));
            edges.add(edge("edge-" + i, previous, next, "required"));
            previous = next;
        }
        var results = List.of(result("end", previous));
        assertThat(codes(graph(stages, edges, List.of(INPUT), results))).isEmpty();
        edges.add(edge("feedback", previous, "a", "optional"));
        assertThat(codes(graph(stages, edges, List.of(INPUT), results))).containsExactly("CYCLE");
    }

    @Test
    void visitsDisconnectedComponentsAndChecksBothPathDirections() {
        var disconnected = graph(List.of(A, B, stage("c"), stage("d")), List.of(AB,
                edge("cd", "c", "d", "required"), edge("dc", "d", "c", "required")),
                List.of(INPUT), List.of(RESULT, result("also", "c")));
        assertThat(codes(disconnected)).containsExactly("CYCLE", "UNREACHABLE_STAGE", "UNREACHABLE_STAGE");
        var unused = graph(List.of(A, B, stage("c")), List.of(AB, edge("ac", "a", "c", "required")),
                List.of(INPUT), List.of(RESULT));
        assertThat(validator.validate(unused)).extracting(WorkflowValidator.Issue::code, WorkflowValidator.Issue::location)
                .containsExactly(tuple("UNUSED_STAGE", "stages/c"));
        assertThat(codes(graph(unused.stages(), unused.edges(), unused.inputs(), List.of(RESULT, result("also", "c")))))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"condition", "fallback", "loop", "expression", "transform", "variadic"})
    void rejectsUnsupportedEdgeSemanticsOnDecode(String field) {
        var mapper = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        var json = mapper.writeValueAsString(twoStages(List.of(AB), List.of(INPUT)))
                .replace("\"edges\":[{", "\"edges\":[{\"" + field + "\":true,");
        assertThatThrownBy(() -> mapper.readValue(json, PipelineDefinition.class))
                .hasStackTraceContaining("Unknown workflow field: " + field);
    }

    private List<String> codes(PipelineDefinition definition) {
        return validator.validate(definition).stream().map(WorkflowValidator.Issue::code).toList();
    }

    private static PipelineDefinition twoStages(List<PipelineEdge> edges, List<PipelineInput> inputs) {
        return graph(List.of(A, B), edges, inputs, List.of(RESULT));
    }

    private static PipelineDefinition graph(List<PipelineStage> stages, List<PipelineEdge> edges,
                                            List<PipelineInput> inputs, List<PipelineResult> results) {
        return new PipelineDefinition("graph", 1, "Graph", Map.of(), stages, edges, inputs, results);
    }

    private static PipelineStage stage(String id) {
        return new PipelineStage(id, ANALYSIS_TOOL, new StageReference.Plugin(TOOL), Map.of());
    }

    private static PortReference port(String stage, String name) {
        return new PortReference(stage, name);
    }

    private static PipelineInput input(String name, String stage, String target) {
        return new PipelineInput(name, PREPARED_RASTER, port(stage, target));
    }

    private static PipelineResult result(String name, String stage) {
        return new PipelineResult(name, PREPARED_RASTER, port(stage, "out"));
    }

    private static PipelineEdge edge(String id, String from, String to, String target) {
        return new PipelineEdge(id, port(from, "out"), port(to, target));
    }

    private static final class PassThrough implements AnalysisTool {
        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor(TOOL, new PluginVersion("1.0.0"), "Pass through", "Test only",
                    ANALYSIS_TOOL, List.of(new PortDefinition("required", PortDirection.INPUT, PREPARED_RASTER, true),
                            new PortDefinition("optional", PortDirection.INPUT, PREPARED_RASTER, false),
                            new PortDefinition("out", OUTPUT, PREPARED_RASTER, true)), Set.of(), new ParameterSchema(Map.of()));
        }

        @Override
        public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                  ExecutionContext context) {
            throw new AssertionError("Validation must not execute plugins");
        }
    }
}
