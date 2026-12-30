package tr.edu.iyte.gradplatform.artifact;

import java.awt.image.DataBuffer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import javax.imageio.plugins.tiff.BaselineTIFFTagSet;
import javax.imageio.plugins.tiff.TIFFDirectory;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.GeoTiffIO;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.assertThat;

class WindowTiffTest {
    @Test
    void mixedQualityAndDnKeepZeroAndTheNativeThirtyMetreScale() throws Exception {
        var grid = new RasterMetadata(2, 1, List.of("SR_B4", "SR_B5", "QA_PIXEL", "QA_RADSAT", "SR_B3"),
                null, 32635, 353985, 4423785, 354045, 4423815);
        var bytes = new ByteArrayOutputStream();
        bytes.write(WindowTiff.header(grid));
        var row = WindowTiff.row(grid);
        row.putShort(14, (short) 65535);
        bytes.write(row.array());
        var image = GeoTiffIO.read(new ByteArrayInputStream(bytes.toByteArray()));
        var tags = TIFFDirectory.createFromMetadata(image.getMetadata());
        assertThat(tags.containsTIFFField(42113)).isFalse();
        assertThat(tags.getTIFFField(33550).getAsDoubles()).containsExactly(30, 30, 0);
        assertThat(image.getRenderedImage().getData().getSample(1, 0, 2)).isEqualTo(65535);
        assertThat(image.getRenderedImage().getData().getSample(0, 0, 3)).isZero();
    }

    @Test
    void scientificBandsReopenWithoutAnAlphaChannelOrSampleConversion() throws Exception {
        for (boolean raw : List.of(true, false)) {
            var names = raw ? List.of("B04", "B08", "SCL") : List.of("red", "NIR");
            var grid = new RasterMetadata(200, 199, names, raw ? 0.0 : -1e10,
                    32635, 467320, 4240430, 469320, 4242420);
            var tiff = new WindowTiff(grid, raw ? DataBuffer.TYPE_USHORT : DataBuffer.TYPE_DOUBLE);
            double[] expected = raw ? new double[]{65535, 4028, 5} : new double[]{-.01, .3028};
            tiff.samples().setPixel(199, 198, expected);
            var bytes = new ByteArrayOutputStream();
            tiff.write(bytes);
            var image = GeoTiffIO.read(new ByteArrayInputStream(bytes.toByteArray()));
            var tags = TIFFDirectory.createFromMetadata(image.getMetadata());
            assertThat(tags.getTIFFField(BaselineTIFFTagSet.TAG_EXTRA_SAMPLES).getAsInts()).containsOnly(0);
            assertThat(tags.getTIFFField(42113).getAsString(0)).isEqualTo(grid.noData().toString());
            assertThat(image.getRenderedImage().getData().getPixel(199, 198, (double[]) null)).isEqualTo(expected);
            RasterPreview.write(new ByteArrayInputStream(bytes.toByteArray()), grid, new ByteArrayOutputStream());
        }
    }
}
