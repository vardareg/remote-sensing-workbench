package tr.edu.iyte.gradplatform.artifact;

import java.util.Random;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

import static org.assertj.core.api.Assertions.*;

class ProductRegionTest {
    private final RasterGrid tile = new RasterGrid(32635, 399960, 4300020, 10, 10980, 10980);

    @Test
    void jsonCannotSilentlyMoveAnEdgeOrDiscardUnknownCoordinates() {
        var mapper = JsonMapper.builder().build();
        var valid = new ProductRegion(32635, 467320, 4240420, 469320, 4242420);
        var json = mapper.writeValueAsString(valid);
        assertThat(mapper.readValue(json, ProductRegion.class)).isEqualTo(valid);
        for (String edge : new String[]{"467320.9", "\"467320\"", "null", "467320,\"other\":123"}) {
            assertThatThrownBy(() -> mapper.readValue(json.replace("467320", edge), ProductRegion.class))
                    .isInstanceOf(tools.jackson.core.JacksonException.class);
        }
    }

    @Test
    void urlaWindowUsesNativeEdgesAndClosedCentreTests() {
        var grid = new ProductRegion(32635, 467320, 4240420, 469320, 4242420).resolve(tile);
        assertThat(tile.windowFor(grid)).isEqualTo(new RasterGrid.Window(6736, 5760, 200, 200));
        for (int west : new int[]{465320, 465325, 465326}) {
            var result = new ProductRegion(32635, west, 4241420, 465340, 4241425).resolve(tile);
            assertThat(result.west()).isEqualTo(west == 465326 ? 465330 : 465320);
        }
        for (var invalid : new ProductRegion[]{
                new ProductRegion(32735, 467320, 4240420, 469320, 4242420),
                new ProductRegion(32635, 467320, 4240420, 467324, 4242420),
                new ProductRegion(32635, 467320, 4240420, 467320, 4242420),
                new ProductRegion(32635, 467320, 4240420, 510000, 4242420),
                new ProductRegion(32635, Integer.MIN_VALUE, 4240420, 469320, 4242420)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> invalid.resolve(tile));
        }
    }

    @Test
    void shiftedNonSquareScenesResolveTheSameGroundCells() {
        for (int shift : new int[]{0, 50}) {
            var scene = new RasterGrid(32635, 353985 - shift * 30, 4423815, 30, 7751, 7871);
            for (int west : new int[]{465320, 465330, 465331}) {
                var grid = new ProductRegion(32635, west, 4238420, 471320, 4244420).resolve(scene);
                int skip = west > 465330 ? 1 : 0;
                assertThat(scene.windowFor(grid)).isEqualTo(new RasterGrid.Window(3711 + shift + skip,
                        5980, 200 - skip, 200));
            }
            assertThat(new ProductRegion(scene.epsg(), scene.west(), scene.south(), scene.east(), scene.north(),
                    true).resolve(scene)).isEqualTo(scene);
        }
    }

    @Test
    void keepsNegativeNorthingsOnTheDeclaredThirtyMetreGrid() {
        var scene = new RasterGrid(32635, 465315, -4244385, 30, 16, 2);
        var selected = new ProductRegion(32635, 465315, -4244415, 465795, -4244385).resolve(scene);
        assertThat(scene.windowFor(selected)).isEqualTo(new RasterGrid.Window(0, 0, 16, 1));
        var raster = new RasterMetadata(16, 1, java.util.List.of("NIR"), -1e10, selected.epsg(),
                selected.west(), selected.south(), selected.east(), selected.north());
        assertThat(raster.north()).isEqualTo(-4244385);
        assertThat(raster.metres()).isEqualTo(30);
        assertThatIllegalArgumentException().isThrownBy(() -> new RasterMetadata(16, 1,
                raster.bandNames(), -1e10, 32735, 465315, -4244415, 465795, -4244385));
    }

    @Test
    void enclosingSclGridIsMinimalAndPreservesEverySelectedCentre() {
        var random = new Random(35);
        var scl = new RasterGrid(32635, tile.west(), tile.north(), 20, 5490, 5490);
        for (int i = 0; i < 1000; i++) {
            int west = tile.west() + random.nextInt(100000);
            int north = tile.north() - random.nextInt(100000);
            var region = new ProductRegion(32635, west, north - random.nextInt(10, 5121),
                    west + random.nextInt(10, 5121), north);
            var grid = region.resolve(tile);
            var cover = ProductRegion.cover(tile, grid);
            var enclosing = scl.windowFor(cover);
            assertThat(enclosing.width() * 2 - grid.width()).isBetween(0, 2);
            assertThat(enclosing.height() * 2 - grid.height()).isBetween(0, 2);
            var crop = cover.windowFor(grid);
            assertThat(crop.column()).isBetween(0, 1);
            assertThat(crop.row()).isBetween(0, 1);
            assertThat(grid.west() + 5 - west).isBetween(0, 9);
            assertThat(region.east() - (grid.east() - 5)).isBetween(0, 9);
            assertThat(north - (grid.north() - 5)).isBetween(0, 9);
            assertThat(grid.south() + 5 - region.south()).isBetween(0, 9);
        }
    }
}
