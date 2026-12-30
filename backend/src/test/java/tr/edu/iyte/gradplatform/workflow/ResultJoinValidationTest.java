package tr.edu.iyte.gradplatform.workflow;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.plugin.analysis.BandMathTool;
import tr.edu.iyte.gradplatform.plugin.analysis.ResultJoinTool;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static tr.edu.iyte.gradplatform.model.DataType.*;

class ResultJoinValidationTest {
    private final CapabilityCatalogue catalogue = new CapabilityCatalogue();
    private final WorkflowValidator validator = new WorkflowValidator(
            new PluginRegistry(List.of(new BandMathTool(), new ResultJoinTool(new JsonMapper())), catalogue),
            catalogue, new TypeCompatibilityService());

    private static PipelineStage tool(String id, String plugin, Map<String, Object> parameters) {
        return new PipelineStage(id, PluginCategory.ANALYSIS_TOOL, new StageReference.Plugin(new PluginId(plugin)), parameters);
    }

    private static PipelineDefinition bundle(String first, String second) {
        return new PipelineDefinition("join", 1, "Bundle", Map.of(), List.of(
                tool("first", "band-math", Map.of("operation", first)),
                tool("second", "band-math", Map.of("operation", second)),
                tool("collect", "result-join", Map.of())),
                List.of(new PipelineEdge("a", new PortReference("first", "result"), new PortReference("collect", "ndvi")),
                        new PipelineEdge("b", new PortReference("second", "result"), new PortReference("collect", "ndwi"))),
                List.of(new PipelineInput("one", PREPARED_RASTER, new PortReference("first", "raster")),
                        new PipelineInput("two", PREPARED_RASTER, new PortReference("second", "raster")),
                        new PipelineInput("profile", SPECTRAL_PROFILE, new PortReference("collect", "profile"))),
                List.of(new PipelineResult("result", RESULT_BUNDLE, new PortReference("collect", "bundle"))));
    }

    @Test
    void checksBothPortsInEdgeOrderAfterChangingAnOperation() {
        assertThat(validator.validate(bundle("NDVI", "NDWI"))).isEmpty();
        assertThat(validator.validate(bundle("NDWI", "NDVI"))).containsExactly(
                new WorkflowValidator.Issue("INDEX_MISMATCH", "stages/collect/ports/ndvi", "Input ndvi expects NDVI but received NDWI."),
                new WorkflowValidator.Issue("INDEX_MISMATCH", "stages/collect/ports/ndwi", "Input ndwi expects NDWI but received NDVI."));
    }

    @Test
    void rejectsRepeatedOrUnrelatedIndicesWithoutCascadingInvalidParameters() {
        assertThat(validator.validate(bundle("NDVI", "NDVI"))).extracting(WorkflowValidator.Issue::location)
                .containsExactly("stages/collect/ports/ndwi");
        assertThat(validator.validate(bundle("NDMI", "NDWI"))).extracting(WorkflowValidator.Issue::message)
                .containsExactly("Input ndvi expects NDVI but received NDMI.");
        assertThat(validator.validate(bundle("unknown", "NDWI"))).extracting(WorkflowValidator.Issue::code)
                .containsExactly("INVALID_PARAMETER");
    }
}
