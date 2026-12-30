package tr.edu.iyte.gradplatform.plugin.ingestion;

import java.io.IOException;
import java.io.InputStream;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

public record GeoTiffInspection(byte[] bytes, RasterMetadata raster) {
    public static GeoTiffInspection read(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(GeoTiffReader.MAX_BYTES + 1);
        return new GeoTiffInspection(bytes, GeoTiffReader.inspect(bytes));
    }
}
