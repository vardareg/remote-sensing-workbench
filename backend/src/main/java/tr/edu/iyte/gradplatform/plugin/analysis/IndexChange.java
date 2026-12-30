package tr.edu.iyte.gradplatform.plugin.analysis;

enum IndexChange {
    NDVI("deltaNDVI"), NDWI("deltaNDWI"), NDMI("deltaNDMI"), NBR("dNBR");

    // Input and output use the calibrated Float64 index sentinel.
    static final double NO_DATA = -1e10;
    final String band;

    IndexChange(String band) {
        this.band = band;
    }

    String order() {
        return this == NBR ? "before - after" : "after - before";
    }

    double difference(double before, double after) {
        if (before == NO_DATA || after == NO_DATA || !Double.isFinite(before) || !Double.isFinite(after)) {
            return NO_DATA;
        }
        double value = this == NBR ? before - after : after - before;
        return Double.isFinite(value) ? value : NO_DATA;
    }
}
