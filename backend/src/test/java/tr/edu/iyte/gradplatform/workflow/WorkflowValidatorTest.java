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
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.ingestion.GenericGeoTIFFIngestor;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static org.assertj.core.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.*;
import static tr.edu.iyte.gradplatform.workflow.PipelineFixtures.*;

class WorkflowValidatorTest {
    private final CapabilityCatalogue catalogue = new CapabilityCatalogue();
    private final List<Plugin> plugins = List.of(new GenericGeoTIFFIngestor(),
            new Tool(NDVI), new Tool(NDWI), new Tool(PROFILE), new Tool(JOIN));
    private final WorkflowValidator validator = validator(plugins);

    @Test
    void acceptsBothDefinitionsWithoutUploadOrRegisteredEngine() {
        assertThat(validator.validate(linear())).isEmpty();
        assertThat(validator.validate(branching())).isEmpty();
    }

    @Test
    void neverLooksUpAProviderOrConsultsAnEngineAfterRegistration() {
        var beans = new ArrayList<>(plugins);
        var engine = new Engine();
        beans.add(engine);
        var withEngine = validator(beans);
        engine.registered = true;
        assertThat(withEngine.validate(branching())).isEmpty();
        var concrete = new PipelineStage("prepare", PROCESSING_ENGINE,
                new StageReference.Plugin(new PluginId("engine")), Map.of());
        assertThat(withEngine.validate(replace(linear(), concrete)))
                .extracting(WorkflowValidator.Issue::code).containsExactly("CAPABILITY_REQUIRED");
    }

    @Test
    void reportsMissingContractsWithoutCascadingBindingOrParameterErrors() {
        var missing = new PipelineStage("ingest", DATA_INGESTOR,
                new StageReference.Plugin(new PluginId("absent")), Map.of("bad", 1));
        var unknown = new PipelineStage("prepare", PROCESSING_ENGINE,
                new StageReference.Capability(new CapabilityId("absent")), Map.of("bad", 1));
        var graph = replace(replace(linear(), missing), unknown);
        assertThat(validator.validate(graph)).extracting(WorkflowValidator.Issue::code)
                .containsExactly("MISSING_PLUGIN", "UNKNOWN_CAPABILITY");
    }

    @Test
    void checksCategoryAgainstBothKindsOfContract() {
        var graph = linear();
        for (var stage : graph.stages()) {
            var forged = new PipelineStage(stage.id(), ANALYSIS_TOOL, stage.reference(), Map.of());
            assertThat(validator.validate(replace(graph, forged)))
                    .extracting(WorkflowValidator.Issue::code).containsExactly("CATEGORY_MISMATCH");
        }
    }

    @Test
    void checksStageParametersAgainstTheReferencedSchemaInNameOrder() {
        var pixel = new PipelineStage("pixel", ANALYSIS_TOOL, new StageReference.Plugin(PROFILE.id()),
                Map.of("x", -1, "y", "1", "extra", true));
        var invalid = replace(branching(), pixel);
        assertThat(validator.validate(invalid)).extracting(WorkflowValidator.Issue::location)
                .containsExactly("stages/pixel/parameters/extra", "stages/pixel/parameters/x", "stages/pixel/parameters/y");
        var missing = new PipelineStage("pixel", ANALYSIS_TOOL, pixel.reference(), Map.of("x", 1));
        assertThat(validator.validate(replace(branching(), missing)))
                .extracting(WorkflowValidator.Issue::location).containsExactly("stages/pixel/parameters/y");
        var prepare = new PipelineStage("prepare", PROCESSING_ENGINE,
                new StageReference.Capability(PREPARE.id()), Map.of("provider", "engine"));
        assertThat(validator.validate(replace(linear(), prepare))).extracting(WorkflowValidator.Issue::code)
                .containsExactly("INVALID_PARAMETER");
    }

