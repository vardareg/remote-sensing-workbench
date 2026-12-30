package tr.edu.iyte.gradplatform.analysis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.execution.*;
import tr.edu.iyte.gradplatform.plugin.analysis.*;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.ingestion.GenericGeoTIFFIngestor;
import tr.edu.iyte.gradplatform.plugin.ingestion.Sentinel2Ingestor;
import tr.edu.iyte.gradplatform.plugin.processing.LightweightEngine;
import tr.edu.iyte.gradplatform.plugin.processing.MockEngine;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;
import tr.edu.iyte.gradplatform.workflow.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.*;

class SubmissionBinderTraversalTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final PluginId LIGHT = new PluginId("lightweight-engine");
    private static final int WARMUP = 200, BATCH = 80, ROUNDS = 9;
    private static volatile SubmissionBinder.Binding last;

    // Same input/output contract, real satellite band selection. Replace window I/O and GDAL only.
    private static final class TestReader implements DataIngestor, InputPreflight {
        private final PluginDescriptor contract = new Sentinel2Ingestor(null).descriptor();
        @Override public PluginDescriptor descriptor() { return contract; }
        @Override public Map<String, String> preflight(List<DataReference> sources, Map<String, Object> settings) {
            throw new AssertionError("Missing required bands");
        }
        @Override public Map<String, String> preflight(List<DataReference> sources, Map<String, Object> settings,
                                                       Set<String> bands) {
            if (sources.size() != 1 || sources.getFirst() != OfflineCatalogue.ARCHIVE) throw new AssertionError("Wrong source");
            var area = ProductRegion.from(settings);
            var selected = SatelliteBands.select(1, bands);
            var facts = new HashMap<String, String>();
            facts.put("requested", String.join(",", new TreeSet<>(bands)));
            facts.put("resolution", selected.metres() + " m");
            facts.put("width", Integer.toString((area.east() - area.west()) / selected.metres()));
            facts.put("height", Integer.toString((area.north() - area.south()) / selected.metres()));
            selected.roles().forEach(role -> facts.put(role + ".sha3", "fixture"));
            return Map.copyOf(facts);
        }
        @Override public Map<String, DataReference> execute(Map<String, DataReference> inputs,
                Map<String, Object> settings, ExecutionContext context) {
            throw new AssertionError("No raster execution in a binding benchmark");
        }
    }

    enum Scenario { JOIN_MOCK, JOIN_LIGHT, DUPLICATE, DUAL_GRID }
    private record Example(Scenario scenario, PipelineDefinition graph, Optional<PluginId> requested,
                           Map<String, ArtifactId> inputs) {}

    private static Example example(Scenario scenario, int copies) {
        var stages = new ArrayList<PipelineStage>();
        var edges = new ArrayList<PipelineEdge>();
        var inputs = new ArrayList<PipelineInput>();
        var supplied = new LinkedHashMap<String, ArtifactId>();
        var results = new ArrayList<PipelineResult>();
        boolean join = scenario == Scenario.JOIN_LIGHT || scenario == Scenario.JOIN_MOCK;
        var selection = new ProductRegion(32635, 467320, 4240420, 469320, 4242420);
        for (int i = 0; i < copies; i++) {
            var p = "b" + i + "-";
            int branches = scenario == Scenario.DUAL_GRID ? 2 : 1;
            for (int j = 0; j < branches; j++) {
                var prefix = j == 0 ? p : p + "sw-";
                var reader = prefix + "read";
                var prepare = prefix + "prepare";
                var index = prefix + "first";
                var name = prefix + "input";
                stages.add(new PipelineStage(reader, DATA_INGESTOR,
                        new StageReference.Plugin(new PluginId(join ? "generic-geotiff-ingestor" : Sentinel2Ingestor.ID)),
                        join ? Map.of() : selection.parameters()));
                stages.add(new PipelineStage(prepare, PROCESSING_ENGINE,
                        new StageReference.Capability(CapabilityCatalogue.RASTER_PREPARE), Map.of()));
                inputs.add(new PipelineInput(name, join ? UPLOADED_GEOTIFF : UPLOADED_PRODUCT, new PortReference(reader, "upload")));
                supplied.put(name, join ? OfflineCatalogue.FILE : OfflineCatalogue.PRODUCT);
                edges.add(edge(reader, "sourceRaster", prepare, "sourceRaster"));
                stages.add(tool(index, "band-math", Map.of("operation", j == 0 ? "NDVI" : "NDMI")));
                edges.add(edge(prepare, "preparedRaster", index, "raster"));
                if (!join) results.add(result(index, "result", DERIVED_RASTER));
            }
            if (branches == 2) continue;
            stages.add(tool(p + "water", "band-math", Map.of("operation", "NDWI")));
            edges.add(edge(p + "prepare", "preparedRaster", p + "water", "raster"));
            if (join) {
                stages.add(tool(p + "profile", "spectral-profile", Map.of("longitude", 26.625, "latitude", 38.32)));
                stages.add(tool(p + "join", "result-join", Map.of()));
                edges.add(edge(p + "prepare", "preparedRaster", p + "profile", "raster"));
                edges.add(edge(p + "first", "result", p + "join", "ndvi"));
                edges.add(edge(p + "water", "result", p + "join", "ndwi"));
                edges.add(edge(p + "profile", "result", p + "join", "profile"));
                results.add(result(p + "join", "bundle", RESULT_BUNDLE));
            } else {
                stages.add(tool(p + "copy", "band-math", Map.of("operation", "NDVI")));
                stages.add(tool(p + "area", "threshold-area", Map.of("threshold", 0.3)));
                edges.add(edge(p + "prepare", "preparedRaster", p + "copy", "raster"));
                edges.add(edge(p + "first", "result", p + "area", "index"));
                results.add(result(p + "water", "result", DERIVED_RASTER));
                results.add(result(p + "copy", "result", DERIVED_RASTER));
                results.add(result(p + "area", "report", THRESHOLD_REPORT));
            }
        }
        // Reverse the declaration order. No traversal may infer a dependency from adjacency in the list.
        var definition = new PipelineDefinition("probe", 1, scenario.name(), Map.of(), stages.reversed(), edges, inputs, results);
        return new Example(scenario, definition, scenario == Scenario.JOIN_MOCK ? Optional.empty() : Optional.of(LIGHT), supplied);
    }

    private static PipelineStage tool(String id, String plugin, Map<String, Object> parameters) {
        return new PipelineStage(id, ANALYSIS_TOOL, new StageReference.Plugin(new PluginId(plugin)), parameters);
    }

    private static PipelineEdge edge(String from, String output, String to, String input) {
        return new PipelineEdge(from + "." + to, new PortReference(from, output), new PortReference(to, input));
    }

    private static PipelineResult result(String stage, String port, DataType type) {
        return new PipelineResult(stage, type, new PortReference(stage, port));
    }

    private final OfflineCatalogue files = new OfflineCatalogue();
    private final CapabilityCatalogue catalogue = new CapabilityCatalogue();
    private final PluginRegistry plugins = new PluginRegistry(List.of(
            new GenericGeoTIFFIngestor(), new TestReader(), new MockEngine(catalogue, 0),
            new LightweightEngine(catalogue), new BandMathTool(), new SpectralProfileTool(JSON, null),
            new ResultJoinTool(JSON), new ThresholdAreaTool(JSON)), catalogue);
    private final ProcessingEngineResolver engines = new ProcessingEngineResolver(plugins,
            new DefaultPreparationProvider(plugins, catalogue, "mock-engine"));
    private final List<GraphPreflight> preflights = List.of(new SatellitePreflight(null, files));
    private final SubmissionBinder binder = create(new WorkflowValidator(plugins, catalogue, new TypeCompatibilityService()));

    private SubmissionBinder create(WorkflowValidator validator) {
        return new SubmissionBinder(null, validator, plugins, engines, files, preflights);
    }

    private SubmissionBinder.Binding checked(Example c) throws IOException {
        files.resolutions = 0;
        var bound = binder.bindDefinition(c.graph(), c.inputs(), c.requested());
        assertThat(files.resolutions).isOne();
        assertThat(bound.definition()).isEqualTo(c.graph());
        assertThat(bound.definition().results()).containsExactlyElementsOf(c.graph().results());
        assertThat(bound.stages()).hasSize(c.graph().stages().size());
        assertThat(bound.inputs()).containsOnlyKeys(c.inputs().keySet());
        c.inputs().forEach((key, id) -> assertThat(bound.inputs().get(key).artifactId()).isEqualTo(id));
        var engine = bound.engine().orElseThrow();
        assertThat(engine.provider().value()).isEqualTo(c.scenario() == Scenario.JOIN_MOCK ? "mock-engine" : "lightweight-engine");
        assertThat(engine.selection()).isEqualTo(c.requested().isEmpty() ?
                ProcessingEngineResolver.Selection.DEFAULT : ProcessingEngineResolver.Selection.EXPLICIT);
        for (int i = 0; i < c.graph().stages().size() / 6; i++) {
            var p = "b" + i + "-";
            var stages = bound.stages();
            assertThat(stages.get(p + "prepare").plugin()).isEqualTo(engine.provider());
            assertThat(stages.get(p + "first").parameters()).containsEntry("operation", "NDVI");
            if (c.scenario() == Scenario.DUAL_GRID) {
                assertThat(stages.get(p + "read").provenance()).containsEntry("resolution", "10 m").containsEntry("requested", "NIR,red");
                assertThat(stages.get(p + "sw-read").provenance()).containsEntry("resolution", "20 m").containsEntry("requested", "NIR,SWIR1");
                assertThat(stages.get(p + "sw-prepare").plugin()).isEqualTo(engine.provider());
                assertThat(stages.get(p + "first").provenance()).containsEntry("previousSampleType", "float32");
                assertThat(stages.get(p + "sw-first").parameters()).containsEntry("operation", "NDMI");
            } else if (c.scenario() == Scenario.DUPLICATE) {
                assertThat(stages.get(p + "read").provenance()).containsEntry("requested", "NIR,green,red");
                assertThat(stages.get(p + "first").provenance()).containsEntry("precision", "calibrated-ratio-v1");
                assertThat(stages.get(p + "copy").provenance()).containsEntry("previousSampleType", "float64");
                assertThat(stages.get(p + "area").provenance()).containsEntry("comparison", "GT");
            } else {
                assertThat(stages.get(p + "join").plugin().value()).isEqualTo("result-join");
                assertThat(stages.get(p + "water").parameters()).containsEntry("operation", "NDWI");
            }
        }
        return bound;
    }

    @Test
    void preservesIndependentErrorOrder() {
        var c = example(Scenario.DUAL_GRID, 1);
        var error = catchThrowableOfType(SubmissionRejected.class, () -> binder.bindDefinition(
                c.graph(), Map.of("z", OfflineCatalogue.FILE, "a", OfflineCatalogue.FILE), Optional.of(new PluginId("unknown"))));
        assertThat(error.issues()).extracting(WorkflowValidator.Issue::code).containsExactly(
                "MISSING_INPUT", "MISSING_INPUT", "UNDECLARED_INPUT", "UNDECLARED_INPUT", "UNKNOWN_PROVIDER");
        assertThat(error.issues()).extracting(WorkflowValidator.Issue::location).containsExactly(
                "inputs/b0-input", "inputs/b0-sw-input", "inputs/a", "inputs/z", "provider");
        System.out.println("BINDER_ERRORS " + JSON.writeValueAsString(error.issues()));
    }

    // Separate counting from timing: spies and iterators never enter a timed sample.
    private static final class Counter extends AbstractList<PipelineEdge> {
        final List<PipelineEdge> edges;
        int visits;
        int validation;
        int endpoints;
        int validationEndpoints;
        Counter(List<PipelineEdge> list) {
            edges = list.stream().map(e -> mock(PipelineEdge.class, withSettings().stubOnly().defaultAnswer(call -> {
                switch (call.getMethod().getName()) {
                    case "source": endpoints++; return e.source();
                    case "target": endpoints++; return e.target();
                    case "id": return e.id();
                    default: return call.getMethod().invoke(e, call.getArguments());
                }
            }))).toList();
        }
        @Override public int size() { return edges.size(); }
        @Override public PipelineEdge get(int i) { visits++; return edges.get(i); }
    }

    private Map<String, Integer> count(Example c, SubmissionBinder.Binding baseline) throws IOException {
        var counter = new Counter(c.graph().edges());
        var graph = spy(c.graph());
        doReturn(counter).when(graph).edges();
        var validator = new WorkflowValidator(plugins, catalogue, new TypeCompatibilityService()) {
            @Override public Inspection inspect(PipelineDefinition definition) {
                var validated = super.inspect(definition);
                counter.validation = counter.visits;
                counter.validationEndpoints = counter.endpoints;
                return validated;
            }
        };
        var counted = create(validator).bindDefinition(graph, c.inputs(), c.requested());
        assertThat(counted.inputs()).isEqualTo(baseline.inputs());
        assertThat(counted.engine()).isEqualTo(baseline.engine());
        assertThat(counted.stages()).isEqualTo(baseline.stages());
        assertThat(counter.validation).isEqualTo(c.graph().edges().size());
        assertThat(counter.visits).as("No full-list traversal after validation").isEqualTo(counter.validation);
        return Map.of("edges", counter.size(), "validationVisits", counter.validation,
                "bindingVisits", counter.visits - counter.validation, "bindingEndpoints", counter.endpoints - counter.validationEndpoints,
                "validationEndpoints", counter.validationEndpoints, "allVisits", counter.visits);
    }

    private List<Long> time(Example c) throws IOException {
        var samples = new ArrayList<Long>();
        for (int i = 0; i < WARMUP; i++) last = binder.bindDefinition(c.graph(), c.inputs(), c.requested());
        for (int i = 0; i < ROUNDS; i++) {
            long start = System.nanoTime();
            for (int j = 0; j < BATCH; j++) last = binder.bindDefinition(c.graph(), c.inputs(), c.requested());
            samples.add((System.nanoTime() - start) / BATCH);
        }
        return samples;
    }

    @Test
    void measureGraphPreparation() throws IOException {
        boolean measure = Boolean.getBoolean("binder.measure");
        var examples = new ArrayList<Example>();
        for (var scenario : Scenario.values()) for (int copies : List.of(1, 10)) examples.add(example(scenario, copies));
        var baseline = new LinkedHashMap<Example, SubmissionBinder.Binding>();
        var timings = new LinkedHashMap<Example, List<Long>>();
        for (var c : examples) {
            baseline.put(c, checked(c));
            if (!measure) continue;
            var times = time(c);
            assertThat(last).isEqualTo(baseline.get(c));
            timings.put(c, times);
        }
        var output = Path.of(System.getProperty("binder.output", "target/binder"));
        if (measure) Files.createDirectories(output);
        for (var c : examples) {
            var key = c.scenario() + "-" + c.graph().stages().size();
            var binding = baseline.get(c);
            List<String> plan = ReflectionTestUtils.invokeMethod(JobSubmissionService.class, "plan", c.graph());
            assertThat(plan).hasSize(c.graph().stages().size());
            for (var edge : c.graph().edges()) {
                assertThat(plan.indexOf(edge.source().stageId())).isLessThan(plan.indexOf(edge.target().stageId()));
            }
            var counts = count(c, binding);
            if (!measure) continue;
            JSON.writeValue(output.resolve(key + ".json").toFile(), Map.of("jobPlan", plan, "binding", binding));
            var record = new TreeMap<String, Object>();
            record.put("case", key);
            record.putAll(counts);
            record.put("batch", BATCH);
            record.put("warmup", WARMUP);
            record.put("ns", timings.get(c));
            System.out.println("BINDER_MEASURE " + JSON.writeValueAsString(record));
        }
    }
}
