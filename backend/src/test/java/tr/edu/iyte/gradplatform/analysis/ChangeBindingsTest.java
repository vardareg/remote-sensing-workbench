package tr.edu.iyte.gradplatform.analysis;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.workflow.*;

import static org.assertj.core.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.*;

@SpringBootTest
class ChangeBindingsTest {
    @Autowired SatellitePreflight check;
    @Autowired WorkflowValidator validator;
    @Autowired JsonMapper json;

    private DataReference product(String date, int x, boolean complete) {
        var time = Instant.parse(date + "T09:00:00Z");
        var bands = List.of("SR_B4", "SR_B5", "QA_PIXEL", "QA_RADSAT").stream()
                .filter(code -> complete || !code.equals("SR_B4"))
                .map(code -> new ProductMetadata.Band(code, "SR", "DN", null, null, 10, null,
                        "verified", .0000275, -.2)).toList();
        var grid = new ProductMetadata.Grid(30, 32635, List.of(x, 30, 0, 4200000, 0, -30), 6, 4, 0, bands);
        var metadata = new ProductMetadata(2, "LC08_L2SR_" + date, "fixture", "test", time, time,
                "test", "SR_B4", Map.of(), List.of(grid), Map.of());
        return new DataReference(ArtifactId.generate(), DataType.UPLOADED_PRODUCT, "application/x-tar",
                100, "SHA-256", "test", Map.of("inspection", json.writeValueAsString(metadata)));
    }

    private PipelineDefinition graph(String later) {
        var area = new ProductRegion(32635, 400000, 4199880, 400180, 4200000, true);
        var stages = new ArrayList<PipelineStage>();
        var edges = new ArrayList<PipelineEdge>();
        var inputs = new ArrayList<PipelineInput>();
        stages.add(new PipelineStage("difference", ANALYSIS_TOOL,
                new StageReference.Plugin(new PluginId("index-change")), Map.of()));
        for (String role : List.of("after", "before")) {
            String reader = "read-" + role, prep = "prep-" + role;
            inputs.add(new PipelineInput(role, DataType.UPLOADED_PRODUCT, new PortReference(reader, "upload")));
            stages.add(new PipelineStage(reader, DATA_INGESTOR,
                    new StageReference.Plugin(new PluginId("landsat-c2-l2")), area.parameters()));
            stages.add(new PipelineStage(prep, PROCESSING_ENGINE,
                    new StageReference.Capability(new CapabilityId("raster.prepare")), Map.of()));
            stages.add(new PipelineStage(role, ANALYSIS_TOOL, new StageReference.Plugin(new PluginId("band-math")),
                    Map.of("operation", role.equals("after") ? later : "NDVI")));
            edges.add(new PipelineEdge(reader, new PortReference(reader, "sourceRaster"), new PortReference(prep, "sourceRaster")));
            edges.add(new PipelineEdge(prep, new PortReference(prep, "preparedRaster"), new PortReference(role, "raster")));
            edges.add(new PipelineEdge(role, new PortReference(role, "result"), new PortReference("difference", role)));
        }
        return new PipelineDefinition("test", 1, "Test", Map.of(), stages, edges, inputs, List.of(
                new PipelineResult("delta", DataType.DERIVED_RASTER, new PortReference("difference", "difference"))));
    }

    private Map<String, Map<String, String>> bind(String index, DataReference later) {
        var inspection = validator.inspect(graph(index));
        assertThat(inspection.issues()).isEmpty();
        return check.resolve(inspection.topology(), Map.of("before", product("2025-09-08", 400000, true),
                "after", later), reader -> Set.of("red", "NIR"));
    }

    @Test
    void validatesNamedBranchesRegardlessOfOrdering() {
        var facts = bind("NDVI", product("2025-09-16", 399970, true));
        assertThat(facts.get("read-after")).containsEntry("sourceColumn", "1").containsEntry("width", "5")
                .containsEntry("alignment", "native-window-v1")
                .containsEntry("targetGrid", facts.get("read-before").get("targetGrid"));
        assertThat(facts.get("difference")).containsEntry("beforeDate", "2025-09-08")
                .containsEntry("afterDate", "2025-09-16").containsEntry("order", "after - before");
    }

    @Test
    void upstreamInputsFollowDeclarationOrderEvenWhenEdgesAreReversed() {
        var sample = graph("NDVI");
        var reversed = new PipelineDefinition(sample.id(), sample.revision(), sample.name(), sample.parameters(),
                sample.stages(), sample.edges().reversed(), sample.inputs(), sample.results());
        var inspection = validator.inspect(reversed);
        assertThat(inspection.issues()).isEmpty();
        var topology = inspection.topology();
        assertThat(topology.upstreamInputs("difference")).extracting(PipelineInput::name).containsExactly("after", "before");
        assertThat(topology.producer(new PortReference("difference", "before")).id()).isEqualTo("before");
        assertThat(topology.producer(new PortReference("read-before", "upload"))).isNull();
        assertThatThrownBy(() -> topology.outgoing("before").clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void refusesDifferentIndicesMissingBandsReversedDatesAndDisjointCoverage() {
        assertThatIllegalArgumentException().isThrownBy(() -> bind("NDWI", product("2025-09-16", 400000, true)))
                .withMessageContaining("same index");
        assertThatIllegalArgumentException().isThrownBy(() -> bind("NDVI", product("2025-09-16", 400000, false)))
                .withMessageContaining("SR_B4");
        assertThatIllegalArgumentException().isThrownBy(() -> bind("NDVI", product("2025-09-08", 400000, true)))
                .withMessageContaining("different acquisition dates");
        assertThatIllegalArgumentException().isThrownBy(() -> bind("NDVI", product("2025-09-07", 400000, true)))
                .withMessageContaining("earlier");
        assertThatIllegalArgumentException().isThrownBy(() -> bind("NDVI", product("2025-09-16", 500000, true)))
                .withMessageContaining("overlapping");
    }
}
