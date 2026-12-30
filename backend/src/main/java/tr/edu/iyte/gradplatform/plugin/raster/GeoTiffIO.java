package tr.edu.iyte.gradplatform.plugin.raster;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.plugins.tiff.TIFFImageReadParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** ImageIO access for catalogued rasters that have already passed ingestion. */
public final class GeoTiffIO {
    private GeoTiffIO() {}

    public static IIOImage read(InputStream input) throws IOException {
        var reader = ImageIO.getImageReadersByFormatName("TIFF").next();
        try (var stream = new MemoryCacheImageInputStream(input)) {
            reader.setInput(stream);
            if ((long) reader.getWidth(0) * reader.getHeight(0) > 262_144) {
                throw new IOException("Use windowed access for large rasters");
            }
            // The dimension probe caches only standard tags. Preserve GDAL metadata on small rasters.
            stream.seek(0);
            reader.setInput(stream);
            var params = (TIFFImageReadParam) reader.getDefaultReadParam();
            params.setReadUnknownTags(true); // GDAL band descriptions and NoData
            return reader.readAll(0, params);
        } finally {
            reader.dispose();
        }
    }

    public static void write(IIOImage image, OutputStream output) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("TIFF").next();
        try (var stream = new MemoryCacheImageOutputStream(output)) {
            writer.setOutput(stream);
            writer.write(null, image, writer.getDefaultWriteParam());
        } finally {
            writer.dispose();
        }
    }
}
