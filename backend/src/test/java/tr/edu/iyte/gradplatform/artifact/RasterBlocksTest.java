package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.*;

class RasterBlocksTest {
    @TempDir Path root;

    @ParameterizedTest
    @CsvSource({"1,1,1", "513,511,512", "512,512,512", "600,600,512", "600,600,127", "37,19,3"})
    void coversEveryCellExactlyOnceAndPreservesUnsignedSamples(int width, int height, int edge) throws IOException {
        var random = new Random(117);
        int cells = width * height;
        var source = new byte[4 * cells];
        random.nextBytes(source);
        source[0] = source[1] = -1;
        var oracle = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        Files.write(root.resolve("A.bin"), java.util.Arrays.copyOfRange(source, 0, 2 * cells));
        Files.write(root.resolve("B.bin"), java.util.Arrays.copyOfRange(source, 2 * cells, 4 * cells));
        var seen = new BitSet(cells);
        var grid = new RasterGrid(32635, 0, 10000, 10, width, height);
        RasterBlocks.stack(root, grid, List.of("A", "B"), edge, (x, y, w, h, bands) -> {
            assertThat(w).isBetween(1, edge);
            assertThat(h).isBetween(1, edge);
            assertThat(bands).hasSize(2);
            for (var band : bands) {
                assertThat(band.remaining()).isEqualTo(w * h);
                assertThat(band.isReadOnly()).isTrue();
            }
            for (int i = 0; i < w * h; i++) {
                int cell = (y + i / w) * width + x + i % w;
                if (seen.get(cell) || bands.get(0).get(i) != oracle.get(cell)
                        || bands.get(1).get(i) != oracle.get(cells + cell)) {
                    fail("Duplicate or incorrect cell " + cell);
                }
                seen.set(cell);
            }
        });
        assertThat(seen.cardinality()).isEqualTo(cells);
        assertThat(Files.readAllBytes(root.resolve("stack.bin"))).isEqualTo(source);
    }

    @Test
    void rejectsIncompleteInputOversizeBlocksAndMisalignedOrOutOfBoundsGrids() throws IOException {
        Files.write(root.resolve("A.bin"), new byte[3]);
        var grid = new RasterGrid(32635, 0, 100, 20, 2, 1);
        RasterBlocks.Visitor never = (x, y, w, h, bands) -> fail("Visited invalid input");
        assertThatIllegalArgumentException().isThrownBy(() -> RasterBlocks.stack(root, grid, List.of("A"), 513, never));
        assertThatIOException().isThrownBy(() -> RasterBlocks.stack(root, grid, List.of("A"), 512, never));
        assertThat(grid.windowFor(new RasterGrid(32635, 20, 100, 10, 2, 2)))
                .isEqualTo(new RasterGrid.Window(1, 0, 1, 1));
        for (var target : List.of(new RasterGrid(32635, 10, 100, 10, 2, 2),
                new RasterGrid(32635, 20, 100, 10, 4, 2), new RasterGrid(32635, 0, 100, 10, 1, 2),
                new RasterGrid(32634, 20, 100, 10, 2, 2))) {
            assertThatIllegalArgumentException().isThrownBy(() -> grid.windowFor(target));
        }
    }
}
