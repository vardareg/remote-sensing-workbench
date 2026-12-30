package tr.edu.iyte.gradplatform.plugin.processing;

import java.util.Random;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.processing.LandsatPreparation.*;

class LandsatPreparationTest {
    private final Calibration red = new Calibration(.0000275, -.2, 4);
    private final Calibration nir = new Calibration(.0000275, -.2, 5);
    private final Calibration green = new Calibration(.0000275, -.2, 3);

    @Test
    void surfaceReflectanceUsesBothCoefficientsOnceAndPreservesWater() {
        double n = nir.sample(20000, 128, 0);
        double r = red.sample(12000, 128, 0);
        assertThat(n).isCloseTo(.35, within(1e-15));
        assertThat(r).isCloseTo(.13, within(1e-15));
        assertThat((n - r) / (n + r)).isCloseTo(11.0 / 24, within(1e-15)).isNotEqualTo(.25);
        assertThat(red.sample(0, 0, 0)).isEqualTo(MISSING);
        assertThatThrownBy(() -> new Calibration(.00002, -.1, 4)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void eachBitHasOnlyItsIntendedEffect() {
        for (int bit = 0; bit < 16; bit++) {
            int mask = 1 << bit;
            for (var band : new Calibration[]{red, nir, green}) {
                assertThat(band.sample(18000, mask, 0) == MISSING).isEqualTo(bit <= 5);
                assertThat(band.sample(18000, 128, mask) == MISSING).isEqualTo(bit == 11 || bit == band.band() - 1);
            }
        }
    }

    @Test
    void independentIntegerOracleForMixedQualityFlagsAndUnsignedDn() {
        var random = new Random(80309);
        for (int i = 0; i < 10000; i++) {
            int dn = random.nextInt(65536);
            int qa = random.nextInt(65536) & (i % 2 == 0 ? 0xffc0 : 0xffff);
            int sat = random.nextInt(65536);
            double expected = (11L * dn - 80000) / 400000.0;
            assertThat(red.sample(dn, qa, sat)).isCloseTo(dn == 0 || qa % 64 != 0 || (sat & 2056) != 0
                    ? MISSING : expected, within(1e-15));
        }
    }
}
