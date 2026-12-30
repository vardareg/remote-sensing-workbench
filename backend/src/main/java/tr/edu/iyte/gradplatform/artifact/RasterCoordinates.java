package tr.edu.iyte.gradplatform.artifact;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

/** Keep the public profile contract in WGS 84. Never interpolate a projected footprint. */
@Component
public final class RasterCoordinates {
    public record Point(double x, double y) {}
    public record Location(double longitude, double latitude) {}

    private final JdbcTemplate jdbc;

    RasterCoordinates(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Point project(RasterMetadata grid, double longitude, double latitude) {
        if (grid.srid() == 4326) return new Point(longitude, latitude);
        if (!(longitude >= -180 && longitude <= 180 && latitude >= -90 && latitude <= 90)) {
            throw new IllegalArgumentException("Invalid WGS 84 coordinate");
        }
        var point = transform(longitude, latitude, 4326, grid.srid());
        return new Point(onGridLine(point.x(), grid.west(), grid.metres()),
                onGridLine(point.y(), grid.north(), grid.metres()));
    }

    // A native 20 m centre can lie exactly on two 10 m grid lines. A round trip
    // through WGS 84 introduces nanometre noise before the half-open cell lookup.
    private static double onGridLine(double value, double origin, int spacing) {
        double edge = origin + Math.rint((value - origin) / spacing) * spacing;
        return Math.abs(value - edge) <= 1e-8 ? edge : value;
    }

    Location centre(RasterMetadata grid, int column, int row) {
        if (column < 0 || row < 0 || column >= grid.width() || row >= grid.height()) {
            throw new IllegalArgumentException("Outside raster");
        }
        double x = grid.west() + (column + .5) * (grid.east() - grid.west()) / grid.width();
        double y = grid.north() - (row + .5) * (grid.north() - grid.south()) / grid.height();
        var point = transform(x, y, grid.srid(), 4326);
        return new Location(point.x(), point.y());
    }

    private Point transform(double x, double y, int source, int target) {
        try {
            return jdbc.queryForObject("""
                    SELECT ST_X(p), ST_Y(p)
                    FROM (SELECT ST_Transform(ST_SetSRID(ST_MakePoint(?, ?), ?), ?) AS p) projected
                    """, (rs, row) -> new Point(rs.getDouble(1), rs.getDouble(2)), x, y, source, target);
        } catch (org.springframework.dao.DataAccessException error) {
            // PROJ rejects points far outside the valid projection domain.
            if (error.getRootCause() instanceof java.sql.SQLException sql && "XX000".equals(sql.getSQLState())) {
                throw new IllegalArgumentException("Outside projection", error);
            }
            throw error;
        }
    }
}
