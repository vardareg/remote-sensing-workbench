package tr.edu.iyte.gradplatform.artifact;

import java.util.Random;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class PixelPolygonTest {
    private final RasterGrid tile = new RasterGrid(32635, 0, 1000, 10, 100, 100);

    @Test
    void scalarSurvivesJsonWithAnExactReadWindow() {
        var shape = new ProductRegion(32635, 0, 0, 400, 300, null,
                "0 0,400 0,400 100,200 100,200 300,0 300");
        var mapper = JsonMapper.builder().build();
        assertThat(mapper.readValue(mapper.writeValueAsString(shape), ProductRegion.class)).isEqualTo(shape);
        var grid = ProductRegion.from(shape.parameters()).resolve(tile);
        assertThat(grid.cells()).isEqualTo(1200);
        assertThat(new PixelPolygon(shape.polygon()).count(grid)).isEqualTo(800);
        assertThat(new ProductRegion(32635, 0, 0, 400, 300).parameters()).hasSize(5);
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ProductRegion(32635, 0, 0, 410, 300, false, shape.polygon()).resolve(tile));
    }

    @Test
    void refusesCrossingsRepeatedVerticesTouchesOverlapsAndEmptySelections() {
        for (String bad : new String[]{"", "0 0,10 10", "1.5 0,0 1,1 1", "0 0,0 2,2 2,0 0",
                "0 0,20 20,20 0,0 20", "0 0,20 0,10 0,0 20", "1 1,2 2,3 3",
                "0 0,20 0,20 20,10 0,0 20", "0 0,".repeat(129)}) {
            assertThatIllegalArgumentException().as(bad).isThrownBy(() -> new PixelPolygon(bad));
        }
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ProductRegion(32635, 0, 0, 6, 6, null, "0 0,6 0,0 6").resolve(tile)).withMessageContaining("centre");
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ProductRegion(32635, 0, 0, 1000, 1000, true, "0 0,1000 0,0 1000").resolve(tile));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ProductRegion(32635, 1000, 0, 1010, 10, null, "1000 0,1010 0,1000 10").resolve(tile))
                .withMessageContaining("does not intersect");
    }

    @Test
    void closedBoundaryMatchesTriangleInequalityAcrossWindowsAndSpacings() {
        var random = new Random(35);
        for (int spacing : new int[]{10, 20, 30}) {
            for (int i = 0; i < 100; i++) {
                int start = random.nextInt(-10, 40);
                int end = start + random.nextInt(1, 500);
                String a = start + " " + start, b = end + " " + start, c = start + " " + end;
                var polygon = new PixelPolygon(i % 2 == 0 ? String.join(",", a, b, c) : String.join(",", b, a, c));
                for (int row = 0; row < 50; row++) {
                    var selected = polygon.row(0, 500, spacing, 50, row);
                    int y = 500 - spacing * row - spacing / 2;
                    for (int col = 0; col < 50; col++) {
                        int x = spacing * col + spacing / 2;
                        boolean expected = x >= start && y >= start && x + y <= start + end;
                        if (selected.get(col) != expected) fail("Wrong cell (%s, %s) in %s %s %s", x, y, a, b, c);
                    }
                }
            }
        }
    }

    @Test
    void includesHorizontalShelfAndVertexAtCellCentre() {
        var ring = new PixelPolygon("5 5,35 5,35 15,15 15,15 35,5 35");
        assertThat(ring.count(new RasterGrid(32635, 0, 40, 10, 4, 4))).isEqualTo(12);
        var peak = new PixelPolygon("0 0,30 0,15 35");
        assertThat(peak.row(0, 40, 10, 4, 0).stream().toArray()).containsExactly(1);
    }
}
