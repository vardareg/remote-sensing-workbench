package tr.edu.iyte.gradplatform.artifact;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

public final class RasterPreview {
    private RasterPreview() {}

    public static void write(InputStream input, RasterMetadata metadata, OutputStream output) throws IOException {
        writeBand(input, metadata, output, 0);
    }

    public static void write(InputStream input, RasterMetadata metadata, OutputStream output, PreviewParams params)
            throws IOException {
        if (params.band() != null) {
            writeBand(input, metadata, output, bandIndex(metadata, params.band()), params.sharedStretch());
        } else if (params.hasComposite()) {
            writeComposite(input, metadata, output,
                    bandIndex(metadata, params.r()),
                    bandIndex(metadata, params.g()),
                    bandIndex(metadata, params.b()),
                    params.sharedStretch());
        } else {
            writeBand(input, metadata, output, 0, params.sharedStretch());
        }
    }

    static void writeWindow(InputStream input, RasterMetadata grid, OutputStream output,
                            PreviewParams params, RasterWindow window) throws IOException {
        var channels = params.hasComposite()
                ? new int[]{bandIndex(grid, params.r()), bandIndex(grid, params.g()), bandIndex(grid, params.b())}
                : new int[]{params.band() == null ? 0 : bandIndex(grid, params.band())};
        var samples = window.read(input, grid);
        double[] min = new double[samples.length], max = new double[samples.length];
        java.util.Arrays.fill(min, Double.POSITIVE_INFINITY);
        java.util.Arrays.fill(max, Double.NEGATIVE_INFINITY);
        for (int b = 0; b < samples.length; b++) {
            int index = params.sharedStretch() ? 0 : b;
            for (double v : samples[b]) {
                if (valid(v, grid.noData())) {
                    min[index] = Math.min(min[index], v);
                    max[index] = Math.max(max[index], v);
                }
            }
        }
        int width = window.columns();
        var preview = new BufferedImage(width, window.rows(), BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < samples[0].length; i++) {
            int rgb = 0xff000000;
            for (int k = 0; k < 3; k++) {
                int b = channels[k % channels.length];
                double v = samples[b][i];
                if (!valid(v, grid.noData())) {
                    rgb = 0;
                    break;
                }
                int range = params.sharedStretch() ? 0 : b;
                rgb |= channel(v, min[range], max[range]) << (16 - k * 8);
            }
            preview.setRGB(i % width, i / width, rgb);
        }
        writePng(preview, output);
    }

    public static int bandIndex(RasterMetadata metadata, String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Band name is required");
        var bands = metadata.bandNames();
        int exact = -1;
        for (int i = 0; i < bands.size(); i++) {
            if (bands.get(i).equals(name)) {
                if (exact >= 0) throw new IllegalArgumentException("Ambiguous band name");
                exact = i;
            }
        }
        if (exact >= 0) return exact;
        int matched = -1;
        for (int i = 0; i < bands.size(); i++) {
            if (bands.get(i).equalsIgnoreCase(name)) {
                if (matched >= 0) throw new IllegalArgumentException("Ambiguous band name");
                matched = i;
            }
        }
        if (matched >= 0) return matched;
        throw new IllegalArgumentException("Unknown band name");
    }

    public static void writeBand(InputStream input, RasterMetadata metadata, OutputStream output, int bandIndex)
            throws IOException {
        writeBand(input, metadata, output, bandIndex, false);
    }

