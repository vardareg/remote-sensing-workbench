package tr.edu.iyte.gradplatform.artifact;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

import tr.edu.iyte.gradplatform.artifact.QualityMask.Category;
import tr.edu.iyte.gradplatform.artifact.QualityMask.Summary;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

/** Native QA words, with one deterministic reason per index and cell. Never interpret them as SCL. */
public final class LandsatQuality implements QualityMask.Classifier {
    static final String VERSION = "landsat-c2-qa-p0-v1";
    private static final int TERRAIN = 6, SATURATION = 7, MISSING = 8, VALID = 9, WATER = 10, OUTSIDE = 11;
    private static final List<Category> LEGEND = List.of(
            new Category("Fill", "#677181"),
            new Category("Dilated cloud", "#b7c6d5"),
            new Category("Cirrus", "#84dfde"),
            new Category("Cloud", "#fcfcff"),
            new Category("Cloud shadow", "#8055b7"),
            new Category("Snow or ice", "#b8eaff"),
            new Category("Terrain occlusion", "#53406d"),
            new Category("Saturated band", "#c03949"),
            new Category("Missing band sample", "#806553"),
            new Category("Valid", "#1c865b"),
            new Category("Valid · water", "#267abb"),
            new Category("Outside selection", "#212937"));

    private static final Map<String, String> PAIRS = Map.of(
            "NDVI", "SR_B4", "NDWI", "SR_B3", "NDMI", "SR_B6", "NBR", "SR_B7");
    private final int stride, other, nir, quality, saturation;
    private final CellSelection selection;

    LandsatQuality(Map<String, String> metadata, String index) {
        var roles = SatelliteBands.select(2, SatelliteBands.required(metadata)).roles();
        String code = PAIRS.get(index);
        stride = roles.size() * 2;
        other = roles.indexOf(code) * 2;
        nir = roles.indexOf("SR_B5") * 2;
        quality = roles.indexOf("QA_PIXEL") * 2;
        saturation = 16 | (1 << (code.charAt(4) - '1'));
        selection = new CellSelection(metadata);
    }

    public static boolean accepts(int pixel, int radsat, int band) {
        return reason(pixel, radsat, 1 << (band - 1)) == VALID;
    }

    private static int reason(int pixel, int radsat, int saturation) {
        if ((pixel & 63) != 0) return Integer.numberOfTrailingZeros(pixel);
        if ((radsat & 2048) != 0) return TERRAIN;
        if ((radsat & saturation) != 0) return SATURATION;
        return VALID;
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
    public Integer classification(ByteBuffer line, int column) {
        return null;
    }

    int pixel(ByteBuffer line, int column) {
        return Short.toUnsignedInt(line.getShort(column * stride + quality));
    }

    int radsat(ByteBuffer line, int column) {
        return Short.toUnsignedInt(line.getShort(column * stride + quality + 2));
    }

    @Override
    public int code(ByteBuffer line, int column, boolean selected) {
        if (!selected) return OUTSIDE;
        int pixel = pixel(line, column);
        int reason = reason(pixel, radsat(line, column), saturation);
        if (reason != VALID) return reason;
        int start = column * stride;
        if (line.getShort(start + nir) == 0 || line.getShort(start + other) == 0) return MISSING;
        // With the checked C2 coefficients, 11 * (a + b) - 160000 cannot be zero for integer DN.
        return (pixel & 128) != 0 ? WATER : VALID;
    }

    static final class Filter extends QualityMask.Counters {
        Filter(RasterMetadata grid, Map<String, String> metadata) {
            super(grid, VERSION, PAIRS, index -> new LandsatQuality(metadata, index));
        }
    }

    static Map<String, Summary> summaries(Map<String, String> metadata) {
        return PAIRS.keySet().stream().filter(index -> metadata.containsKey(index + ".mask.0"))
                .collect(java.util.stream.Collectors.toUnmodifiableMap(index -> index, index -> summary(metadata, index)));
    }

    private static Summary summary(Map<String, String> metadata, String operation) {
        long[] counts = new long[LEGEND.size()];
        for (int i = 0; i < counts.length; i++) counts[i] = Long.parseLong(metadata.get(operation + ".mask." + i));
        return new Summary(Arrays.stream(counts).sum() - counts[OUTSIDE], counts[VALID] + counts[WATER],
                counts[OUTSIDE], Arrays.stream(counts).boxed().toList(), LEGEND,
                "QA_PIXEL and QA_RADSAT at 30 m. Both participating bands must be valid. Water is included.");
    }
}
