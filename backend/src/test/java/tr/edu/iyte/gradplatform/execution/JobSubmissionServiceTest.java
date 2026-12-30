package tr.edu.iyte.gradplatform.execution;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.workflow.*;

import static org.assertj.core.api.Assertions.assertThat;

class JobSubmissionServiceTest {
    @Test
    void newlyReadyStageCanPrecedeAnOlderReadyStage() {
        var first = ingest("a");
        var independent = ingest("z");
        var prepare = new PipelineStage("b", PluginCategory.PROCESSING_ENGINE,
                new StageReference.Capability(CapabilityCatalogue.RASTER_PREPARE), Map.of());
        var graph = new PipelineDefinition("two", 1, "Two images", Map.of(),
                List.of(independent, prepare, first),
                List.of(new PipelineEdge("source", new PortReference("a", "sourceRaster"),
                        new PortReference("b", "sourceRaster"))),
                List.of(new PipelineInput("left", DataType.UPLOADED_GEOTIFF, new PortReference("a", "upload")),
                        new PipelineInput("right", DataType.UPLOADED_GEOTIFF, new PortReference("z", "upload"))),
                List.of(new PipelineResult("prepared", DataType.PREPARED_RASTER, new PortReference("b", "preparedRaster")),
                        new PipelineResult("source", DataType.SOURCE_RASTER, new PortReference("z", "sourceRaster"))));
        assertThat(JobSubmissionService.plan(graph)).containsExactly("a", "b", "z");
    }

    private PipelineStage ingest(String id) {
        return new PipelineStage(id, PluginCategory.DATA_INGESTOR,
                new StageReference.Plugin(new PluginId("generic-geotiff-ingestor")), Map.of());
    }
}
