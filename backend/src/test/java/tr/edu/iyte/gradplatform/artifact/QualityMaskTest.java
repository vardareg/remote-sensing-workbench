package tr.edu.iyte.gradplatform.artifact;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.*;

class QualityMaskTest {
    private static final Map<String, String> TAGS = Map.of("B04.offset", "-1000", "B08.offset", "-1000",
            "B03.offset", "-1000", "B03.sha3", "green");

    @Test
    void rejectsSevenAndDistinguishesFillZeroSumAndValidZeroByOperation() {
        var quality = new SentinelQuality(TAGS, "NDVI");
        var water = new SentinelQuality(TAGS, "NDWI");
        var line = WindowTiff.row(grid(1, 1));
        for (int scl = 0; scl <= 11; scl++) {
            line.clear().putShort((short) 2000).putShort((short) 2000).putShort((short) scl).putShort((short) 0);
            assertThat(quality.code(line, 0, true)).isEqualTo(scl);
            assertThat(quality.code(line, 0, false)).isEqualTo(12);
            assertThat(water.code(line, 0, true)).isEqualTo(scl >= 4 && scl <= 6 ? 13 : scl);
        }
        line.clear().putShort((short) 900).putShort((short) 1100).putShort((short) 4).putShort((short) 1100);
        assertThat(quality.code(line, 0, true)).isEqualTo(14);
        assertThat(water.code(line, 0, true)).isEqualTo(4);
        line.putShort(4, (short) 12);
        assertThatIllegalArgumentException().isThrownBy(() -> quality.code(line, 0, true));
    }

    @Test
    void excludesFourHectaresFromTheDenominatorEvenWhenEverythingElseIsCloudy() throws IOException {
        var grid = grid(40, 30);
        for (int scl : new int[]{5, 7, 9}) {
            var source = fixture(grid, "0 0,400 0,400 100,200 100,200 300,0 300", scl);
            var summary = QualityMask.summaries(source.reference()).get("NDVI");
            assertThat(summary.selected()).isEqualTo(800);
            assertThat(summary.outside()).isEqualTo(400);
            assertThat(summary.valid()).isEqualTo(scl == 5 ? 800 : 0);
            assertThat(summary.counts().get(scl)).isEqualTo(800);
            assertThat(QualityMask.pixel(source, "NDVI", 39, 0)).isEqualTo(new QualityMask.Pixel(39, 0, 12, null));
            source.stream().reset();
            assertThat(QualityMask.pixel(source, "NDVI", 39, 29).classification()).isEqualTo(scl);
        }
    }

    @Test
    void maskAndNearestPreviewAgreeAcrossTheLastPartialBlock() throws IOException {
        var grid = grid(513, 513);
        var raw = fixture(grid, "0 0,5130 0,5130 10,5120 10,5120 5130,0 5130", 6);
        var summary = QualityMask.summaries(raw.reference()).get("NDWI");
        assertThat(summary.valid()).isEqualTo(513 * 512 + 1);
        assertThat(summary.outside()).isEqualTo(512);
        var overview = ImageIO.read(new ByteArrayInputStream(QualityMask.preview(raw, "NDWI", null)));
        assertThat(overview.getWidth()).isEqualTo(512);
        raw.stream().reset();
        var detail = ImageIO.read(new ByteArrayInputStream(QualityMask.preview(raw, "NDWI", new RasterWindow(511, 511, 2, 2))));
        assertThat(detail.getRGB(1, 0) & 0xffffff).isEqualTo(Integer.decode(summary.legend().get(12).color()));
        assertThat(detail.getRGB(1, 1) & 0xffffff).isEqualTo(Integer.decode(summary.legend().get(6).color()));
        raw.stream().reset();
        assertThat(QualityMask.pixel(raw, "NDWI", 512, 512).code()).isEqualTo(6);
        assertThatIllegalArgumentException().isThrownBy(() -> QualityMask.pixel(raw, "NDWI", 513, 512));
    }

    private static RasterMetadata grid(int width, int height) {
        return new RasterMetadata(width, height, Jp2Selection.WITH_GREEN, 0.0, 32635, 0, 0, width * 10, height * 10);
    }

    private static ArtifactService.VerifiedRaster fixture(RasterMetadata grid, String polygon, int scl) throws IOException {
        var metadata = new HashMap<>(TAGS);
        metadata.put("polygon", polygon);
        var filter = new SentinelQuality.Filter(grid, metadata);
        var bytes = new ByteArrayOutputStream();
        bytes.write(WindowTiff.header(grid));
        var line = WindowTiff.row(grid);
        for (int y = 0; y < grid.height(); y++) {
            line.clear();
            for (int x = 0; x < grid.width(); x++) {
                line.putShort((short) 1500).putShort((short) 1800).putShort((short) scl).putShort((short) 1900);
            }
            filter.apply(line.flip(), y);
            bytes.write(line.array());
        }
        filter.save(metadata);
        var ref = new DataReference(ArtifactId.generate(), DataType.SOURCE_RASTER, "image/tiff", bytes.size(),
                "SHA-256", "fixture", metadata);
        return new ArtifactService.VerifiedRaster(ref, grid, new ByteArrayInputStream(bytes.toByteArray()));
    }
}
