package tr.edu.iyte.gradplatform.artifact;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;

import tr.edu.iyte.gradplatform.model.ProductMetadata;

/** Closed bounds in whole metres in the product CRS. A cell belongs by its centre. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ProductRegion(int epsg, int west, int south, int east, int north, Boolean fullScene,
                             String polygon) {
    public ProductRegion(int epsg, int west, int south, int east, int north, Boolean fullScene) {
        this(epsg, west, south, east, north, fullScene, null);
    }

    public ProductRegion(int epsg, int west, int south, int east, int north) {
        this(epsg, west, south, east, north, null);
    }

    public static final List<String> PARAMETERS = List.of("epsg", "west", "south", "east", "north");

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ProductRegion from(Map<String, Object> settings) {
        boolean explicit = settings.containsKey("fullScene");
        boolean shape = settings.containsKey("polygon");
        if (settings.size() != PARAMETERS.size() + (explicit ? 1 : 0) + (shape ? 1 : 0)
                || shape && !(settings.get("polygon") instanceof String)
                || explicit && !(settings.get("fullScene") instanceof Boolean)
                || !PARAMETERS.stream().allMatch(k -> settings.get(k) instanceof Integer)) {
            throw new IllegalArgumentException("Expected an integer EPSG code and four whole-metre edges.");
        }
        return new ProductRegion((int) settings.get("epsg"), (int) settings.get("west"),
                (int) settings.get("south"), (int) settings.get("east"), (int) settings.get("north"),
                (Boolean) settings.get("fullScene"), (String) settings.get("polygon"));
    }

    public Map<String, Object> parameters() {
        var params = new java.util.HashMap<String, Object>();
        params.putAll(Map.of("epsg", epsg, "west", west, "south", south, "east", east, "north", north));
        if (fullScene != null) params.put("fullScene", fullScene);
        if (polygon != null) params.put("polygon", polygon);
        return Map.copyOf(params);
    }

    public void validate(ProductMetadata product) {
        validate(product, product.grids().getFirst().metres());
    }

    public void validate(ProductMetadata product, int step) {
        resolve(nativeGrid(product, step));
    }

    static RasterGrid nativeGrid(ProductMetadata product, int step) {
        var grid = product.grids().stream().filter(g -> g.metres() == step).findFirst().orElseThrow();
        return new RasterGrid(grid.epsg(), grid.transform().get(0), grid.transform().get(3),
                step, grid.width(), grid.height());
    }

    RasterGrid resolve(RasterGrid tile) {
        if (epsg != tile.epsg()) throw new IllegalArgumentException("Use the selected tile's UTM CRS.");
        if (west >= east || south >= north) throw new IllegalArgumentException("Choose an area with positive width and height.");
        if (east <= tile.west() || west >= tile.east() || north <= tile.south() || south >= tile.north()) {
            throw new IllegalArgumentException("The selection does not intersect this tile.");
        }
        if (west < tile.west() || east > tile.east() || north > tile.north() || south < tile.south()) {
            throw new IllegalArgumentException("Keep every edge inside the selected tile.");
        }
        int step = tile.spacing();
        int x = Math.ceilDiv(west - tile.west() - step / 2, step);
        int y = Math.ceilDiv(tile.north() - north - step / 2, step);
        int width = Math.floorDiv(east - tile.west() - step / 2, step) + 1 - x;
        int height = Math.floorDiv(tile.north() - south - step / 2, step) + 1 - y;
        if (width < 1 || height < 1) throw noCentre(step);
        var grid = new RasterGrid(epsg, tile.west() + x * step, tile.north() - y * step, step, width, height);
        long selected = grid.cells();
        if (polygon != null) {
            if (Boolean.TRUE.equals(fullScene)) throw new IllegalArgumentException("Choose a polygon or Full scene.");
            var ring = new PixelPolygon(polygon);
            ring.checkBounds(west, south, east, north);
            selected = ring.count(grid);
            if (selected == 0) throw noCentre(step);
        }
        if (Boolean.TRUE.equals(fullScene)) {
            if (west != tile.west() || north != tile.north() || east != tile.east() || south != tile.south()) {
                throw new IllegalArgumentException("Full scene requires this tile's exact native bounds.");
            }
        } else if (selected == tile.cells()) {
            throw new IllegalArgumentException("Select Full scene explicitly to process the entire tile.");
        }
        return grid;
    }

    private static IllegalArgumentException noCentre(int step) {
        return new IllegalArgumentException("Include at least one " + step + " m pixel centre within the tile.");
    }

    // Read the enclosing whole SCL cells. Trim the halo after exact 2× nearest-neighbour expansion.
    static RasterGrid cover(RasterGrid tile, RasterGrid target) {
        int left = (target.west() - tile.west()) / 20 * 20 + tile.west();
        int top = tile.north() - (tile.north() - target.north()) / 20 * 20;
        return new RasterGrid(target.epsg(), left, top, 10,
                2 * Math.ceilDiv(target.east() - left, 20), 2 * Math.ceilDiv(top - target.south(), 20));
    }
}
