package tr.edu.iyte.gradplatform.artifact;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class ProjectedOverlapTest {
    @Autowired ProjectedOverlap overlap;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void intersectsAdjacentZonesBeforeTestingTheRing() {
        // Mirror UTM zones either side of 30 degrees east, near 38 degrees north.
        var a = new RasterGrid(32635, 760000, 4212000, 10, 800, 800);
        var b = new RasterGrid(32636, 236000, 4212000, 10, 800, 800);
        var area = new ProductRegion(32635, 760000, 4204000, 768000, 4212000, true);
        var common = overlap.resolve(a, b, area);
        assertThat(common.grid().epsg()).isEqualTo(32635);
        assertThat(common.grid().width()).isPositive().isLessThan(a.width());
        var mask = new CellSelection(null, common.rows());
        var grid = common.grid();
        // Independent inverse projection of the reference centres. Check all rows, including the clipped edges.
        var expected = jdbc.query("""
                SELECT y, min(x), max(x), count(*) FROM generate_series(760005,767995,10) x
                    CROSS JOIN generate_series(4204005,4211995,10) y
                WHERE ST_Covers(ST_MakeEnvelope(236000,4204000,244000,4212000,32636),
                    ST_Transform(ST_Point(x,y,32635),32636))
                GROUP BY y ORDER BY y DESC
                """, (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)});
        assertThat(expected).hasSize(grid.height());
        for (int y = 0; y < expected.size(); y++) {
            var row = mask.row(grid.west(), grid.north(), grid.spacing(), grid.width(), y);
            var cells = expected.get(y);
            assertThat(grid.north() - 5 - y * 10).isEqualTo(cells[0]);
            assertThat(grid.west() + 5 + row.nextSetBit(0) * 10).isEqualTo(cells[1]);
            assertThat(grid.west() - 5 + row.length() * 10).isEqualTo(cells[2]);
            assertThat(row.cardinality()).isEqualTo(cells[3]);
        }
        var west = new ProductRegion(32635, 760000, 4204000, 761000, 4205000);
        assertThatIllegalArgumentException().isThrownBy(() -> overlap.resolve(a, b, west))
                .withMessageContaining("overlapping");
    }
}
