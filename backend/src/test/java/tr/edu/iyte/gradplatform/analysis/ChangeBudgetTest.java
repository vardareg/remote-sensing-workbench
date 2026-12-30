package tr.edu.iyte.gradplatform.analysis;

import java.util.Map;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.artifact.SatelliteWindows;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChangeBudgetTest {
    @Test
    void includesAllTwelveOutputsButCountsSharedPreparationsAndPeakScratchOnlyOnce() {
        var windows = mock(SatelliteWindows.class);
        var budget = new ChangeBudget();
        for (int i = 0; i < 4; i++) {
            budget.branch("early", "a", "a-" + i, new SatelliteWindows.PairedPlan(Map.of(), 100, 500, 25, 400));
            budget.branch("late", "b", "b-" + i, new SatelliteWindows.PairedPlan(Map.of(), 200, 500, 25, 700));
            budget.output("difference-" + i, 25);
        }
        budget.verify(windows);
        verify(windows).checkChangeSpace(1600 + (16L << 21), 700);
    }

    @Test
    void rejectsAnOverflowBeforeConsultingTheStore() {
        var windows = mock(SatelliteWindows.class);
        var budget = new ChangeBudget();
        budget.output("too-large", Long.MAX_VALUE);
        assertThatIllegalArgumentException().isThrownBy(() -> budget.verify(windows)).withMessageContaining("disk");
        verifyNoInteractions(windows);
    }
}
