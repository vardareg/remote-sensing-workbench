package tr.edu.iyte.gradplatform.artifact;

import java.awt.image.Raster;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import javax.imageio.plugins.tiff.GeoTIFFTagSet;
import javax.imageio.plugins.tiff.TIFFDirectory;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.GeoTiffIO;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

@Service
public class RasterValueService {
    private final ArtifactService artifacts;
    private final RasterCoordinates coordinates;
    private record Key(ArtifactId id, int band, int methodVersion) {}
    private final LinkedHashMap<Key, Statistics> cache = new LinkedHashMap<>(128, .75f, true);

    public RasterValueService(ArtifactService artifacts, RasterCoordinates coordinates) {
        this.coordinates = coordinates;
        this.artifacts = artifacts;
    }

    public static final int MAX_GRID_CELLS = 262_144;

    public record Pixel(String band, int column, int row, Double value) {}
    public record Statistics(String band, long valid, long missing, Double min, Double mean, Double max,
                             List<Long> histogram) {}
    public record GridValues(String band, int width, int height, int srid, double west, double east,
                             double south, double north, Double[] values) {}

    public record GridResponse(GridValues body, String digest) {}

    public static class GridTooLargeException extends RuntimeException {
        public GridTooLargeException(long cells) {
            super("Raster grid exceeds " + MAX_GRID_CELLS + " cells (" + cells + ")");
        }
    }

    private RasterMetadata singleBandMetadata(ArtifactId id) throws ArtifactAccessException {
        var raster = artifacts.rasterMetadataOnly(id, DataType.DERIVED_RASTER);
        if (raster.bandNames().size() != 1) {
            throw new ArtifactAccessException(ArtifactAccessException.Reason.TYPE_MISMATCH);
        }
        return raster;
    }

    private record Layer(Raster samples, TIFFDirectory tags, RasterMetadata raster, String digest) {}

    private Layer openSingleBand(ArtifactId id) throws IOException {
        singleBandMetadata(id);
        try (var opened = artifacts.openRaster(id, DataType.DERIVED_RASTER)) {
            var image = GeoTiffIO.read(opened.stream());
            var pixels = image.getRenderedImage();
            var grid = opened.raster();
            if (pixels.getWidth() != grid.width() || pixels.getHeight() != grid.height()
                    || pixels.getSampleModel().getNumBands() != 1) {
                throw new ArtifactAccessException(ArtifactAccessException.Reason.CONFLICTING_REFERENCE);
            }
            return new Layer(pixels.getData(), TIFFDirectory.createFromMetadata(image.getMetadata()),
                    grid, opened.reference().digest());
        }
    }

    public RasterCoordinates.Location location(ArtifactId id, int column, int row) throws IOException {
        var raster = artifacts.rasterMetadataOnly(id, DataType.PREPARED_RASTER);
        return coordinates.centre(raster, column, row);
    }

    public Pixel pixel(ArtifactId id, double longitude, double latitude) throws IOException {
        if (!Double.isFinite(longitude) || !Double.isFinite(latitude)) {
            throw new IllegalArgumentException("Invalid raster coordinate");
        }
        var grid = singleBandMetadata(id);
        if (WindowTiff.large(grid)) {
            var point = coordinates.project(grid, longitude, latitude);
            int x = index(point.x(), grid.west(), grid.metres(), grid.width());
            int y = index(-point.y(), -grid.north(), grid.metres(), grid.height());
            var sample = valuesWithDigest(id, new RasterWindow(x, y, 1, 1)).body();
            return new Pixel(sample.band(), x, y, sample.values()[0]);
        }
        var layer = openSingleBand(id);
        var scale = layer.tags().getTIFFField(GeoTIFFTagSet.TAG_MODEL_PIXEL_SCALE);
        if (scale == null || scale.getCount() < 2) throw new IOException("Missing pixel scale");
        var point = coordinates.project(grid, longitude, latitude);
        int x = index(point.x(), grid.west(), scale.getAsDouble(0), grid.width());
        int y = index(-point.y(), -grid.north(), scale.getAsDouble(1), grid.height());
        double value = layer.samples().getSampleDouble(x, y, 0);
        return new Pixel(grid.bandNames().getFirst(), x, y, RasterPreview.valid(value, grid.noData()) ? value : null);
    }

    private static int index(double point, double start, double step, int size) throws IOException {
        if (!Double.isFinite(step) || step <= 0) throw new IOException("Invalid pixel scale");
        var cell = BigDecimal.valueOf(point).subtract(BigDecimal.valueOf(start))
                .divide(BigDecimal.valueOf(step), 0, RoundingMode.FLOOR);
        if (cell.signum() < 0 || cell.compareTo(BigDecimal.valueOf(size)) >= 0) throw new IllegalArgumentException();
        return cell.intValueExact();
    }

    public Statistics statistics(ArtifactId id) throws IOException {
        var grid = singleBandMetadata(id);
        var key = new Key(id, 0, 1);
        Statistics hit;
        synchronized (cache) {
            hit = cache.get(key);
        }
        if (hit != null) {
            artifacts.resolve(id, DataType.DERIVED_RASTER);
            return hit;
        }
        var result = WindowTiff.large(grid) ? summarizeNative(id, grid)
                : summarize(openSingleBand(id).samples(), grid.bandNames().getFirst(), grid.noData());
        synchronized (cache) {
            cache.put(key, result);
            if (cache.size() > 128) cache.pollFirstEntry();
        }
        return result;
    }

