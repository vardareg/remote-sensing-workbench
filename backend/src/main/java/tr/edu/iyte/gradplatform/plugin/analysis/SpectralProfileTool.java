package tr.edu.iyte.gradplatform.plugin.analysis;

import java.awt.Rectangle;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.imageio.plugins.tiff.TIFFDirectory;
import javax.imageio.plugins.tiff.GeoTIFFTagSet;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.RasterCoordinates;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.GeoTiffIO;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

@Component
public final class SpectralProfileTool implements AnalysisTool {
    private static final PluginDescriptor DESCRIPTOR = new PluginDescriptor(
            new PluginId("spectral-profile"), new PluginVersion("1.0.0"), "Spectral profile",
            "Sample all prepared bands at a WGS 84 longitude and latitude.",
            PluginCategory.ANALYSIS_TOOL, List.of(
                    new PortDefinition("raster", PortDirection.INPUT, DataType.PREPARED_RASTER, true),
                    new PortDefinition("result", PortDirection.OUTPUT, DataType.SPECTRAL_PROFILE, true)),
            Set.of(), new ParameterSchema(Map.of(
                    "longitude", new ParameterDefinition(ParameterType.NUMBER, true, null, Set.of(), -180.0, 180.0),
                    "latitude", new ParameterDefinition(ParameterType.NUMBER, true, null, Set.of(), -90.0, 90.0))));

    private final JsonMapper json;

    private final RasterCoordinates coordinates;

    public SpectralProfileTool(JsonMapper json, RasterCoordinates coordinates) {
        this.coordinates = coordinates;
        this.json = json;
    }

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        var coordinate = new Coordinate((double) settings.get("longitude"), (double) settings.get("latitude"));
        var artifacts = context.artifacts();
        var grid = artifacts.inputRasterMetadata("raster");
        Pixel pixel;
        var bands = new ArrayList<Band>();
        try (var input = artifacts.openInput("raster")) {
            var point = coordinates.project(grid, coordinate.longitude(), coordinate.latitude());
            if (WindowTiff.large(grid)) {
                WindowTiff.checkHeader(input, grid);
                pixel = Coordinate.locate(point, grid, grid.metres(), grid.metres());
                var line = WindowTiff.row(grid);
                input.skipNBytes((long) pixel.row() * line.capacity());
                WindowTiff.read(input, line);
                for (int i = 0; i < grid.bandNames().size(); i++) {
                    double v = WindowTiff.sample(line, grid, pixel.column(), i);
                    bands.add(new Band(grid.bandNames().get(i), !Double.isFinite(v) || v == grid.noData() ? null : v));
                }
            } else {
                var tiff = GeoTiffIO.read(input);
                var tags = TIFFDirectory.createFromMetadata(tiff.getMetadata());
                var scale = tags.getTIFFField(GeoTIFFTagSet.TAG_MODEL_PIXEL_SCALE);
                if (scale == null || scale.getCount() < 2) {
                    throw new IOException("Missing prepared raster pixel scale");
                }
                pixel = Coordinate.locate(point, grid, scale.getAsDouble(0), scale.getAsDouble(1));
                var image = tiff.getRenderedImage();
                if (image.getWidth() != grid.width() || image.getHeight() != grid.height()
                        || image.getSampleModel().getNumBands() != grid.bandNames().size()) {
                    throw new IOException("Prepared raster disagrees with catalogue");
                }
                var samples = image.getData(new Rectangle(pixel.column(), pixel.row(), 1, 1));
                for (int i = 0; i < grid.bandNames().size(); i++) {
                    double value = samples.getSampleDouble(pixel.column(), pixel.row(), i);
                    boolean missing = !Double.isFinite(value) || (grid.noData() != null && value == grid.noData());
                    bands.add(new Band(grid.bandNames().get(i), missing ? null : value));
                }
            }
        }
        var id = inputs.get("raster").artifactId().value();
        var payload = json.writeValueAsBytes(new Profile(id, coordinate, pixel, bands));
        var result = artifacts.publish("result", "application/json", Map.of("preparedRasterId", id.toString()),
                output -> output.write(payload));
        return Map.of("result", result);
    }

    private record Profile(UUID preparedRasterId, Coordinate coordinate, Pixel pixel, List<Band> bands) {}
    private record Band(String name, Double value) {}
    private record Pixel(int column, int row) {}

    private record Coordinate(double longitude, double latitude) {
        static Pixel locate(RasterCoordinates.Point point, RasterMetadata grid, double scaleX, double scaleY) throws IOException {
            if (!Double.isFinite(scaleX) || !Double.isFinite(scaleY) || scaleX <= 0 || scaleY <= 0) {
                throw new IOException("Invalid prepared raster pixel scale");
            }
            return new Pixel(index(point.x(), grid.west(), scaleX, grid.width()),
                    index(point.y(), grid.north(), -scaleY, grid.height()));
        }

        // A catalogue extent may already be rounded. Use the original step for every grid line.
        private static int index(double value, double start, double step, int count) {
            var cell = BigDecimal.valueOf(value).subtract(BigDecimal.valueOf(start))
                    .divide(BigDecimal.valueOf(step), 0, RoundingMode.FLOOR);
            if (cell.signum() < 0 || cell.compareTo(BigDecimal.valueOf(count)) >= 0) {
                throw new IllegalArgumentException("Coordinate outside prepared raster");
            }
            return cell.intValueExact();
        }
    }
}
