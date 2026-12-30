package tr.edu.iyte.gradplatform.artifact;

import java.awt.image.BandedSampleModel;
import java.awt.image.DataBuffer;
import java.awt.image.Raster;
import java.util.List;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

import static org.junit.jupiter.api.Assertions.*;

class RasterValueServiceTest {
    private RasterValueService.Statistics stats(Double noData, double... values) {
        var model = new BandedSampleModel(DataBuffer.TYPE_DOUBLE, values.length, 1, 1);
        var raster = Raster.createWritableRaster(model, null);
        raster.setSamples(0, 0, values.length, 1, 0, values);
        return RasterValueService.summarize(raster, "NDVI", noData);
    }

    @Test
    void noDataNeverBecomesZero() {
        assertEquals(new RasterValueService.Statistics("NDVI", 0, 3, null, null, null, List.of()),
                stats(-999.0, Double.NaN, -999, Double.POSITIVE_INFINITY));
        assertEquals(new RasterValueService.Statistics("NDVI", 2, 0, 0.0, 0.0, 0.0, List.of(2L)),
                stats(null, 0, 0));
    }

    @Test
    void histogramIncludesMaximumWithoutOverflow() {
        var stats = stats(null, -Double.MAX_VALUE, Double.MAX_VALUE, 0);
        assertEquals(0.0, stats.mean());
        assertEquals(1L, stats.histogram().getFirst());
        assertEquals(1L, stats.histogram().get(8));
        assertEquals(1L, stats.histogram().getLast());
        assertEquals(Double.MAX_VALUE, stats(null, Double.MAX_VALUE, Double.MAX_VALUE).mean());
    }

    @Test
    void extractValuesPreservesRowMajorOrderAndNoDataAsNull() {
        var model = new BandedSampleModel(DataBuffer.TYPE_DOUBLE, 2, 2, 1);
        var raster = Raster.createWritableRaster(model, null);
        raster.setSamples(0, 0, 2, 2, 0, new double[] { 0.1, -999.0, -0.5, Double.NaN });
        var grid = new RasterMetadata(2, 2, List.of("NDVI"), -999.0, 4326, 26.6, 38.2, 26.7, 38.3);
        var extracted = RasterValueService.extractValues(raster, grid);
        assertEquals("NDVI", extracted.band());
        assertEquals(2, extracted.width());
        assertEquals(2, extracted.height());
        assertArrayEquals(new Double[] { 0.1, null, -0.5, null }, extracted.values());
    }

    @Test
    void bandLookupMatchesExactOrCaseInsensitiveAndRejectsUnknownOrAmbiguous() {
        var grid = new RasterMetadata(2, 2, List.of("green", "red", "NIR"), null, 4326, 26.6, 38.2, 26.7, 38.3);
        assertEquals(0, RasterPreview.bandIndex(grid, "green"));
        assertEquals(2, RasterPreview.bandIndex(grid, "nir"));
        var unknown = assertThrows(IllegalArgumentException.class, () -> RasterPreview.bandIndex(grid, "secret-band"));
        assertFalse(unknown.getMessage().contains("secret-band"));
        assertThrows(IllegalArgumentException.class, () -> RasterPreview.bandIndex(grid, " "));
        var ambiguous = new RasterMetadata(2, 2, List.of("green", "nir", "NIR"), null, 4326, 26.6, 38.2, 26.7, 38.3);
        assertEquals(2, RasterPreview.bandIndex(ambiguous, "NIR"));
        assertThrows(IllegalArgumentException.class, () -> RasterPreview.bandIndex(ambiguous, "Nir"));
    }

    @Test
    void previewParamsValidateCombinationsWithoutEchoingRawInput() {
        var singleShared = PreviewParams.parse(null, null, null, null, "shared");
        assertTrue(singleShared.sharedStretch());
        assertTrue(singleShared.hasCustomSelection());
        var stretchError = assertThrows(PreviewParams.InvalidPreviewParamException.class,
                () -> PreviewParams.parse(null, null, null, null, "malicious-input"));
        assertEquals("INVALID_STRETCH", stretchError.code());
        assertFalse(stretchError.getMessage().contains("malicious-input"));
        assertThrows(PreviewParams.InvalidPreviewParamException.class,
                () -> PreviewParams.parse("green", "red", "green", "NIR", "band"));
        assertThrows(PreviewParams.InvalidPreviewParamException.class,
                () -> PreviewParams.parse(null, "red", "green", null, "band"));
    }

    @Test
    void sharedSingleBandStretchUsesAllBandsInFile() throws Exception {
        var tiff = new java.io.ByteArrayOutputStream();
        try (var stream = GeoTiffFixture.class.getResourceAsStream("/fixtures/green-red-nir.tif")) {
            assertNotNull(stream);
            stream.transferTo(tiff);
        }
        var grid = new RasterMetadata(4, 3, List.of("green", "red", "NIR"), 65535.0, 4326, 26.60, 38.29, 26.64, 38.35);
        var perBandOut = new java.io.ByteArrayOutputStream();
        var sharedOut = new java.io.ByteArrayOutputStream();
        var sharedCompOut = new java.io.ByteArrayOutputStream();
        RasterPreview.writeBand(new java.io.ByteArrayInputStream(tiff.toByteArray()), grid, perBandOut, 0, false);
        RasterPreview.writeBand(new java.io.ByteArrayInputStream(tiff.toByteArray()), grid, sharedOut, 0, true);
        RasterPreview.writeComposite(new java.io.ByteArrayInputStream(tiff.toByteArray()), grid, sharedCompOut, 0, 0, 0, true);
        var pb = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(perBandOut.toByteArray()));
        var sh = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(sharedOut.toByteArray()));
        var sc = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(sharedCompOut.toByteArray()));
        assertEquals(sh.getRGB(1, 1), sc.getRGB(1, 1));
        assertNotEquals(pb.getRGB(1, 1), sh.getRGB(1, 1));
    }

    @Test
    void sharedStretchSeparatesOffsetBandsInCompositePreview() throws Exception {
        var tiff = new java.io.ByteArrayOutputStream();
        try (var stream = GeoTiffFixture.class.getResourceAsStream("/fixtures/green-red-nir.tif")) {
            assertNotNull(stream);
            stream.transferTo(tiff);
        }
        var grid = new RasterMetadata(4, 3, List.of("green", "red", "NIR"), 65535.0, 4326, 26.60, 38.29, 26.64, 38.35);
        var perBandOut = new java.io.ByteArrayOutputStream();
        var sharedOut = new java.io.ByteArrayOutputStream();
        RasterPreview.writeComposite(new java.io.ByteArrayInputStream(tiff.toByteArray()), grid, perBandOut, 2, 1, 0, false);
        RasterPreview.writeComposite(new java.io.ByteArrayInputStream(tiff.toByteArray()), grid, sharedOut, 2, 1, 0, true);
        var perBandImg = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(perBandOut.toByteArray()));
        var sharedImg = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(sharedOut.toByteArray()));
        int pb = perBandImg.getRGB(2, 1);
        int sh = sharedImg.getRGB(2, 1);
        assertEquals((pb >> 16) & 255, (pb >> 8) & 255);
        assertEquals((pb >> 8) & 255, pb & 255);
        assertTrue(((sh >> 16) & 255) > ((sh >> 8) & 255) && ((sh >> 8) & 255) > (sh & 255));
        assertEquals(0, (sharedImg.getRGB(3, 2) >>> 24) & 255);
    }
}
