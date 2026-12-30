package tr.edu.iyte.gradplatform.artifact;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

/** A categorical layer over an immutable native raster. Count the whole grid once.
 * Recreate only requested cells from the same verified planes and versioned rules. */
public final class QualityMask {
    public record Category(String label, String color) {}
    public record Summary(long selected, long valid, long outside, List<Long> counts,
                          List<Category> legend, String rule) {}
    public record Pixel(int column, int row, int code, Integer classification,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Integer qaPixel,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Integer qaRadsat) {
        Pixel(int column, int row, int code, Integer classification) {
            this(column, row, code, classification, null, null);
        }
    }

    interface Filter extends RasterBlocks.RowFilter {
        void save(Map<String, String> metadata);
    }

    /** One polygon pass per row, independent per-index counts on the same immutable DN samples. */
    static class Counters implements Filter {
        private final RasterMetadata grid;
        private final String version;
        private final String[] operations;
        private final Classifier[] layers;
        private final long[][] counts;
        private long outside;

        Counters(RasterMetadata grid, String version, Map<String, String> pairs,
                 java.util.function.Function<String, Classifier> factory) {
            this.grid = grid;
            this.version = version;
            operations = pairs.entrySet().stream().filter(e -> grid.bandNames().contains(e.getValue()))
                    .map(Map.Entry::getKey).sorted().toArray(String[]::new);
            if (operations.length == 0) throw new IllegalArgumentException("Missing optical pair.");
            layers = java.util.Arrays.stream(operations).map(factory).toArray(Classifier[]::new);
            counts = new long[layers.length][layers[0].legend().size()];
        }

        @Override
        public void apply(ByteBuffer line, int row) {
            var selected = layers[0].selection(grid, row);
            int stride = WindowTiff.pixelBytes(grid);
            for (int x = 0; x < grid.width(); x++) {
                boolean inside = selected == null || selected.get(x);
                for (int i = 0; i < layers.length; i++) counts[i][layers[i].code(line, x, inside)]++;
                if (!inside) {
                    outside++;
                    java.util.Arrays.fill(line.array(), x * stride, (x + 1) * stride, (byte) 0);
                }
            }
        }

        @Override
        public void save(Map<String, String> metadata) {
            metadata.put("mask", version);
            metadata.put("outside", Long.toString(outside));
            for (int i = 0; i < operations.length; i++) {
                for (int j = 0; j < counts[i].length; j++) {
                    metadata.put(operations[i] + ".mask." + j, Long.toString(counts[i][j]));
                }
            }
        }
    }

    interface Classifier {
        java.util.BitSet selection(RasterMetadata grid, int row);
        List<Category> legend();
        int code(ByteBuffer samples, int column, boolean selected);
        Integer classification(ByteBuffer samples, int column);
    }

    private QualityMask() {}

    public static Map<String, Summary> summaries(DataReference ref) {
        if (LandsatQuality.VERSION.equals(ref.metadata().get("mask"))) return LandsatQuality.summaries(ref.metadata());
        if (!SentinelQuality.VERSION.equals(ref.metadata().get("mask"))) return Map.of();
        return SentinelQuality.summaries(ref.metadata());
    }

    private static Classifier layer(DataReference ref, String operation) {
        if (!summaries(ref).containsKey(operation)) throw new IllegalArgumentException("Unknown quality layer.");
        return LandsatQuality.VERSION.equals(ref.metadata().get("mask"))
                ? new LandsatQuality(ref.metadata(), operation) : new SentinelQuality(ref.metadata(), operation);
    }

    static Pixel pixel(ArtifactService.VerifiedRaster raw, String operation, int column, int row) throws IOException {
        var grid = raw.raster();
        var mask = layer(raw.reference(), operation);
        var sample = new RasterWindow(column, row, 1, 1);
        sample.validateBounds(grid);
        var line = WindowTiff.row(grid);
        var input = raw.stream();
        WindowTiff.checkHeader(input, grid);
        input.skipNBytes((long) row * line.capacity());
        WindowTiff.read(input, line);
        var selected = mask.selection(grid, row);
        boolean inside = selected == null || selected.get(column);
        if (inside && mask instanceof LandsatQuality flags) {
            return new Pixel(column, row, flags.code(line, column, true), null,
                    flags.pixel(line, column), flags.radsat(line, column));
        }
        return new Pixel(column, row, mask.code(line, column, inside),
                inside ? mask.classification(line, column) : null);
    }

    static byte[] preview(ArtifactService.VerifiedRaster raw, String operation, RasterWindow window) throws IOException {
        var grid = raw.raster();
        var mask = layer(raw.reference(), operation);
        var view = window == null ? RasterWindow.full(grid) : window;
        view.validateBounds(grid);
        var colors = mask.legend().stream().mapToInt(c -> Integer.decode(c.color())).toArray();
        return render(raw.stream(), grid, mask, colors, view);
    }

    private static byte[] render(InputStream input, RasterMetadata grid, Classifier mask, int[] colors,
                                 RasterWindow view) throws IOException {
        WindowTiff.checkHeader(input, grid);
        var line = WindowTiff.row(grid);
        int w = view.columns(), h = view.rows(), next = 0;
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            int row = view.row() + RasterWindow.nearest(y, view.height(), h);
            input.skipNBytes((long) (row - next) * line.capacity());
            WindowTiff.read(input, line);
            next = row + 1;
            var selected = mask.selection(grid, row);
            for (int x = 0; x < w; x++) {
                int col = view.column() + RasterWindow.nearest(x, view.width(), w);
                int code = mask.code(line, col, selected == null || selected.get(col));
                image.setRGB(x, y, colors[code]);
            }
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new MemoryCacheImageOutputStream(bytes)) {
            if (!ImageIO.write(image, "png", out)) throw new IOException("PNG writer unavailable");
        }
        return bytes.toByteArray();
    }
}
