package tr.edu.iyte.gradplatform.artifact;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

import tr.edu.iyte.gradplatform.artifact.QualityMask.Category;
import tr.edu.iyte.gradplatform.artifact.QualityMask.Summary;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

/** SCL is a separate, lossless plane on each source grid. Do not treat it as reflectance. */
final class SentinelQuality implements QualityMask.Classifier {
    static final String VERSION = "s2-scl-p0-v1";
    private static final int OUTSIDE = 12, MISSING = 13, ZERO_SUM = 14;
    static final List<Category> LEGEND = List.of(
            new Category("No data", "#677181"),
            new Category("Saturated or defective", "#c03949"),
            new Category("Cast shadow / dark area", "#53406d"),
            new Category("Cloud shadow", "#8055b7"),
            new Category("Valid · vegetation", "#1c865b"),
            new Category("Valid · non-vegetated", "#d6ab63"),
            new Category("Valid · water", "#267abb"),
            new Category("Unclassified", "#bd739f"),
            new Category("Cloud · medium probability", "#b7c6d5"),
            new Category("Cloud · high probability", "#fcfcff"),
            new Category("Thin cirrus", "#84dfde"),
            new Category("Snow or ice", "#b8eaff"),
            new Category("Outside selection", "#212937"),
            new Category("Missing band sample", "#806553"),
            new Category("Zero denominator", "#e88035"));

    private static final Map<String, String> PAIRS = Map.of(
            "NDVI", "B04", "NDWI", "B03", "NDMI", "B11", "NBR", "B12");
    private final int stride, otherBand, nirBand, sclBand, otherOffset, nirOffset;
    private final CellSelection selection;

    SentinelQuality(Map<String, String> metadata, String operation) {
        var layout = SatelliteBands.select(1, SatelliteBands.required(metadata));
        String nir = layout.metres() == 20 ? "B8A" : "B08";
        String other = PAIRS.get(operation);
        otherBand = layout.roles().indexOf(other);
        nirBand = layout.roles().indexOf(nir);
        sclBand = layout.roles().indexOf("SCL");
        stride = layout.roles().size() * 2;
        nirOffset = Integer.parseInt(metadata.get(nir + ".offset"));
        otherOffset = Integer.parseInt(metadata.get(other + ".offset"));
        selection = new CellSelection(metadata);
    }

    @Override
    public List<Category> legend() {
        return LEGEND;
    }

    @Override
    public BitSet selection(RasterMetadata grid, int row) {
        return selection.row(grid, row);
    }

    @Override
    public Integer classification(ByteBuffer line, int x) {
        return Short.toUnsignedInt(line.getShort(x * stride + sclBand * 2));
    }

    @Override
    public int code(ByteBuffer line, int x, boolean selected) {
        if (!selected) return OUTSIDE;
        int scl = classification(line, x);
        if (scl > 11) throw new IllegalArgumentException("Unexpected scene class.");
        if (scl < 4 || scl > 6) return scl;
        int nir = Short.toUnsignedInt(line.getShort(x * stride + nirBand * 2));
        int other = Short.toUnsignedInt(line.getShort(x * stride + otherBand * 2));
        if (nir == 0 || other == 0) return MISSING;
        // All BOA bands share a single XML quantification value.
        return (long) nir + nirOffset + other + otherOffset == 0 ? ZERO_SUM : scl;
    }

    static final class Filter extends QualityMask.Counters {
        Filter(RasterMetadata grid, Map<String, String> metadata) {
            super(grid, VERSION, PAIRS, index -> new SentinelQuality(metadata, index));
        }
    }

    static Map<String, Summary> summaries(Map<String, String> metadata) {
        return PAIRS.keySet().stream().filter(index -> metadata.containsKey(index + ".mask.0"))
                .collect(java.util.stream.Collectors.toUnmodifiableMap(index -> index, index -> summary(metadata, index)));
    }

    private static Summary summary(Map<String, String> metadata, String operation) {
        long[] counts = new long[LEGEND.size()];
        for (int i = 0; i < counts.length; i++) counts[i] = Long.parseLong(metadata.get(operation + ".mask." + i));
        return new Summary(Arrays.stream(counts).sum() - counts[OUTSIDE], counts[4] + counts[5] + counts[6],
                counts[OUTSIDE], Arrays.stream(counts).boxed().toList(), LEGEND,
                (metadata.containsKey("B8A.sha3") ? "SCL 20 m · native." : "SCL 20 m · nearest neighbour to 10 m.")
                        + " Classes 4, 5 and 6 with both bands and a nonzero sum.");
    }
}
