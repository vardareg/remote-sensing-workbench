package tr.edu.iyte.gradplatform.analysis;

import java.util.HashMap;
import java.util.Map;

import tr.edu.iyte.gradplatform.artifact.SatelliteWindows;

/** All published rasters survive the run. Only one stage at a time uses extraction or warp scratch. */
final class ChangeBudget {
    private static final long PREVIEW = 2L << 20;
    private final Map<String, Long> rasters = new HashMap<>();
    private long scratch;

    void branch(String reader, String preparation, String index, SatelliteWindows.PairedPlan plan) {
        output(reader, plan.sourceBytes());
        output(preparation, plan.preparedBytes());
        output(index, plan.indexBytes());
        scratch = Math.max(scratch, plan.scratchBytes());
    }

    void output(String stage, long bytes) {
        rasters.putIfAbsent(stage, bytes);
    }

    void verify(SatelliteWindows windows) {
        try {
            long stored = PREVIEW * rasters.size();
            for (long bytes : rasters.values()) stored = Math.addExact(stored, bytes);
            windows.checkChangeSpace(stored, scratch);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("The combined change analysis exceeds the disk budget.");
        }
    }
}
