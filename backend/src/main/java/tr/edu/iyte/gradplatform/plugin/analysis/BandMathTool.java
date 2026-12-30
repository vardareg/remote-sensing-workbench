package tr.edu.iyte.gradplatform.plugin.analysis;

import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.imageio.IIOImage;
import javax.imageio.plugins.tiff.BaselineTIFFTagSet;
import javax.imageio.plugins.tiff.GeoTIFFTagSet;
import javax.imageio.plugins.tiff.TIFFDirectory;
import javax.imageio.plugins.tiff.TIFFField;
import javax.imageio.plugins.tiff.TIFFTag;
import javax.imageio.plugins.tiff.TIFFTagSet;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.artifact.SatelliteBands;
import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.GeoTiffIO;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static javax.imageio.plugins.tiff.GeoTIFFTagSet.*;

@Component
public final class BandMathTool implements AnalysisTool, InputPreflight {
    private enum Operation {
        NDVI("NIR", "red", "Vegetation"),
        NDWI("green", "NIR", "Surface water"),
        NDMI("NIR", "SWIR1", "Vegetation moisture"),
        NBR("NIR", "SWIR2", "Burn ratio");

        final String first;
        final String second;
        final String label;

        Operation(String first, String second, String label) {
            this.label = name() + " · " + label;
            this.first = first;
            this.second = second;
        }

        String firstBand(RasterMetadata grid) {
            return firstBand(grid.srid() != 4326 && grid.metres() == 20);
        }

        String firstBand(boolean narrow) {
            return narrow && (this == NDMI || this == NBR) ? "NIR8A" : first;
        }
    }

    static final String INTERPOLATED_RATIO = "aligned-ratio-v1";
    static final String EXACT_RATIO = "calibrated-ratio-v1";
    private static final int NO_DATA = -9999;
    private static final PluginDescriptor DESCRIPTOR = new PluginDescriptor(
            new PluginId("band-math"), new PluginVersion("1.0.0"), "Band math",
            "Calculate NDVI, open-water NDWI, NDMI or NBR from named bands of a prepared raster.",
            PluginCategory.ANALYSIS_TOOL, List.of(
                    new PortDefinition("raster", PortDirection.INPUT, DataType.PREPARED_RASTER, true),
                    new PortDefinition("result", PortDirection.OUTPUT, DataType.DERIVED_RASTER, true)),
            Set.of(), new ParameterSchema(Map.of("operation", new ParameterDefinition(
                    ParameterType.STRING, true, null, Set.of("NDVI", "NDWI", "NDMI", "NBR"), null, null))),
            java.util.Arrays.stream(Operation.values()).map(op -> new OperationDefinition(op.name(),
                    op.label,
                    Map.of("operation", op.name()), true, List.of(op.first, op.second),
                    "raster", "result", "INDEX")).toList());

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Map<String, String> preflight(List<DataReference> sources, Map<String, Object> parameters) {
        var op = Operation.valueOf((String) parameters.get("operation"));
        for (var source : sources) {
            if (source.origin() != DataType.UPLOADED_PRODUCT || source.type() == DataType.UPLOADED_PRODUCT) continue;
            var bands = SatelliteBands.required(source.metadata());
            var required = List.of(op.firstBand(bands.contains("NIR8A")), op.second);
            if (!bands.containsAll(required)) {
                throw new IllegalArgumentException(op + " requires prepared bands " + String.join(", ", required) + ".");
            }
        }
        return Map.of();
    }

    @Override
    public Map<String, String> preflight(List<DataReference> sources, Map<String, Object> parameters,
                                         Set<String> requiredBands, Set<DataType> consumerOutputs) {
        var facts = preflight(sources, parameters);
        // Existing revisions must retain their original samples and precision on replay.
        return consumerOutputs.contains(DataType.THRESHOLD_REPORT) ? Map.of("precision", EXACT_RATIO) : facts;
    }

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        var operation = Operation.valueOf((String) settings.get("operation"));
        var artifacts = context.artifacts();
        var grid = artifacts.inputRasterMetadata("raster");
        int first = band(grid, operation.firstBand(grid));
        int second = band(grid, operation.second);

