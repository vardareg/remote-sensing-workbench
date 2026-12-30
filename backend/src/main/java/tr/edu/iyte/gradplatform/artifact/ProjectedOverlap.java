package tr.edu.iyte.gradplatform.artifact;

import java.util.ArrayList;
import java.util.Arrays;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Different UTM zones. Transform a densified boundary once, never the catalogue envelope. */
@Component
final class ProjectedOverlap {
    record Coverage(RasterGrid grid, String rows) {}
    private record Point(double x, double y) {}
    private final JdbcTemplate jdbc;

    ProjectedOverlap(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    RasterGrid sourceWindow(RasterGrid tile, RasterGrid target) {
        var box = jdbc.queryForObject("""
                SELECT ST_XMin(g), ST_YMax(g), ST_XMax(g), ST_YMin(g) FROM
                  (SELECT ST_Transform(ST_Segmentize(ST_MakeEnvelope(?, ?, ?, ?, ?), 100), ?) AS g) transformed
                """, (rs, i) -> new double[]{rs.getDouble(1), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4)},
                target.west(), target.south(), target.east(), target.north(), target.epsg(), tile.epsg());
        int step = tile.spacing();
        int x = Math.max(0, (int) Math.floor((box[0] - tile.west()) / step) - 1);
        int y = Math.max(0, (int) Math.floor((tile.north() - box[1]) / step) - 1);
        int endX = Math.min(tile.width(), (int) Math.ceil((box[2] - tile.west()) / step) + 1);
        int endY = Math.min(tile.height(), (int) Math.ceil((tile.north() - box[3]) / step) + 1);
        return new RasterGrid(tile.epsg(), tile.west() + x * step, tile.north() - y * step, step, endX - x, endY - y);
    }

    Coverage resolve(RasterGrid earlier, RasterGrid later, ProductRegion area) {
        var selected = area.resolve(earlier);
        var points = jdbc.query("""
                SELECT ST_X(geom), ST_Y(geom) FROM ST_DumpPoints(
                    ST_Transform(ST_Segmentize(ST_MakeEnvelope(?, ?, ?, ?, ?), 100), ?))
                ORDER BY path
                """, (rs, i) -> new Point(rs.getDouble(1), rs.getDouble(2)),
                later.west(), later.south(), later.east(), later.north(), later.epsg(), earlier.epsg());
        int step = selected.spacing();
        var rows = new ArrayList<double[]>();
        for (int y = 0; y < selected.height(); y++) rows.add(new double[0]);
        // Each edge contributes to just the scanlines it crosses. Half-open crossings avoid duplicate vertices.
        for (int i = 1; i < points.size(); i++) {
            var a = points.get(i - 1);
            var b = points.get(i);
            int start = (int) Math.ceil((selected.north() - Math.max(a.y, b.y)) / step - .5);
            int end = (int) Math.ceil((selected.north() - Math.min(a.y, b.y)) / step - .5);
            for (int y = Math.max(0, start); y < Math.min(end, selected.height()); y++) {
                double north = selected.north() - (y + .5) * step;
                double x = a.x + (b.x - a.x) * (north - a.y) / (b.y - a.y);
                var row = rows.get(y);
                var next = Arrays.copyOf(row, row.length + 1);
                next[row.length] = (x - selected.west()) / step - .5;
                rows.set(y, next);
            }
        }
        int left = selected.width(), right = 0, top = selected.height(), bottom = 0;
        var lines = new ArrayList<int[]>();
        var polygon = new CellSelection(area.polygon(), null);
        for (int y = 0; y < rows.size(); y++) {
            var crossings = rows.get(y);
            if (crossings.length % 2 != 0) throw new IllegalArgumentException("Cannot project the later footprint.");
            Arrays.sort(crossings);
            var line = new java.util.BitSet();
            for (int j = 0; j < crossings.length; j += 2) {
                int x = Math.max(0, (int) Math.ceil(crossings[j]));
                int end = Math.min(selected.width(), (int) Math.floor(crossings[j + 1]) + 1);
                if (end > x) line.set(x, end);
            }
            // Retain just crossing pairs. The ring is already in the revision and is applied separately.
            var spans = new int[crossings.length];
            int n = 0;
            for (int x = line.nextSetBit(0); x >= 0; x = line.nextSetBit(line.nextClearBit(x))) {
                spans[n++] = x;
                spans[n++] = line.nextClearBit(x);
            }
            lines.add(Arrays.copyOf(spans, n));
            var ring = polygon.row(selected.west(), selected.north(), step, selected.width(), y);
            if (ring != null) line.and(ring);
            if (line.isEmpty()) continue;
            left = Math.min(left, line.nextSetBit(0));
            right = Math.max(right, line.length());
            top = Math.min(top, y);
            bottom = y + 1;
        }
        if (left >= right) throw new IllegalArgumentException("The two footprints have no overlapping selected pixel centres.");
        var grid = new RasterGrid(selected.epsg(), selected.west() + left * step, selected.north() - top * step,
                step, right - left, bottom - top);
        var encoded = new java.util.StringJoiner(";");
        for (var line : lines.subList(top, bottom)) {
            var spans = new java.util.StringJoiner(",");
            for (int i = 0; i < line.length; i += 2) {
                int from = Math.max(left, line[i]);
                int to = Math.min(right, line[i + 1]);
                if (from < to) spans.add((from - left) + "-" + (to - left));
            }
            encoded.add(spans.toString());
        }
        return new Coverage(grid, encoded.toString());
    }
}
