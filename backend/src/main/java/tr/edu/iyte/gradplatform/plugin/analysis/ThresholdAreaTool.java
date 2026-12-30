package tr.edu.iyte.gradplatform.plugin.analysis;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ProductRegion;
import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;

@Component
public final class ThresholdAreaTool implements AnalysisTool, InputPreflight {
    private static final PluginDescriptor DESCRIPTOR = new PluginDescriptor(
            new PluginId("threshold-area"), new PluginVersion("1.0.0"), "Threshold area",
            "Estimate hectares and the share of valid cells strictly above a threshold on one native index.",
            PluginCategory.ANALYSIS_TOOL, List.of(
                    new PortDefinition("index", PortDirection.INPUT, DataType.DERIVED_RASTER, true),
                    new PortDefinition("report", PortDirection.OUTPUT, DataType.THRESHOLD_REPORT, true)),
            Set.of(), new ParameterSchema(Map.of("threshold", new ParameterDefinition(
                    ParameterType.NUMBER, true, null, Set.of(), null, null))),
            List.of(new OperationDefinition("area", "Threshold area", Map.of(), true,
                    List.of(), "index", "report", "REPORT")));

    private final JsonMapper json;

    public ThresholdAreaTool(JsonMapper json) {
        this.json = json;
    }

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Map<String, String> preflight(List<DataReference> sources, Map<String, Object> parameters) {
        if (sources.size() == 2 && sources.stream().allMatch(s -> s.type() == DataType.UPLOADED_PRODUCT)) {
            return Map.of("comparison", "GT", "schemaVersion", "1");
        }
        if (sources.size() != 1 || sources.getFirst().origin() != DataType.UPLOADED_PRODUCT) {
            throw new IllegalArgumentException("Choose an index on a native metric grid. Degrees cannot measure hectares.");
        }
        var source = sources.getFirst();
        if (source.type() != DataType.UPLOADED_PRODUCT) {
            var facts = source.metadata();
            selection(facts);
            if (source.type() == DataType.PREPARED_RASTER && BandMathTool.divisor(facts) == 0
                    || source.type() == DataType.SOURCE_RASTER && "masked-bilinear-nearest-v1".equals(facts.get("alignment"))) {
                throw new IllegalArgumentException("A directly bound raster needs a positive calibration divisor. "
                        + "Rebuild the index from its dated products or use their calibrated index.");
            }
            if (source.type() == DataType.DERIVED_RASTER && !isIndex(source)) {
                throw new IllegalArgumentException("Rebuild the index with its original area and calibration.");
            }
        }
        return Map.of("comparison", "GT", "schemaVersion", "1");
    }

    private static ProductRegion selection(Map<String, String> facts) {
        try {
            var area = new ProductRegion(Integer.parseInt(facts.get("area.epsg")), Integer.parseInt(facts.get("area.west")),
                    Integer.parseInt(facts.get("area.south")), Integer.parseInt(facts.get("area.east")),
                    Integer.parseInt(facts.get("area.north")), Boolean.parseBoolean(facts.get("area.fullScene")),
                    facts.get("polygon"));
            if (area.west() >= area.east() || area.south() >= area.north() || area.epsg() == 4326
                    || facts.containsKey("nativeSrid") && Integer.parseInt(facts.get("nativeSrid")) != area.epsg()) {
                throw new IllegalArgumentException("The original area does not match the native grid.");
            }
            return area;
        } catch (NumberFormatException missing) {
            throw new IllegalArgumentException("Rebuild the index with the complete original area.", missing);
        }
    }

    private static boolean isIndex(DataReference source) {
        if (ChangeTool.PRECISION.equals(source.metadata().get("precision"))) {
            var pair = AcquisitionPair.from(source.metadata());
            return pair != null && pair.matches(source.metadata().get("operation"));
        }
        return Set.of(BandMathTool.EXACT_RATIO, BandMathTool.INTERPOLATED_RATIO)
                .contains(source.metadata().getOrDefault("precision", ""))
                && "float64".equals(source.metadata().get("sampleType"))
                && Set.of("NDVI", "NDWI", "NDMI", "NBR").contains(source.metadata().getOrDefault("operation", ""));
    }

    private record Report(int schemaVersion, UUID jobId, UUID sourceArtifactId, String index,
                          String comparison, double threshold, ProductRegion selection, RasterMetadata grid,
                          int cellAreaM2, ThresholdArea area, String undefinedReason) {}

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        var job = context.requireJobId();
        var source = inputs.get("index");
        var facts = source.metadata();
        var access = context.artifacts();
        var grid = access.inputRasterMetadata("index");
        var index = facts.get("operation");
        var selection = selection(facts);
        if (!isIndex(source) || !grid.bandNames().equals(List.of(index)) || grid.srid() == 4326
                || grid.srid() != selection.epsg()) {
            throw new IllegalArgumentException("Expected a calibrated native index with matching selection and grid.");
        }
        double threshold = (double) settings.get("threshold");
        ThresholdArea area;
        try (var input = access.openInput("index")) {
            area = ThresholdArea.scan(input, grid, selection.polygon(), facts.get("coverageRows"), threshold);
        }
        var id = source.artifactId().value();
        var report = new Report(1, job, id, index, "GT", threshold, selection, grid,
                grid.metres() * grid.metres(), area, area.validCells() == 0 ? "NO_VALID_CELLS" : null);
        var payload = json.writeValueAsBytes(report);
        return Map.of("report", access.publish("report", "application/json",
                Map.of("schemaVersion", "1", "sourceArtifactId", id.toString(), "jobId", job.toString()),
                output -> output.write(payload)));
    }
}
