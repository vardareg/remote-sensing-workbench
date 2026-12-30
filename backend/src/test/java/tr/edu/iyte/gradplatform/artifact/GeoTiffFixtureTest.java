package tr.edu.iyte.gradplatform.artifact;

import java.awt.image.DataBuffer;
import java.io.IOException;
import java.nio.file.Path;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.plugins.tiff.TIFFDirectory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static javax.imageio.plugins.tiff.GeoTIFFTagSet.*;
import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.artifact.GeoTiffFixture.*;

class GeoTiffFixtureTest {

    private static final int GDAL_METADATA = 42112;
    private static final int GDAL_NODATA = 42113;

    @Test
    void preservesGeoreferencingAndSamplesAcrossTiffRoundTrip(@TempDir Path directory) throws Exception {
        Path source = copyTo(directory);
        assertEquals("a9a20ccfe558deda5dc895bb3414dfdb482f6d3d4290726fa13d24e7ae289407", digest(source));

        IIOImage image = read(source);
        assertFixture(image);
        Path output = directory.resolve("roundtrip.tif");
        var writer = ImageIO.getImageWritersByFormatName("TIFF").next();
        try (var stream = ImageIO.createImageOutputStream(output.toFile())) {
            writer.setOutput(stream);
            writer.write(null, image, writer.getDefaultWriteParam());
        } finally {
            writer.dispose();
        }
        assertFixture(read(output));
    }

    private static void assertFixture(IIOImage image) throws IOException {
        var tags = TIFFDirectory.createFromMetadata(image.getMetadata());
        var keys = tags.getTIFFField(TAG_GEO_KEY_DIRECTORY).getAsInts();
        assertEquals(2, inlineKey(keys, 1024)); // Geographic model
        assertEquals(1, inlineKey(keys, 1025)); // PixelIsArea
        assertEquals(4326, inlineKey(keys, 2048));
        assertNull(tags.getTIFFField(TAG_MODEL_TRANSFORMATION));
        var origin = tags.getTIFFField(TAG_MODEL_TIE_POINT).getAsDoubles();
        var scale = tags.getTIFFField(TAG_MODEL_PIXEL_SCALE).getAsDoubles();
        assertArrayEquals(new double[]{0, 0, 0, 26.60, 38.35, 0}, origin);
        assertArrayEquals(new double[]{0.01, 0.02, 0}, scale);

        var raster = image.getRenderedImage().getData();
        assertEquals(4, raster.getWidth());
        assertEquals(3, raster.getHeight());
        assertEquals(26.64, origin[3] + raster.getWidth() * scale[0], 1e-12);
        assertEquals(38.29, origin[4] - raster.getHeight() * scale[1], 1e-12);
        assertEquals(3, raster.getNumBands());
        assertEquals(DataBuffer.TYPE_USHORT, raster.getDataBuffer().getDataType());
        assertArrayEquals(new int[]{16, 16, 16}, raster.getSampleModel().getSampleSize());
        assertEquals("65535", tags.getTIFFField(GDAL_NODATA).getAsString(0));
        String descriptions = tags.getTIFFField(GDAL_METADATA).getAsString(0);
        String[] names = {"green", "red", "NIR"};
        for (int band = 0; band < names.length; band++) {
            assertTrue(descriptions.contains("sample=\"" + band + "\" role=\"description\">" + names[band] + "</Item>"));
            for (int y = 0; y < raster.getHeight(); y++) {
                for (int x = 0; x < raster.getWidth(); x++) {
                    int expected = x == 3 && y == 2 ? 65535 : 1000 * (band + 1) + 4 * y + x;
                    assertEquals(expected, raster.getSample(x, y, band), names[band] + " at " + x + "," + y);
                }
            }
        }
    }
}
