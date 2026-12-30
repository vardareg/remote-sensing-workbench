package tr.edu.iyte.gradplatform.artifact;

import java.util.BitSet;
import java.util.Map;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

/** Intersect a user ring with the scanline spans of a reprojected footprint. */
public final class CellSelection {
    private final PixelPolygon polygon;
    private final String[] spans;

    public CellSelection(Map<String, String> metadata) {
        this(metadata.get("polygon"), metadata.get("coverageRows"));
    }

    public CellSelection(String ring, String coverage) {
        polygon = ring == null ? null : new PixelPolygon(ring);
        spans = coverage == null ? null : coverage.split(";", -1);
    }

    public BitSet row(RasterMetadata grid, int row) {
        return row((int) grid.west(), (int) grid.north(), grid.metres(), grid.width(), row);
    }

    BitSet row(int west, int north, int step, int width, int row) {
        var selected = polygon == null ? null : polygon.row(west, north, step, width, row);
        if (spans == null) return selected;
        var inside = new BitSet(width);
        if (!spans[row].isEmpty()) {
            for (String segment : spans[row].split(",")) {
                int split = segment.indexOf('-');
                inside.set(Integer.parseInt(segment.substring(0, split)), Integer.parseInt(segment.substring(split + 1)));
            }
        }
        if (selected != null) inside.and(selected);
        return inside;
    }
}
