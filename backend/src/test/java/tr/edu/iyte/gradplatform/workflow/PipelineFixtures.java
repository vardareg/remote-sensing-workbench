package tr.edu.iyte.gradplatform.workflow;

import java.util.List;
import java.util.Map;
import java.util.Set;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.ingestion.GenericGeoTIFFIngestor;

import static tr.edu.iyte.gradplatform.model.DataType.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

final class PipelineFixtures {
    static final PluginDescriptor INGEST = new GenericGeoTIFFIngestor().descriptor();
    static final CapabilityContract PREPARE = new CapabilityCatalogue().require(CapabilityCatalogue.RASTER_PREPARE);
    static final PluginDescriptor NDVI = analysis("ndvi", DERIVED_RASTER);
    static final PluginDescriptor NDWI = analysis("ndwi", DERIVED_RASTER);
    static final PluginDescriptor PROFILE = analysis("profile", SPECTRAL_PROFILE);
    static final PluginDescriptor JOIN = new PluginDescriptor(
            new PluginId("join"), new PluginVersion("1.0.0"), "Join", "Bundle three results",
            PluginCategory.ANALYSIS_TOOL, List.of(
                    new PortDefinition("ndvi", INPUT, DERIVED_RASTER, true),
                    new PortDefinition("ndwi", INPUT, DERIVED_RASTER, true),
                    new PortDefinition("profile", INPUT, SPECTRAL_PROFILE, true),
                    new PortDefinition("bundle", OUTPUT, RESULT_BUNDLE, true)
            ), Set.of(), new ParameterSchema(Map.of()));

    private static PluginDescriptor analysis(String id, DataType output) {
        var coordinate = new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), 0.0, null);
        var schema = output == SPECTRAL_PROFILE
                ? new ParameterSchema(Map.of("x", coordinate, "y", coordinate))
                : new ParameterSchema(Map.of());
        return new PluginDescriptor(new PluginId(id), new PluginVersion("1.0.0"), id, "Test " + id,
                PluginCategory.ANALYSIS_TOOL, List.of(
                        new PortDefinition("raster", INPUT, PREPARED_RASTER, true),
                        new PortDefinition("result", OUTPUT, output, true)
                ), Set.of(), schema, List.of(new OperationDefinition("test", "Test " + id, Map.of(),
                        id.equals("ndvi"), List.of(), "raster", "result", "TEST")));
    }

    private static PipelineStage plugin(String id, PluginDescriptor descriptor, Map<String, Object> parameters) {
        return new PipelineStage(id, descriptor.category(), new StageReference.Plugin(descriptor.id()), parameters);
    }

    static PipelineDefinition linear() {
        return new PipelineDefinition("raster", 1, "Prepare raster", Map.of(), List.of(
                plugin("ingest", INGEST, Map.of()),
                new PipelineStage("prepare", PREPARE.category(), new StageReference.Capability(PREPARE.id()), Map.of())
        ), List.of(new PipelineEdge("source", new PortReference("ingest", "sourceRaster"),
                new PortReference("prepare", "sourceRaster"))),
                List.of(new PipelineInput("image", UPLOADED_GEOTIFF, new PortReference("ingest", "upload"))),
                List.of(new PipelineResult("prepared", PREPARED_RASTER, new PortReference("prepare", "preparedRaster"))));
    }

    static PipelineDefinition branching() {
        var base = linear();
        var prepared = base.results().getFirst().source();
        return new PipelineDefinition(base.id(), 2, "Analyze raster", Map.of("label", "İzmir"), List.of(
                base.stages().getFirst(), base.stages().getLast(),
                plugin("vegetation", NDVI, Map.of()),
                plugin("water", NDWI, Map.of()),
                plugin("pixel", PROFILE, Map.of("x", 2, "y", 1)),
                plugin("collect", JOIN, Map.of())
        ), List.of(
                base.edges().getFirst(),
                new PipelineEdge("toVegetation", prepared, new PortReference("vegetation", "raster")),
                new PipelineEdge("toWater", prepared, new PortReference("water", "raster")),
                new PipelineEdge("toPixel", prepared, new PortReference("pixel", "raster")),
                joinEdge("vegetation", "ndvi"),
                joinEdge("water", "ndwi"),
                joinEdge("pixel", "profile")
        ), base.inputs(), List.of(new PipelineResult("analysis", RESULT_BUNDLE, new PortReference("collect", "bundle"))));
    }

    private static PipelineEdge joinEdge(String stage, String input) {
        return new PipelineEdge(input, new PortReference(stage, "result"), new PortReference("collect", input));
    }
}
