package tr.edu.iyte.gradplatform.analysis;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;
import tr.edu.iyte.gradplatform.workflow.*;

@Component
record SatellitePreflight(SatelliteWindows windows, ArtifactService artifacts) implements GraphPreflight {
    @Override
    public Map<String, Map<String, String>> resolve(WorkflowTopology graph, Map<String, DataReference> inputs,
                                                     Function<String, Set<String>> downstreamBands) {
        return ChangeBindings.resolve(graph, inputs, windows, downstreamBands);
    }

    @Override
    public Map<String, String> previousSampleTypes(WorkflowTopology graph, Map<String, DataReference> inputs,
                                                  Function<String, Map<String, String>> facts) {
        if (inputs.values().stream().noneMatch(ref -> ref.origin() == DataType.UPLOADED_PRODUCT)) return Map.of();
        var candidates = graph.stages().stream().filter(stage ->
                stage.reference() instanceof StageReference.Plugin ref && ref.id().value().equals("band-math")
                        && "NDVI".equals(stage.parameters().get("operation"))
                        && facts.apply(stage.id()).isEmpty()).toList();
        if (candidates.isEmpty()) return Map.of(); // Dated and threshold indices already use calibrated arithmetic.

        var external = new HashMap<PortReference, DataReference>();
        graph.inputs().forEach(input -> external.put(input.target(), inputs.get(input.name())));
        var affected = new HashMap<String, String>();
        for (var index : candidates) {
            var raster = new PortReference(index.id(), "raster");
            var preparation = graph.producer(raster);
            var source = preparation == null ? raster : new PortReference(preparation.id(), "sourceRaster");
            var reader = graph.producer(source);
            // Use the snapped preflight window, not the rectangle dimensions or the order of stages.
            var previous = reader == null ? externalType(external.get(source)) : readerType(facts.apply(reader.id()));
            if (previous != null) affected.put(index.id(), previous);
        }
        return affected;
    }

    private static String readerType(Map<String, String> facts) {
        if (!"10 m".equals(facts.get("resolution"))) return null;
        boolean large = WindowTiff.large(Integer.parseInt(facts.get("width")), Integer.parseInt(facts.get("height")));
        return large || SatelliteBands.required(facts).contains("green") ? "float64" : "float32";
    }

    private String externalType(DataReference source) {
        if (source == null || source.origin() != DataType.UPLOADED_PRODUCT) return null;
        try {
            var grid = artifacts.rasterMetadataOnly(source.artifactId(), source.type());
            if (grid.srid() == 4326 || grid.metres() != 10) return null;
            return WindowTiff.large(grid) || grid.bandNames().contains("green") || grid.bandNames().contains("B03")
                    ? "float64" : "float32";
        } catch (ArtifactAccessException missing) {
            throw new IllegalArgumentException("The original raster grid is unavailable.", missing);
        }
    }
}
