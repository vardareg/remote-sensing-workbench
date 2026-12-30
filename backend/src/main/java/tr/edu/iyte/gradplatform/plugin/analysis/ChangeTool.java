package tr.edu.iyte.gradplatform.plugin.analysis;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

@Component
public final class ChangeTool implements AnalysisTool {
    public static final String ID = "index-change";
    static final String PRECISION = "joint-difference-v1";
    private static final PluginDescriptor DESCRIPTOR = new PluginDescriptor(
            new PluginId(ID), new PluginVersion("1.0.0"), "Index change",
            "Compare the same index on two dates. NBR uses before minus after. Other indices use after minus before.",
            PluginCategory.ANALYSIS_TOOL, List.of(
                    new PortDefinition("before", PortDirection.INPUT, DataType.DERIVED_RASTER, true),
                    new PortDefinition("after", PortDirection.INPUT, DataType.DERIVED_RASTER, true),
                    new PortDefinition("difference", PortDirection.OUTPUT, DataType.DERIVED_RASTER, true)),
            Set.of(), new ParameterSchema(Map.of()));

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    public static AcquisitionPair dates(ProductMetadata before, ProductMetadata after, String operation) {
        return new AcquisitionPair(AcquisitionPair.date(before), AcquisitionPair.date(after),
                before.productId(), after.productId(), "difference", IndexChange.valueOf(operation).order());
    }

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        var access = context.artifacts();
        var left = access.inputRasterMetadata("before");
        var right = access.inputRasterMetadata("after");
        var pair = AcquisitionPair.from(access.provenance());
        if (pair == null || !pair.as("before").equals(left.dates()) || !pair.as("after").equals(right.dates())
                || left.srid() == 4326 || left.noData() == null || left.noData() != IndexChange.NO_DATA
                || !right.equals(new RasterMetadata(left.width(), left.height(), left.bandNames(), left.noData(),
                    left.srid(), left.west(), left.south(), left.east(), left.north(), right.dates()))) {
            throw new IllegalArgumentException("Expected the same index and grid in chronological order.");
        }
        var change = IndexChange.valueOf(left.bandNames().getFirst());
        if (!pair.matches(change.band)) throw new IllegalArgumentException("Unexpected subtraction order.");
        var grid = new RasterMetadata(left.width(), left.height(), List.of(change.band), IndexChange.NO_DATA,
                left.srid(), left.west(), left.south(), left.east(), left.north(), pair);
        var facts = new HashMap<>(pair.facts());
        inputs.get("before").metadata().forEach((key, value) -> {
            if (key.startsWith("area.") || key.equals("coverageRows") || key.equals("polygon") || key.equals("origin")) facts.put(key, value);
        });
        inputs.forEach((port, ref) -> facts.put(port + "Artifact", ref.artifactId().value().toString()));
        facts.put("precision", PRECISION);
        facts.put("operation", change.band);
        facts.put("sampleType", "float64");
        facts.put("bandCount", "1");
        try (var before = access.openInput("before"); var after = access.openInput("after")) {
            WindowTiff.checkHeader(before, left);
            WindowTiff.checkHeader(after, right);
            return Map.of("difference", access.publish("difference", "image/tiff", facts, grid, output -> {
                output.write(WindowTiff.header(grid));
                var a = WindowTiff.row(left);
                var b = WindowTiff.row(right);
                var row = WindowTiff.row(grid);
                long count = 0;
                for (int y = 0; y < grid.height(); y++) {
                    WindowTiff.read(before, a);
                    WindowTiff.read(after, b);
                    row.clear();
                    for (int x = 0; x < grid.width(); x++) {
                        double difference = change.difference(a.getDouble(), b.getDouble());
                        if (difference != IndexChange.NO_DATA) count++;
                        row.putDouble(difference);
                    }
                    output.write(row.array());
                }
                facts.put("jointValid", Long.toString(count));
            }));
        }
    }
}
