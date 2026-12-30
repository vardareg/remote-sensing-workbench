package tr.edu.iyte.gradplatform.artifact;

/** North-up, square, whole-metre grid. Coordinates denote the upper left edge, never a pixel centre. */
record RasterGrid(int epsg, int west, int north, int spacing, int width, int height) {
    RasterGrid {
        if (epsg < 1 || epsg > 99999 || spacing < 1 || width < 1 || height < 1) {
            throw new IllegalArgumentException("Invalid raster grid");
        }
        Math.addExact(west, Math.multiplyExact(width, spacing));
        Math.subtractExact(north, Math.multiplyExact(height, spacing));
        Math.multiplyExact((long) width * height, 32L);
    }

    long cells() {
        return (long) width * height;
    }

    int east() {
        return west + width * spacing;
    }

    int south() {
        return north - height * spacing;
    }

    /** Only exact edge alignment and integer nearest-neighbour expansion are supported here. */
    Window windowFor(RasterGrid target) {
        long dx = (long) target.west - west;
        long dy = (long) north - target.north;
        if (target.epsg != epsg || spacing % target.spacing != 0 || dx < 0 || dy < 0
                || dx % spacing != 0 || dy % spacing != 0 || target.east() > east()
                || target.south() < south() || (target.width * target.spacing) % spacing != 0
                || (target.height * target.spacing) % spacing != 0) {
            throw new IllegalArgumentException("Window is outside or misaligned with its native grid");
        }
        return new Window((int) (dx / spacing), (int) (dy / spacing),
                target.width * target.spacing / spacing, target.height * target.spacing / spacing);
    }

    record Window(int column, int row, int width, int height) {}
}
