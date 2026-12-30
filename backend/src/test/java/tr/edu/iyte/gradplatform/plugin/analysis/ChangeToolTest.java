package tr.edu.iyte.gradplatform.plugin.analysis;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.*;

class ChangeToolTest {
    private static final double NONE = -1e10;
    private static final AcquisitionPair DATES = new AcquisitionPair(LocalDate.of(2025, 5, 26),
            LocalDate.of(2025, 6, 15), "first", "second", "difference", "before - after");

    private static DataReference reference(Map<String, String> facts) {
        return new DataReference(ArtifactId.generate(), DataType.DERIVED_RASTER, "image/tiff",
                2096, "SHA-256", "test", facts);
    }

    private static class Rows implements ArtifactAccess {
        final ByteArrayOutputStream file = new ByteArrayOutputStream();
        RasterMetadata grid;

        public Map<String, String> provenance() {
            return DATES.facts();
        }

        public RasterMetadata inputRasterMetadata(String port) {
            return new RasterMetadata(3, 2, List.of("NBR"), NONE, 32635, 400000, 4200000, 400060, 4200040,
                    DATES.as(port));
        }

        public InputStream openInput(String port) throws IOException {
            var bytes = new ByteArrayOutputStream();
            var raster = inputRasterMetadata(port);
            bytes.write(WindowTiff.header(raster));
            var line = WindowTiff.row(raster);
            double[] samples = port.equals("before") ? new double[]{.62, 0, NONE, .7, .125, NONE}
                    : new double[]{.18, 0, .2, NONE, .5, NONE};
            for (int i = 0; i < samples.length; i += 3) {
                line.clear().putDouble(samples[i]).putDouble(samples[i + 1]).putDouble(samples[i + 2]);
                bytes.write(line.array());
            }
            return new ByteArrayInputStream(bytes.toByteArray());
        }

        public DataReference publish(String port, String type, Map<String, String> facts, ContentWriter writer) {
            throw new AssertionError("Missing raster grid");
        }

        public DataReference publish(String port, String type, Map<String, String> facts, RasterMetadata raster,
                                     ContentWriter writer) throws IOException {
            assertThat(port).isEqualTo("difference");
            grid = raster;
            writer.writeTo(file);
            return reference(facts);
        }
    }

    private static DataReference invoke(Rows rows) throws IOException {
        var inputs = Map.of("after", reference(Map.of()), "before", reference(Map.of()));
        return new PluginInvoker(new TypeCompatibilityService()).invoke(
                new ChangeTool(), inputs, Map.of(), rows, ignored -> {}).get("difference");
    }

    @Test
    void publishesAnIndependentDatedTiffAndCountsOnlyJointSupport() throws IOException {
        var rows = new Rows();
        var result = invoke(rows);
        assertThat(result.metadata()).containsEntry("jointValid", "3").containsEntry("operation", "dNBR")
                .containsEntry("order", "before - after").containsKeys("beforeArtifact", "afterArtifact");
        assertThat(rows.grid.dates()).isEqualTo(DATES);
        var bytes = rows.file.toByteArray();
        assertThat(new String(bytes, StandardCharsets.ISO_8859_1))
                .contains("BEFORE_DATE\">2025-05-26", "AFTER_DATE\">2025-06-15", "SUBTRACTION\">before - after");
        var stream = new ByteArrayInputStream(bytes);
        WindowTiff.checkHeader(stream, rows.grid);
        var line = WindowTiff.row(rows.grid);
        WindowTiff.read(stream, line);
        assertThat(line.getDouble()).isCloseTo(.44, within(2e-6));
        assertThat(line.getDouble()).isZero();
        assertThat(line.getDouble()).isEqualTo(NONE);
        WindowTiff.read(stream, line);
        assertThat(line.getDouble()).isEqualTo(NONE);
        assertThat(line.getDouble()).isEqualTo(-.375);
        assertThat(line.getDouble()).isEqualTo(NONE);
        var area = ThresholdArea.scan(new ByteArrayInputStream(bytes), rows.grid, null, 0);
        assertThat(area.validCells()).isEqualTo(3);
        assertThat(area.aboveCells()).isOne();
        assertThat(area.aboveHectares()).isEqualTo(.04);
        assertThat(area.percentOfValid()).isEqualTo(100d / 3);
    }

    @Test
    void refusesSwappedRolesBeforeWritingAnyRows() {
        var rows = new Rows() {
            public RasterMetadata inputRasterMetadata(String port) {
                return super.inputRasterMetadata(port.equals("before") ? "after" : "before");
            }
        };
        assertThatIllegalArgumentException().isThrownBy(() -> invoke(rows)).withMessageContaining("chronological");
        assertThat(rows.file.size()).isZero();
    }
}
