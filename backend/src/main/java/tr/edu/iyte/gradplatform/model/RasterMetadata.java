package tr.edu.iyte.gradplatform.model;

import java.math.BigDecimal;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;

/** Native pixel-edge coordinates. Only the fixture uses the catalogue footprint as its grid. */
public record RasterMetadata(
        int width, int height, List<String> bandNames, Double noData,
        int srid, double west, double south, double east, double north,
        @JsonInclude(JsonInclude.Include.NON_NULL) AcquisitionPair dates
) {
    public RasterMetadata(int width, int height, List<String> bandNames, Double noData,
                          int srid, double west, double south, double east, double north) {
        this(width, height, bandNames, noData, srid, west, south, east, north, null);
    }

    public RasterMetadata {
        bandNames = List.copyOf(bandNames);
        boolean geographic = srid == 4326 && west >= -180 && east <= 180 && south >= -90 && north <= 90;
        // Landsat can retain a northern UTM CRS for scenes south of the equator.
        // Keep the signed northing and the file's SRID together.
        boolean signedNorthing = srid >= 32601 && srid <= 32660 && north - south == height * 30.0;
        boolean utm = (srid >= 32601 && srid <= 32660 || srid >= 32701 && srid <= 32760)
                && west >= -100000 && east <= 1210000 && north <= 10200000
                && south >= (signedNorthing ? -10000000 : -110000)
                && (east - west == width * 10.0 && north - south == height * 10.0
                    || east - west == width * 20.0 && north - south == height * 20.0
                    || east - west == width * 30.0 && north - south == height * 30.0);
        if (!(west < east && south < north && (geographic || utm))) {
            throw new IllegalArgumentException("Expected geographic bounds or a native 10 m, 20 m or 30 m UTM window");
        }
        if (width <= 0 || height <= 0 || bandNames.isEmpty()) {
            throw new IllegalArgumentException("Raster dimensions and band count must be positive");
        }
    }

    public int metres() {
        if (srid == 4326) throw new IllegalStateException("Geographic grids do not have a metric step");
        return (int) ((east - west) / width);
    }

    public static RasterMetadata northUp(int sourceEpsg, int width, int height, List<String> bandNames,
                                  Double noData, double west, double north, double scaleX, double scaleY) {
        if (sourceEpsg != 4326) {
            throw new IllegalArgumentException("Expected EPSG:4326 source raster");
        }
        // Match the decimal grid used for point sampling. Rounding the span before adding
        // the origin can move an exclusive edge and every internal pixel boundary.
        var east = BigDecimal.valueOf(west).add(BigDecimal.valueOf(scaleX).multiply(BigDecimal.valueOf(width)));
        var south = BigDecimal.valueOf(north).subtract(BigDecimal.valueOf(scaleY).multiply(BigDecimal.valueOf(height)));
        return new RasterMetadata(width, height, bandNames, noData, sourceEpsg,
                west, south.doubleValue(), east.doubleValue(), north);
    }
}
