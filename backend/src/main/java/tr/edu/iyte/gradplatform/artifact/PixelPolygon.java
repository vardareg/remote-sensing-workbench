package tr.edu.iyte.gradplatform.artifact;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.regex.Pattern;

/** One simple ring in native whole metres. Implicit closure keeps the V1 scalar unambiguous. */
public final class PixelPolygon {
    private static final Pattern PAIR = Pattern.compile("-?[0-9]{1,8} -?[0-9]{1,8}");
    private static final int LIMIT = 128;
    private record Point(int x, int y) {}
    private final Point[] points;

    public PixelPolygon(String encoded) {
        if (encoded.length() > LIMIT * 20) throw new IllegalArgumentException("Polygon is too long.");
        String[] vertices = encoded.split(",", -1);
        if (vertices.length < 3 || vertices.length > LIMIT) {
            throw new IllegalArgumentException("Use 3 to 128 polygon vertices.");
        }
        points = new Point[vertices.length];
        var seen = new HashSet<Point>();
        for (int i = 0; i < vertices.length; i++) {
            String pair = vertices[i];
            if (!PAIR.matcher(pair).matches()) {
                throw new IllegalArgumentException("Enter easting and northing in whole metres for each vertex.");
            }
            int space = pair.indexOf(' ');
            points[i] = new Point(Integer.parseInt(pair.substring(0, space)), Integer.parseInt(pair.substring(space + 1)));
            if (!seen.add(points[i])) {
                throw new IllegalArgumentException("Use distinct vertices. The last edge closes automatically.");
            }
        }
        validateEdges();
    }

    private Point point(int i) {
        return points[i % points.length];
    }

    private static long turn(Point a, Point b, Point c) {
        return (long) (b.x - a.x) * (c.y - a.y) - (long) (b.y - a.y) * (c.x - a.x);
    }

    private static boolean overlaps(int a, int b, int c, int d) {
        return Math.max(Math.min(a, b), Math.min(c, d)) <= Math.min(Math.max(a, b), Math.max(c, d));
    }

    private static boolean straddles(Point a, Point b, Point c, Point d) {
        return Long.signum(turn(a, b, c)) * Long.signum(turn(a, b, d)) <= 0;
    }

    private void validateEdges() {
        for (int i = 0; i < points.length; i++) {
            Point a = point(i), b = point(i + 1), next = point(i + 2);
            if (turn(a, b, next) == 0 && (long) (a.x - b.x) * (next.x - b.x)
                    + (long) (a.y - b.y) * (next.y - b.y) > 0) {
                throw new IllegalArgumentException("Polygon has zero area or an edge doubles back.");
            }
            for (int j = i + 2; j < points.length; j++) {
                if (i == 0 && j == points.length - 1) continue;
                Point c = point(j), d = point(j + 1);
                if (overlaps(a.x, b.x, c.x, d.x) && overlaps(a.y, b.y, c.y, d.y)
                        && straddles(a, b, c, d) && straddles(c, d, a, b)) {
                    throw new IllegalArgumentException("Polygon edges " + (i + 1) + " and " + (j + 1)
                            + " intersect. Move a vertex to avoid crossing or touching.");
                }
            }
        }
    }

    void checkBounds(int west, int south, int east, int north) {
        var x = Arrays.stream(points).mapToInt(Point::x).summaryStatistics();
        var y = Arrays.stream(points).mapToInt(Point::y).summaryStatistics();
        if (x.getMin() != west || x.getMax() != east || y.getMin() != south || y.getMax() != north) {
            throw new IllegalArgumentException("The four edges must match the polygon's exact bounds.");
        }
    }

    long count(RasterGrid grid) {
        long cells = 0;
        for (int row = 0; row < grid.height(); row++) {
            cells += row(grid.west(), grid.north(), grid.spacing(), grid.width(), row).cardinality();
        }
        return cells;
    }

    /** Scan the requested row only. Pair half-open edge crossings and include both ends of
     * every span. Horizontal edges and upper extrema also belong to the closed boundary. */
    public BitSet row(int west, int north, int spacing, int width, int row) {
        var selected = new BitSet(width);
        int y = north - row * spacing - spacing / 2;
        int first = west + spacing / 2;
        double[] crossings = new double[points.length];
        int n = 0;
        for (int i = 0; i < points.length; i++) {
            Point a = point(i), b = point(i + 1);
            if (a.y == y) {
                int end = b.y == y ? b.x : a.x;
                span(selected, width, first, spacing, Math.min(a.x, end), Math.max(a.x, end));
            }
            if ((a.y > y) != (b.y > y)) {
                // Form the numerator exactly before division, including for centres on sloping edges.
                long numerator = (long) a.x * (b.y - a.y) + (long) (b.x - a.x) * (y - a.y);
                crossings[n++] = numerator / (double) (b.y - a.y);
            }
        }
        Arrays.sort(crossings, 0, n);
        for (int i = 0; i < n; i += 2) span(selected, width, first, spacing, crossings[i], crossings[i + 1]);
        return selected;
    }

    private static void span(BitSet cells, int width, int first, int spacing, double left, double right) {
        int start = Math.max(0, (int) Math.ceil((left - first) / spacing));
        int end = Math.min(width, 1 + (int) Math.floor((right - first) / spacing));
        if (start < end) cells.set(start, end);
    }
}
