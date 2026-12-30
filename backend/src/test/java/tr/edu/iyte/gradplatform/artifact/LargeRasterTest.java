package tr.edu.iyte.gradplatform.artifact;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.GeoTiffIO;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.*;

class LargeRasterTest {
    private final RasterGrid tile = new RasterGrid(32635, 399960, 4300020, 10, 10980, 10980);

    @Test
    void admissionUsesTheOriginEvenWhenTheEncodedInputIsSmall() {
        var type = DataType.SOURCE_RASTER;
        var id = ArtifactId.generate();
        assertThat(new DataReference(id, type, "image/tiff", 100, "SHA-256", "test",
                java.util.Map.of("origin", "UPLOADED_PRODUCT")).requiresLargeInputPermit()).isTrue();
        assertThat(new DataReference(id, type, "image/tiff", 100, "SHA-256", "test",
                java.util.Map.of()).requiresLargeInputPermit()).isFalse();
    }

    @Test
    void fullSceneRequiresExplicitChoiceAndExactEdges() {
        var full = new ProductRegion(tile.epsg(), tile.west(), tile.south(), tile.east(), tile.north(), true);
        assertThat(ProductRegion.from(full.parameters()).resolve(tile)).isEqualTo(tile);
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ProductRegion(32635, 399961, 4190220, 509760, 4300020).resolve(tile));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ProductRegion(32635, 399961, 4190220, 509760, 4300020, true).resolve(tile));
        var grid = new ProductRegion(32635, 465320, 4238420, 471320, 4244420).resolve(tile);
        assertThat(tile.windowFor(grid)).isEqualTo(new RasterGrid.Window(6536, 5560, 600, 600));
    }

    @ParameterizedTest
    @ValueSource(ints = {511, 512, 513, 600})
    void finalColumnAndRowAreAddressableAcrossStripBoundaries(int side) throws Exception {
        var grid = new RasterMetadata(side, 513, List.of("NDVI"), -1e10,
                32635, 465320, 4239290, 465320 + side * 10, 4244420);
        var bytes = new ByteArrayOutputStream();
        bytes.write(WindowTiff.header(grid));
        var line = WindowTiff.row(grid);
        for (int row = 0; row < grid.height(); row++) {
            line.clear();
            for (int x = 0; x < side; x++) line.putDouble(row * 1000 + x);
            bytes.write(line.array());
        }
        var content = bytes.toByteArray();
        assertThat(WindowTiff.size(grid)).isEqualTo(content.length);
        var last = new RasterWindow(side - 2, 511, 2, 2);
        assertThat(last.read(new ByteArrayInputStream(content), grid)[0])
                .containsExactly(511000 + side - 2, 511000 + side - 1, 512000 + side - 2, 512000 + side - 1);
        var overview = RasterWindow.full(grid);
        assertThat(overview.read(new ByteArrayInputStream(content), grid)[0].length).isLessThanOrEqualTo(262144);
        assertThatIllegalArgumentException().isThrownBy(() -> new RasterWindow(1, 0, Integer.MAX_VALUE, 1).validate(grid));
        // 511 × 513 falls one cell below the existing small-file budget.
        if (side == 511) {
            assertThat(GeoTiffIO.read(new ByteArrayInputStream(content)).getRenderedImage().getHeight()).isEqualTo(513);
        } else {
            assertThatIOException().isThrownBy(() -> GeoTiffIO.read(new ByteArrayInputStream(content)));
        }
        assertThatIOException().isThrownBy(() -> last.read(new ByteArrayInputStream(content, 0, content.length - 1), grid));
        content[30] ^= 1;
        assertThatIOException().isThrownBy(() -> overview.read(new ByteArrayInputStream(content), grid));
    }

    @Test
    void threeBandFloat64TileUsesLongOffsetsWithoutAllocatingTheImage() throws IOException {
        var grid = new RasterMetadata(10980, 10980, List.of("red", "NIR", "green"), -1e10,
                32635, tile.west(), tile.south(), tile.east(), tile.north());
        assertThat(WindowTiff.size(grid)).isEqualTo(8192L + 10980L * 10980 * 24);
        assertThat(WindowTiff.row(grid).capacity()).isEqualTo(10980 * 24);
    }
}