        var facts = artifacts.provenance();
        boolean calibrated = facts.containsKey("timeRole") || EXACT_RATIO.equals(facts.get("precision"));
        boolean upgraded = CalculationPolicy.SATELLITE_FLOAT64.name().equals(facts.get(CalculationPolicy.KEY));
        if (calibrated || upgraded || WindowTiff.large(grid)
                || grid.srid() != 4326 && (grid.metres() != 10 || grid.bandNames().contains("green"))) {
            return Map.of("result", nativeIndex(artifacts, grid, first, second, operation.name(),
                    calibrated || upgraded ? inputs.get("raster").metadata() : Map.of()));
        }
        IIOImage result;
        try (var input = artifacts.openInput("raster")) {
            result = calculate(GeoTiffIO.read(input), grid, first, second, operation.name());
        }
        var raster = new RasterMetadata(grid.width(), grid.height(), List.of(operation.name()), (double) NO_DATA,
                grid.srid(), grid.west(), grid.south(), grid.east(), grid.north());
        var metadata = Map.of("operation", operation.name(), "sampleType", "float32", "bandCount", "1",
                "crs", "EPSG:" + grid.srid(), "width", Integer.toString(grid.width()),
                "height", Integer.toString(grid.height()));
        var output = artifacts.publish("result", "image/tiff", metadata, raster,
                stream -> GeoTiffIO.write(result, stream));
        return Map.of("result", output);
    }

    private static DataReference nativeIndex(ArtifactAccess access, RasterMetadata grid, int first, int second,
                                             String operation, Map<String, String> source) throws IOException {
        // With a common integer divisor the smallest nonzero denominator is one quantification unit.
        // Keep double precision and a sentinel outside the range of any valid integer DN/offset ratio.
        var dates = AcquisitionPair.from(access.provenance());
        var result = new RasterMetadata(grid.width(), grid.height(), List.of(operation), -1e10,
                grid.srid(), grid.west(), grid.south(), grid.east(), grid.north(), dates);
        var metadata = new HashMap<>(Map.of("operation", operation, "sampleType", "float64", "bandCount", "1",
                "crs", "EPSG:" + grid.srid(), "width", Integer.toString(grid.width()),
                "height", Integer.toString(grid.height())));
        // Some historical preparations predate calibration provenance. Upgrading storage alone
        // does not establish a calibrated ratio or make those layers eligible for area reports.
        int divisor = divisor(source);
        if (dates != null) metadata.putAll(dates.facts());
        if (divisor > 0 || dates != null) {
            metadata.put("precision", divisor == 0 ? INTERPOLATED_RATIO : EXACT_RATIO);
            source.forEach((key, value) -> {
                if (key.startsWith("area.") || key.equals("coverageRows") || key.equals("polygon") || key.equals("origin")) metadata.put(key, value);
            });
        }
        try (var input = access.openInput("raster")) {
            WindowTiff.checkHeader(input, grid);
            return access.publish("result", "image/tiff", metadata, result, output -> {
                output.write(WindowTiff.header(result));
                var row = WindowTiff.row(grid);
                var target = WindowTiff.row(result);
                int stride = WindowTiff.pixelBytes(grid);
                for (int y = 0; y < grid.height(); y++) {
                    WindowTiff.read(input, row);
                    target.clear();
                    for (int x = 0; x < grid.width(); x++) {
                        double a = row.getDouble(x * stride + first * Double.BYTES);
                        double b = row.getDouble(x * stride + second * Double.BYTES);
                        boolean invalid = a == grid.noData() || b == grid.noData() || a + b == 0
                                || !Double.isFinite(a) || !Double.isFinite(b);
                        double value = invalid ? result.noData() : ratio(a, b, divisor);
                        target.putDouble(Double.isFinite(value) ? value : result.noData());
                    }
                    output.write(target.array());
                }
            });
        }
    }

    static int divisor(Map<String, String> facts) {
        try {
            return Math.max(0, Integer.parseInt(facts.getOrDefault("reflectanceDivisor", "0")));
        } catch (NumberFormatException unknown) {
            return 0;
        }
    }

    static double ratio(double a, double b, int divisor) {
        if (divisor == 0) return (a - b) / (a + b);
        // The two prepared samples are integer multiples of the same verified calibration unit.
        // Recover their numerators (well below 2^53). Round only once when storing the ratio.
        double left = Math.rint(a * divisor);
        double right = Math.rint(b * divisor);
        return (left - right) / (left + right);
    }

    public static Map<String, String> unavailableOperations(RasterMetadata grid) {
        var reasons = new java.util.LinkedHashMap<String, String>();
        for (var operation : Operation.values()) {
            try {
                band(grid, operation.firstBand(grid));
                band(grid, operation.second);
            } catch (IllegalArgumentException invalid) {
                reasons.put(operation.name(), invalid.getMessage());
            }
        }
        return Map.copyOf(reasons);
    }

    private static int band(RasterMetadata grid, String name) {
        int index = -1;
        for (int i = 0; i < grid.bandNames().size(); i++) {
            if (name.equalsIgnoreCase(grid.bandNames().get(i))) {
                if (index >= 0) {
                    throw new IllegalArgumentException("Ambiguous band: " + name);
                }
                index = i;
            }
        }
        if (index < 0) {
            throw new IllegalArgumentException("Missing band: " + name);
        }
        return index;
    }

    private static IIOImage calculate(IIOImage image, RasterMetadata grid, int first, int second, String operation)
            throws IOException {
        var samples = image.getRenderedImage().getData();
        if (samples.getWidth() != grid.width() || samples.getHeight() != grid.height()
                || samples.getNumBands() != grid.bandNames().size()) {
            throw new IOException("Prepared raster disagrees with catalogue");
        }
        var model = new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_GRAY),
                false, false, Transparency.OPAQUE, DataBuffer.TYPE_FLOAT);
        var result = model.createCompatibleWritableRaster(grid.width(), grid.height());
        for (int y = 0; y < grid.height(); y++) {
            for (int x = 0; x < grid.width(); x++) {
                double a = samples.getSampleDouble(x, y, first);
                double b = samples.getSampleDouble(x, y, second);
                boolean invalid = !Double.isFinite(a) || !Double.isFinite(b) || a + b == 0
                        || (grid.noData() != null && (a == grid.noData() || b == grid.noData()));
                float value = invalid ? NO_DATA : (float) ((a - b) / (a + b));
                result.setSample(x, y, 0, Float.isFinite(value) ? value : NO_DATA);
            }
        }
        var tags = outputTags(TIFFDirectory.createFromMetadata(image.getMetadata()), operation);
        return new IIOImage(new BufferedImage(model, result, false, null), null, tags.getAsMetadata());
    }

    private static TIFFDirectory outputTags(TIFFDirectory source, String operation) {
        // Retain the grid, but never copy multiband layout or source band descriptions.
        var tags = new TIFFDirectory(new TIFFTagSet[]{
                BaselineTIFFTagSet.getInstance(), GeoTIFFTagSet.getInstance()}, null);
        for (int id : List.of(TAG_MODEL_PIXEL_SCALE, TAG_MODEL_TIE_POINT, TAG_GEO_KEY_DIRECTORY,
                TAG_GEO_DOUBLE_PARAMS, TAG_GEO_ASCII_PARAMS)) {
            if (source.containsTIFFField(id)) {
                tags.addTIFFField(source.getTIFFField(id));
            }
        }
        tags.addTIFFField(ascii("GDAL_METADATA", 42112,
                "<GDALMetadata><Item name=\"DESCRIPTION\" sample=\"0\" role=\"description\">"
                        + operation + "</Item></GDALMetadata>"));
        tags.addTIFFField(ascii("GDAL_NODATA", 42113, Integer.toString(NO_DATA)));
        return tags;
    }

    private static TIFFField ascii(String name, int id, String value) {
        var tag = new TIFFTag(name, id, 1 << TIFFTag.TIFF_ASCII);
        return new TIFFField(tag, TIFFTag.TIFF_ASCII, 1, new String[]{value});
    }
}