    private Statistics summarizeNative(ArtifactId id, RasterMetadata grid) throws IOException {
        // Two passes on the same size- and digest-checked descriptor. Never reopen by path.
        try (var channel = artifacts.verifiedChannel(id, DataType.DERIVED_RASTER)) {
            var input = java.nio.channels.Channels.newInputStream(channel);
            WindowTiff.checkHeader(input, grid);
            long start = channel.position();
            long total = (long) grid.width() * grid.height();
            var band = grid.bandNames().getFirst();
            var line = WindowTiff.row(grid);
            var stats = new java.util.DoubleSummaryStatistics();
            for (int y = 0; y < grid.height(); y++) {
                WindowTiff.read(input, line);
                while (line.hasRemaining()) {
                    double value = line.getDouble();
                    if (RasterPreview.valid(value, grid.noData())) stats.accept(value);
                }
            }
            if (stats.getCount() == 0) return new Statistics(band, 0, total, null, null, null, List.of());
            long[] bins = new long[stats.getMin() == stats.getMax() ? 1 : 16];
            channel.position(start);
            for (int y = 0; y < grid.height(); y++) {
                WindowTiff.read(input, line);
                while (line.hasRemaining()) {
                    double value = line.getDouble();
                    if (!RasterPreview.valid(value, grid.noData())) continue;
                    int bin = (int) (RasterPreview.fraction(value, stats.getMin(), stats.getMax()) * bins.length);
                    bins[Math.min(bin, bins.length - 1)]++;
                }
            }
            return new Statistics(band, stats.getCount(), total - stats.getCount(), stats.getMin(),
                    stats.getAverage(), stats.getMax(), Arrays.stream(bins).boxed().toList());
        }
    }

    public GridValues values(ArtifactId id) throws IOException {
        return valuesWithDigest(id).body();
    }

    public GridResponse valuesWithDigest(ArtifactId id) throws IOException {
        return valuesWithDigest(id, null);
    }

    public GridResponse valuesWithDigest(ArtifactId id, RasterWindow window) throws IOException {
        var grid = singleBandMetadata(id);
        if (window != null) {
            window.validate(grid);
            try (var opened = artifacts.openRaster(id, DataType.DERIVED_RASTER)) {
                var samples = window.read(opened.stream(), grid)[0];
                var values = new Double[samples.length];
                for (int i = 0; i < values.length; i++) {
                    if (RasterPreview.valid(samples[i], grid.noData())) values[i] = samples[i];
                }
                double west = grid.west() + window.column() * grid.metres();
                double north = grid.north() - window.row() * grid.metres();
                return new GridResponse(new GridValues(grid.bandNames().getFirst(), window.columns(), window.rows(),
                        grid.srid(), west, west + window.width() * grid.metres(), north - window.height() * grid.metres(), north, values),
                        opened.reference().digest());
            }
        }
        long total = (long) grid.width() * grid.height();
        if (total > MAX_GRID_CELLS) throw new GridTooLargeException(total);
        var layer = openSingleBand(id);
        return new GridResponse(extractValues(layer.samples(), layer.raster()), layer.digest());
    }

    static GridValues extractValues(Raster samples, RasterMetadata grid) {
        int width = samples.getWidth();
        int height = samples.getHeight();
        var data = new Double[Math.multiplyExact(width, height)];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double v = samples.getSampleDouble(x, y, 0);
                data[y * width + x] = RasterPreview.valid(v, grid.noData()) ? v : null;
            }
        }
        return new GridValues(grid.bandNames().getFirst(), width, height, grid.srid(),
                grid.west(), grid.east(), grid.south(), grid.north(), data);
    }

    static Statistics summarize(Raster samples, String band, Double noData) {
        long count = 0;
        long total = (long) samples.getWidth() * samples.getHeight();
        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY, mean = 0;
        for (int y = 0; y < samples.getHeight(); y++) {
            for (int x = 0; x < samples.getWidth(); x++) {
                double v = samples.getSampleDouble(x, y, 0);
                if (!RasterPreview.valid(v, noData)) continue;
                count++;
                min = Math.min(v, min);
                max = Math.max(v, max);
                double delta = v - mean;
                mean = Double.isFinite(delta) ? mean + delta / count : mean - mean / count + v / count;
            }
        }
        if (count == 0) return new Statistics(band, 0, total, null, null, null, List.of());
        long[] bins = new long[min == max ? 1 : 16];
        for (int y = 0; y < samples.getHeight(); y++) {
            for (int x = 0; x < samples.getWidth(); x++) {
                double v = samples.getSampleDouble(x, y, 0);
                if (RasterPreview.valid(v, noData)) {
                    int bin = (int) (RasterPreview.fraction(v, min, max) * bins.length);
                    bins[Math.min(bin, bins.length - 1)]++;
                }
            }
        }
        return new Statistics(band, count, total - count, min, mean, max, Arrays.stream(bins).boxed().toList());
    }
}