    public static void writeBand(InputStream input, RasterMetadata metadata, OutputStream output,
                                 int bandIndex, boolean sharedStretch) throws IOException {
        var source = readSource(input, metadata);
        var pixels = source.getRaster();
        if (bandIndex < 0 || bandIndex >= pixels.getNumBands()) {
            throw new IllegalArgumentException("Band index out of range");
        }
        int width = metadata.width();
        int height = metadata.height();
        var range = sharedStretch
                ? sharedRange(pixels, width, height, metadata.noData(), allBandIndices(pixels.getNumBands()))
                : range(pixels, width, height, metadata.noData(), bandIndex);
        var preview = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double sample = pixels.getSampleDouble(x, y, bandIndex);
                if (valid(sample, metadata.noData())) {
                    int gray = channel(sample, range[0], range[1]);
                    preview.setRGB(x, y, 0xff000000 | gray * 0x010101);
                }
            }
        }
        writePng(preview, output);
    }

    public static void writeComposite(InputStream input, RasterMetadata metadata, OutputStream output,
                                      int redBand, int greenBand, int blueBand) throws IOException {
        writeComposite(input, metadata, output, redBand, greenBand, blueBand, false);
    }

    public static void writeComposite(InputStream input, RasterMetadata metadata, OutputStream output,
                                      int redBand, int greenBand, int blueBand, boolean sharedStretch)
            throws IOException {
        var source = readSource(input, metadata);
        var pixels = source.getRaster();
        int count = pixels.getNumBands();
        if (redBand < 0 || redBand >= count || greenBand < 0 || greenBand >= count || blueBand < 0 || blueBand >= count) {
            throw new IllegalArgumentException("Band index out of range");
        }
        int width = metadata.width();
        int height = metadata.height();
        double[] redRange;
        double[] greenRange;
        double[] blueRange;
        if (sharedStretch) {
            var shared = sharedRange(pixels, width, height, metadata.noData(), allBandIndices(count));
            redRange = shared;
            greenRange = shared;
            blueRange = shared;
        } else {
            var memo = new HashMap<Integer, double[]>();
            redRange = memo.computeIfAbsent(redBand, b -> range(pixels, width, height, metadata.noData(), b));
            greenRange = memo.computeIfAbsent(greenBand, b -> range(pixels, width, height, metadata.noData(), b));
            blueRange = memo.computeIfAbsent(blueBand, b -> range(pixels, width, height, metadata.noData(), b));
        }
        var preview = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double rSample = pixels.getSampleDouble(x, y, redBand);
                double gSample = pixels.getSampleDouble(x, y, greenBand);
                double bSample = pixels.getSampleDouble(x, y, blueBand);
                if (valid(rSample, metadata.noData()) && valid(gSample, metadata.noData())
                        && valid(bSample, metadata.noData())) {
                    int r = channel(rSample, redRange[0], redRange[1]);
                    int g = channel(gSample, greenRange[0], greenRange[1]);
                    int b = channel(bSample, blueRange[0], blueRange[1]);
                    preview.setRGB(x, y, 0xff000000 | (r << 16) | (g << 8) | b);
                }
            }
        }
        writePng(preview, output);
    }

    private static int[] allBandIndices(int count) {
        int[] indices = new int[count];
        for (int i = 0; i < count; i++) indices[i] = i;
        return indices;
    }

    private static double[] sharedRange(java.awt.image.Raster pixels, int width, int height,
                                        Double noData, int[] bands) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (int band : bands) {
            var r = range(pixels, width, height, noData, band);
            min = Math.min(min, r[0]);
            max = Math.max(max, r[1]);
        }
        return new double[] { min, max };
    }

    private static BufferedImage readSource(InputStream input, RasterMetadata metadata) throws IOException {
        long cells = (long) metadata.width() * metadata.height();
        if (cells <= 0 || cells > RasterValueService.MAX_GRID_CELLS) {
            throw new IOException("Raster dimensions exceed preview budget");
        }
        try (var stream = new MemoryCacheImageInputStream(input)) {
            var readers = ImageIO.getImageReadersByFormatName("TIFF");
            if (!readers.hasNext()) {
                throw new IOException("TIFF reader unavailable");
            }
            var reader = readers.next();
            try {
                reader.setInput(stream);
                if (reader.getWidth(0) != metadata.width() || reader.getHeight(0) != metadata.height()) {
                    throw new IOException("Raster dimensions disagree with catalogue");
                }
                var source = reader.read(0);
                if (source.getRaster().getNumBands() != metadata.bandNames().size()) {
                    throw new IOException("Raster band count disagrees with catalogue");
                }
                return source;
            } finally {
                reader.dispose();
            }
        }
    }

    private static double[] range(java.awt.image.Raster pixels, int width, int height, Double noData, int band) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double sample = pixels.getSampleDouble(x, y, band);
                if (valid(sample, noData)) {
                    min = Math.min(min, sample);
                    max = Math.max(max, sample);
                }
            }
        }
        return new double[] { min, max };
    }

    private static int channel(double sample, double min, double max) {
        if (max == min) return 128;
        return Math.clamp((int) Math.round(255 * fraction(sample, min, max)), 0, 255);
    }

    private static void writePng(BufferedImage preview, OutputStream output) throws IOException {
        try (var stream = new MemoryCacheImageOutputStream(output)) {
            if (!ImageIO.write(preview, "PNG", stream)) {
                throw new IOException("PNG encoder unavailable");
            }
        }
    }

    static double fraction(double value, double min, double max) {
        if (min == max) return 0.5;
        if (Double.isFinite(max - min)) return (value - min) / (max - min);
        return (value / 2 - min / 2) / (max / 2 - min / 2);
    }

    static boolean valid(double sample, Double noData) {
        return Double.isFinite(sample) && (noData == null || sample != noData);
    }
}
