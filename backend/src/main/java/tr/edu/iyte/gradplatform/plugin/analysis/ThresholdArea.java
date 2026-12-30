package tr.edu.iyte.gradplatform.plugin.analysis;

import java.io.IOException;
import java.io.InputStream;

import tr.edu.iyte.gradplatform.artifact.CellSelection;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

/** Grid estimates from the persisted index, independent of the preview and quality histogram. */
record ThresholdArea(long selectedCells, long outsideCells, long invalidCells, long validCells, long aboveCells,
                     double validHectares, double aboveHectares, Double percentOfValid) {
    static ThresholdArea scan(InputStream input, RasterMetadata grid, String ring, double threshold)
            throws IOException {
        return scan(input, grid, ring, null, threshold);
    }

    static ThresholdArea scan(InputStream input, RasterMetadata grid, String ring, String coverage, double threshold)
            throws IOException {
        if (grid.srid() == 4326 || grid.bandNames().size() != 1 || !Double.isFinite(threshold)) {
            throw new IllegalArgumentException("Choose a single native metric index and a finite threshold.");
        }
        int step = grid.metres(); // RasterMetadata verifies UTM, square cells and the supported spacings.
        var selection = new CellSelection(ring, coverage);
        WindowTiff.checkHeader(input, grid);
        var row = WindowTiff.row(grid);
        double missing = grid.noData() == null ? Double.NaN : grid.noData();
        long outside = 0, valid = 0, above = 0;
        for (int y = 0; y < grid.height(); y++) {
            WindowTiff.read(input, row);
            var inside = selection.row(grid, y);
            for (int x = 0; x < grid.width(); x++) {
                double value = row.getDouble();
                if (inside != null && !inside.get(x)) {
                    outside++;
                } else if (Double.isFinite(value) && value != missing) {
                    valid++;
                    if (value > threshold) above++;
                }
            }
        }
        long selected = (long) grid.width() * grid.height() - outside;
        return new ThresholdArea(selected, outside, selected - valid, valid, above,
                valid * step * step / 10000.0, above * step * step / 10000.0,
                valid == 0 ? null : 100.0 * above / valid);
    }
}
