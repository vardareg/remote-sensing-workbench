package tr.edu.iyte.gradplatform.plugin.ingestion;

import java.io.IOException;

public final class InvalidGeoTiffException extends IOException {
    InvalidGeoTiffException() {
        super("INVALID_GEOTIFF");
    }
}
