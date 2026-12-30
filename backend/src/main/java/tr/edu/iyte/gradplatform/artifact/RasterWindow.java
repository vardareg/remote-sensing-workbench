package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.InputStream;

import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

/** Half-open bounds in native cells. Only the display samples are decimated. */
public record RasterWindow(int column, int row, int width, int height) {
    public static final class InvalidWindow extends IllegalArgumentException {
        InvalidWindow() {
            super("Expected a window inside a large native raster");
        }
    }

    public static RasterWindow full(RasterMetadata grid) {
        return new RasterWindow(0, 0, grid.width(), grid.height());
    }

    public void validate(RasterMetadata grid) {
        if (!WindowTiff.large(grid)) throw new InvalidWindow();
        validateBounds(grid);
    }

    void validateBounds(RasterMetadata grid) {
        if (column < 0 || row < 0 || width < 1 || height < 1
                || column > grid.width() - width || row > grid.height() - height) {
            throw new InvalidWindow();
        }
    }

    private int scaled(int length) {
        return Math.max(1, (int) Math.round(length * Math.min(1, 512.0 / Math.max(width, height))));
    }

    int columns() { return scaled(width); }
    int rows() { return scaled(height); }

    static int nearest(int index, int cells, int samples) {
        return (int) ((2L * index + 1) * cells / (2L * samples));
    }

    double[][] read(InputStream input, RasterMetadata grid) throws IOException {
        validate(grid);
        WindowTiff.checkHeader(input, grid);
        int w = columns(), h = rows(), next = 0;
        var line = WindowTiff.row(grid);
        var samples = new double[grid.bandNames().size()][w * h];
        for (int y = 0; y < h; y++) {
            int source = row + nearest(y, height, h);
            input.skipNBytes((long) (source - next) * line.capacity());
            WindowTiff.read(input, line);
            next = source + 1;
            for (int x = 0; x < w; x++) {
                int col = column + nearest(x, width, w);
                for (int b = 0; b < samples.length; b++) {
                    samples[b][y * w + x] = WindowTiff.sample(line, grid, col, b);
                }
            }
        }
        return samples;
    }
}
