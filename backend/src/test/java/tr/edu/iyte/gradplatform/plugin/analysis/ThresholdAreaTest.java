package tr.edu.iyte.gradplatform.plugin.analysis;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.*;

class ThresholdAreaTest {
    private static final double MISSING = -1e10;

    @ParameterizedTest
    @CsvSource({"10,0.8,0.4", "20,3.2,1.6", "30,7.2,3.6"})
    void estimatesHectaresOnTheNativeGrid(int metres, double valid, double above) throws IOException {
        double[] cells = new double[100];
        Arrays.fill(cells, 0, 20, MISSING);
        Arrays.fill(cells, 20, 60, .4);
        var area = scan(metres, null, .3, 10, cells);
        assertThat(area).isEqualTo(new ThresholdArea(100, 0, 20, 80, 40, valid, above, 50.0));
    }

    @Test
    void usesTheStoredDoubleIncludingAdjacentValuesAndZero() throws IOException {
        double[] samples = {.3, Math.nextUp(.3), Math.nextDown(.3), 0, -0.0, MISSING,
                Double.NEGATIVE_INFINITY, Double.NaN, Double.POSITIVE_INFINITY};
        var result = scan(10, null, .3, 3, samples);
        assertThat(result.validCells()).isEqualTo(5);
        assertThat(result.aboveCells()).isOne();
        assertThat(result.percentOfValid()).isEqualTo(20);
        assertThat(scan(10, null, -.1, 3, samples).aboveCells()).isEqualTo(5);
        assertThat(scan(10, null, 1, 3, samples).percentOfValid()).isZero();
        assertThat(scan(20, null, -2, 1, MISSING).percentOfValid()).isNull();
    }

    @Test
    void includesCentresOnTheDiagonalAndExcludesEvenFiniteExteriorValues() throws IOException {
        // Top row has one selected centre. The other two rows have two and three.
        var area = scan(10, "0 0,30 0,0 30", 0, 3, 1, 1, 1, 1, MISSING, 1, 1, 1, 1);
        assertThat(area).isEqualTo(new ThresholdArea(6, 3, 1, 5, 5, .05, .05, 100.0));
    }

    @Test
    void storesTheRoundedCalibratedRatioBeforeComparing() {
        // At 0.30 even binary64 subtraction of the two reflectances can cross the boundary.
        for (int n = 1; n <= 4000; n++) {
            assertThat(BandMathTool.ratio(13 * n / 10000.0, 7 * n / 10000.0, 10000)).isEqualTo(.3);
        }
        var random = new Random(30);
        for (int i = 0; i < 1000; i++) {
            int a = random.nextInt(1, 65536), b = random.nextInt(1, 65536);
            double ratio = BandMathTool.ratio(a * .0000275 - .2, b * .0000275 - .2, 400000);
            assertThat(ratio).isEqualTo(11.0 * (a - b) / (11 * (a + b) - 160000));
        }
    }

    @Test
    void isMonotoneAndIndependentOfReadChunkSize() throws IOException {
        var random = new Random(842);
        var cells = random.doubles(1000, -2, 2).toArray();
        for (int i = 0; i < cells.length; i += 7) cells[i] = MISSING;
        double previous = Double.POSITIVE_INFINITY;
        for (int step = -20; step <= 20; step++) {
            double threshold = step / 10.0;
            var result = scan(10, null, threshold, 100, cells);
            assertThat(result.aboveHectares()).isLessThanOrEqualTo(previous);
            assertThat(result.aboveCells()).isEqualTo(Arrays.stream(cells).filter(v -> v > threshold).count());
            assertThat(scan(10, null, threshold, 8, cells)).isEqualTo(result);
            previous = result.aboveHectares();
        }
    }

    @Test
    void rejectsGeographicAreaAndNonFiniteThresholds() {
        var grid = new RasterMetadata(1, 1, List.of("NDVI"), MISSING, 4326, 1, 1, 2, 2);
        assertThatIllegalArgumentException().isThrownBy(() ->
                ThresholdArea.scan(ByteArrayInputStream.nullInputStream(), grid, null, .3));
        assertThatIllegalArgumentException().isThrownBy(() -> scan(10, null, Double.NaN, 1, 0));
    }

    private static ThresholdArea scan(int step, String ring, double threshold, int width, double... cells)
            throws IOException {
        var grid = new RasterMetadata(width, cells.length / width, List.of("NDVI"), MISSING,
                32635, 0, 0, width * step, cells.length / width * step);
        var bytes = new ByteArrayOutputStream();
        bytes.write(WindowTiff.header(grid));
        var row = WindowTiff.row(grid);
        for (double sample : cells) {
            row.putDouble(sample);
            if (!row.hasRemaining()) {
                bytes.write(row.array());
                row.clear();
            }
        }
        return ThresholdArea.scan(new ByteArrayInputStream(bytes.toByteArray()), grid, ring, threshold);
    }
}
