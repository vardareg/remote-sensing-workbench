package tr.edu.iyte.gradplatform.plugin.processing;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.processing.SentinelPreparation.*;

class SentinelPreparationTest {
    @Test
    void acceptsOnlyClearClassesAndRejectsFillBeforeApplyingBandSpecificOffsets() {
        var tags = Map.of("B04.offset", "-500", "B04.quantification", "5000",
                "B08.offset", "-1000", "B08.quantification", "10000");
        var red = Calibration.band(tags, "B04");
        var nir = Calibration.band(tags, "B08");
        for (int scl = 0; scl <= 11; scl++) {
            assertThat(nir.reflectance(0, scl)).isEqualTo(MISSING);
            boolean clear = scl == 4 || scl == 5 || scl == 6;
            assertThat(nir.reflectance(5000, scl)).isEqualTo(clear ? .4 : MISSING);
            assertThat(red.reflectance(1500, scl)).isEqualTo(clear ? .2 : MISSING);
        }
        assertThat(nir.reflectance(1000, 4)).isZero();
        assertThat(nir.reflectance(500, 6)).isEqualTo(-.05);
        assertThatIllegalArgumentException().isThrownBy(() -> new Calibration(-1000, 0));
    }
}
