package tr.edu.iyte.gradplatform.workflow;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PipelineDefinitionTest {
    private final JsonMapper mapper = new JsonMapper();

    @Test
    void reloadsLinearDefinitionWithoutBindingAnEngineOrUpload() {
        var graph = roundTrip(PipelineFixtures.linear());
        assertThat(graph.stages().getFirst().reference())
                .isEqualTo(new StageReference.Plugin(PipelineFixtures.INGEST.id()));
        assertThat(graph.stages().getLast().reference())
                .isEqualTo(new StageReference.Capability(CapabilityCatalogue.RASTER_PREPARE));
        assertThat(graph.inputs().getFirst().target()).isEqualTo(new PortReference("ingest", "upload"));
        assertThat(graph.results().getFirst().source()).isEqualTo(new PortReference("prepare", "preparedRaster"));
    }

    @Test
    void reloadsSharedOutputAndThreeDistinctJoinInputs() {
        var graph = roundTrip(PipelineFixtures.branching());
        assertThat(graph.edges()).filteredOn(edge -> edge.source().equals(new PortReference("prepare", "preparedRaster")))
                .extracting(PipelineEdge::target)
                .containsExactly(new PortReference("vegetation", "raster"), new PortReference("water", "raster"),
                        new PortReference("pixel", "raster"));
        assertThat(graph.edges()).filteredOn(edge -> edge.target().stageId().equals("collect"))
                .extracting(edge -> edge.target().portName()).containsExactly("ndvi", "ndwi", "profile");
        assertThat(graph.results().getFirst().source()).isEqualTo(new PortReference("collect", "bundle"));
    }

    @Test
    void snapshotsCollectionsAndScalarParameters() {
        var base = PipelineFixtures.linear();
        var stages = new ArrayList<>(base.stages());
        var parameters = new HashMap<String, Object>(Map.of("enabled", true, "threshold", 0.25));
        var graph = new PipelineDefinition(base.id(), 3, base.name(), parameters, stages,
                base.edges(), base.inputs(), base.results());
        stages.clear();
        parameters.clear();
        assertThat(graph.stages()).isEqualTo(base.stages());
        assertThat(roundTrip(graph).parameters()).containsExactlyInAnyOrderEntriesOf(Map.of("enabled", true, "threshold", 0.25));
        assertThatThrownBy(() -> graph.edges().clear()).isInstanceOf(UnsupportedOperationException.class);
        var stage = graph.stages().getFirst();
        assertThatThrownBy(() -> new PipelineStage(stage.id(), stage.category(), stage.reference(), Map.of("nested", stages)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private PipelineDefinition roundTrip(PipelineDefinition definition) {
        var json = mapper.writeValueAsString(definition);
        var loaded = mapper.readValue(json, PipelineDefinition.class);
        assertThat(loaded).isEqualTo(definition);
        return loaded;
    }
}
