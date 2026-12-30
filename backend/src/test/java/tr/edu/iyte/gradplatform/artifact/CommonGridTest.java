package tr.edu.iyte.gradplatform.artifact;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class CommonGridTest {
    private static final RasterGrid L8 = new RasterGrid(32635, 353985, 4423815, 30, 7751, 7871);
    private static final RasterGrid L9 = new RasterGrid(32635, 352485, 4423815, 30, 7751, 7871);

    @Test
    void matchesUrlaByPositionWithoutResampling() {
        var area = new ProductRegion(32635, 465320, 4238420, 471320, 4244420);
        var target = CommonGrid.resolve(L8, L9, area);
        assertThat(L8.windowFor(target)).isEqualTo(new RasterGrid.Window(3711, 5980, 200, 200));
        assertThat(L9.windowFor(target)).isEqualTo(new RasterGrid.Window(3761, 5980, 200, 200));
        var scene = new ProductRegion(32635, L8.west(), L8.south(), L8.east(), L8.north(), true);
        assertThat(CommonGrid.resolve(L8, L9, scene).width()).isEqualTo(7701);
    }

    @Test
    void clipsToCommonCentresAndDistinguishesDisjointGrids() {
        var tile = new RasterGrid(32635, 400000, 4200000, 10, 10, 10);
        var area = new ProductRegion(32635, 400005, 4199955, 400085, 4199995);
        var shifted = new RasterGrid(32635, 400015, 4200000, 10, 10, 10);
        assertThat(CommonGrid.resolve(tile, shifted, area))
                .isEqualTo(new RasterGrid(32635, 400010, 4200000, 10, 8, 5));
        assertThatThrownBy(() -> CommonGrid.resolve(tile, new RasterGrid(32635, 410000, 4200000, 10, 10, 10), area))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("overlap");
    }
}
