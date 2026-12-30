package tr.edu.iyte.gradplatform.artifact;

/** Intersect on the earlier grid. The selection remains in its original coordinates, including the ring. */
final class CommonGrid {
    private CommonGrid() {}

    static RasterGrid resolve(RasterGrid before, RasterGrid after, ProductRegion area) {
        var selected = area.resolve(before);
        if (after.epsg() != before.epsg()) {
            throw new IllegalArgumentException("Transform the later coverage to the earlier UTM zone first.");
        }
        int step = before.spacing();
        int left = Math.max(0, Math.ceilDiv(after.west() - selected.west() - step / 2, step));
        int top = Math.max(0, Math.ceilDiv(selected.north() - after.north() - step / 2, step));
        int right = Math.min(selected.width(), Math.floorDiv(after.east() - selected.west() - step / 2, step) + 1);
        int bottom = Math.min(selected.height(), Math.floorDiv(selected.north() - after.south() - step / 2, step) + 1);
        if (left >= right || top >= bottom) throw disjoint();
        var target = new RasterGrid(before.epsg(), selected.west() + left * step, selected.north() - top * step,
                step, right - left, bottom - top);
        if (area.polygon() != null && new PixelPolygon(area.polygon()).count(target) == 0) throw disjoint();
        return target;
    }

    static RasterGrid readWindow(RasterGrid tile, RasterGrid target) {
        int step = tile.spacing();
        int dx = target.west() - tile.west();
        int dy = tile.north() - target.north();
        if (dx % step == 0 && dy % step == 0) {
            tile.windowFor(target);
            return target;
        }
        // Include only the neighbours that can contribute a positive bilinear weight.
        int x = Math.max(0, Math.floorDiv(dx, step));
        int y = Math.max(0, Math.floorDiv(dy, step));
        int endX = Math.min(tile.width(), Math.ceilDiv(dx, step) + target.width());
        int endY = Math.min(tile.height(), Math.ceilDiv(dy, step) + target.height());
        return new RasterGrid(tile.epsg(), tile.west() + x * step, tile.north() - y * step,
                step, endX - x, endY - y);
    }

    private static IllegalArgumentException disjoint() {
        return new IllegalArgumentException("The selected area has no overlapping pixel centres on the two dates.");
    }
}