    @Test
    void typoInRasterJoinPortDoesNotHideMissingSpectralProfile() {
        var graph = branching();
        var edges = new ArrayList<>(graph.edges());
        edges.removeLast(); // No profile binding.
        var water = edges.removeLast();
        edges.add(new PipelineEdge(water.id(), water.source(), new PortReference("collect", "typo")));
        var invalid = new PipelineDefinition(graph.id(), graph.revision(), graph.name(), graph.parameters(),
                graph.stages(), edges, graph.inputs(), graph.results());
        assertThat(validator.validate(invalid)).extracting(WorkflowValidator.Issue::code, WorkflowValidator.Issue::location)
                .containsExactly(tuple("UNKNOWN_PORT", "edges/ndwi/target"),
                        tuple("MISSING_BINDING", "stages/collect/ports/profile"), tuple("UNUSED_STAGE", "stages/pixel"));
    }

    @Test
    void rejectsForgedBoundaryTypesAndAnIncompatibleEdgeUsingAuthoritativePorts() {
        var graph = branching();
        var edges = new ArrayList<>(graph.edges());
        edges.set(3, new PipelineEdge("bad", new PortReference("ingest", "sourceRaster"),
                new PortReference("pixel", "raster")));
        var forged = new PipelineDefinition(graph.id(), graph.revision(), graph.name(), graph.parameters(),
                graph.stages(), edges,
                List.of(new PipelineInput("image", DataType.SOURCE_RASTER, graph.inputs().getFirst().target())),
                List.of(new PipelineResult("analysis", DataType.DERIVED_RASTER, graph.results().getFirst().source())));
        assertThat(validator.validate(forged)).extracting(WorkflowValidator.Issue::code,
                WorkflowValidator.Issue::location).containsExactly(
                tuple("TYPE_MISMATCH", "inputs/image"), tuple("TYPE_MISMATCH", "edges/bad"),
                tuple("TYPE_MISMATCH", "results/analysis"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stageId", "source", "category", "kind"})
    void rejectsInjectedTypeFieldsEvenWithLenientJsonSettings(String field) {
        var mapper = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        var json = mapper.writeValueAsString(linear());
        var forged = json.replace("\"" + field + "\":", "\"type\":\"DERIVED_RASTER\",\"" + field + "\":");
        assertThatThrownBy(() -> mapper.readValue(forged, PipelineDefinition.class))
                .hasStackTraceContaining("Unknown workflow field: type");
    }

    private PipelineDefinition replace(PipelineDefinition graph, PipelineStage replacement) {
        var stages = graph.stages().stream()
                .map(stage -> stage.id().equals(replacement.id()) ? replacement : stage).toList();
        return new PipelineDefinition(graph.id(), graph.revision(), graph.name(), graph.parameters(),
                stages, graph.edges(), graph.inputs(), graph.results());
    }

    private WorkflowValidator validator(List<Plugin> beans) {
        var registry = new PluginRegistry(beans, catalogue) {
            @Override
            public List<Plugin> providers(CapabilityId id) {
                throw new AssertionError("Definition validation must not look up providers");
            }
        };
        return new WorkflowValidator(registry, catalogue, new TypeCompatibilityService());
    }

    private interface Fixture extends Plugin {
        @Override
        default PluginReadiness readiness() {
            throw new AssertionError("Validation must not check readiness");
        }

        @Override
        default Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                   ExecutionContext context) {
            throw new AssertionError("Validation must not execute a plugin");
        }
    }

    private record Tool(PluginDescriptor descriptor) implements Fixture, AnalysisTool {}

    private static final class Engine implements Fixture, ProcessingEngine {
        private boolean registered;

        @Override
        public PluginDescriptor descriptor() {
            if (registered) {
                throw new AssertionError("Validation must not query an engine");
            }
            return new PluginDescriptor(new PluginId("engine"), new PluginVersion("1.0.0"), "Engine",
                    "Test engine", PROCESSING_ENGINE, PREPARE.ports(), Set.of(PREPARE.id()), PREPARE.parameterSchema());
        }
    }
}
