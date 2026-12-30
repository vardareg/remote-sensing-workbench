package tr.edu.iyte.gradplatform.plugin.analysis;

import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.*;

class IndexChangeTest {
    // Frozen independent centre controls from P0 pixels.csv (Sentinel-2 followed by Landsat).
    @ParameterizedTest
    @CsvSource({
        "NDVI,0.2121697357886309,0.2057460611677479,-0.00642367462088299",
        "NDWI,-0.2244237767893247,-0.2355175688509022,-0.011093792061577477",
        "NDMI,0.11437677053824363,0.016516516516516516,-0.09786025402172711",
        "NBR,0.22379933890725257,0.10643513789581205,0.11736420101144052",
        "NDVI,0.34131152867276765,0.3699568779044615,0.028645349231693894",
        "NDWI,-0.38546298626842296,-0.4279355612931379,-0.042472575024714965",
        "NDMI,0.07719654923107866,0.11591451631237921,0.038717967081300556",
        "NBR,0.24448128819136977,0.28005789580059853,-0.03557660760922875",
        "NBR,0.62,0.18,0.44"
    })
    void direction(IndexChange change, double before, double after, double expected) {
        assertThat(change.difference(before, after)).isCloseTo(expected, within(2e-6));
    }

    @Test
    void requiresBothSamplesAndPreservesZero() {
        var random = new Random(1027);
        for (var change : IndexChange.values()) {
            for (double missing : new double[]{-1e10, Double.NaN, Double.POSITIVE_INFINITY}) {
                assertThat(change.difference(missing, 0)).isEqualTo(IndexChange.NO_DATA);
                assertThat(change.difference(0, missing)).isEqualTo(IndexChange.NO_DATA);
            }
            for (int i = 0; i < 500; i++) {
                double a = random.nextGaussian(), b = random.nextGaussian();
                assertThat(change.difference(a, a)).isZero();
                assertThat(change.difference(a, b)).isEqualTo(-change.difference(b, a));
            }
        }
    }
}
