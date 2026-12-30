package tr.edu.iyte.gradplatform.plugin.analysis;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;

class IndexPrecisionTest {
    private static final double MISSING = -1e10;
    private static final Map<String, String> CURRENT = Map.of("calculationPolicy", "SATELLITE_FLOAT64");
    private static final Map<String, Object> NDVI = Map.of("operation", "NDVI");
    private static final BandMathTool MATH = new BandMathTool();
    private static final ThresholdAreaTool AREA = new ThresholdAreaTool(new JsonMapper());

    private static final class Raster implements ArtifactAccess {
        RasterMetadata grid;
        byte[] bytes;
        Map<String, String> binding;
        final Map<String, String> facts = new HashMap<>();

        Raster(int width, boolean green, String divisor) throws IOException {
            grid = new RasterMetadata(width, 1, green ? List.of("red", "NIR", "green") : List.of("red", "NIR"),
                    MISSING, 32635, 467320, 4242410, 467320 + width * 10, 4242420);
            facts.putAll(Map.of("origin", "UPLOADED_PRODUCT", "B08.sha3", "test", "B04.sha3", "test",
                    "area.epsg", "32635", "area.west", "467320", "area.east", Integer.toString((int) grid.east()),
                    "area.south", "4242410", "area.north", "4242420", "area.fullScene", "false"));
            if (green) facts.put("B03.sha3", "test");
            if (divisor != null) facts.put("reflectanceDivisor", divisor);
            var out = new ByteArrayOutputStream();
            out.write(WindowTiff.header(grid));
            var row = WindowTiff.row(grid);
            // Signed numerators after a -1000 DN offset. Last pair has a nonzero near-cancelled sum.
            double[][] samples = {{.0311, -.0300}, {.1, .1}, {.1, -.1}, {MISSING, .2}, {.0301, -.03}};
            for (int i = 0; i < width; i++) {
                var pair = samples[i % samples.length];
                row.putDouble(pair[0]).putDouble(pair[1]);
                if (green) row.putDouble(.2);
            }
            out.write(row.array());
            bytes = out.toByteArray();
        }

        DataReference reference(DataType type, Map<String, String> tags) {
            return new DataReference(ArtifactId.generate(), type, "image/tiff", bytes.length, "SHA-256", "test", tags);
        }

        DataReference prepared() { return reference(PREPARED_RASTER, facts); }
        public Map<String, String> provenance() { return binding; }
        public RasterMetadata inputRasterMetadata(String port) { return grid; }
        public InputStream openInput(String port) { return new ByteArrayInputStream(bytes); }

        public DataReference publish(String port, String type, Map<String, String> tags, ContentWriter writer) {
            throw new AssertionError("Missing raster metadata");
        }

        public DataReference publish(String port, String type, Map<String, String> tags, RasterMetadata raster,
                                     ContentWriter writer) throws IOException {
            var out = new ByteArrayOutputStream();
            writer.writeTo(out);
            bytes = out.toByteArray();
            grid = raster;
            return reference(DERIVED_RASTER, tags);
        }

        DataReference calculate(Map<String, String> provenance) throws IOException {
            binding = provenance;
            return new PluginInvoker(new TypeCompatibilityService()).invoke(UUID.randomUUID(), MATH,
                    Map.of("raster", prepared()), NDVI, this, ignored -> {}).get("result");
        }
    }

    @Test
    void smallLargeGreenAndThresholdWindowsRespectNativeToleranceAndMasks() throws IOException {
        for (int width : List.of(5, 512, 513)) {
            for (boolean green : List.of(false, true)) {
                for (boolean report : List.of(false, true)) {
                    var input = new Raster(width, green, "10000");
                    var plan = MATH.preflight(List.of(input.prepared()), NDVI, Set.of(),
                            report ? Set.of(THRESHOLD_REPORT) : Set.of());
                    var result = input.calculate(report ? plan : CURRENT);
                    assertThat(result.metadata()).containsEntry("sampleType", "float64");
                    assertThat(input.grid.noData()).isEqualTo(MISSING);
                    var stream = input.openInput("result");
                    WindowTiff.checkHeader(stream, input.grid);
                    var row = WindowTiff.row(input.grid);
                    WindowTiff.read(stream, row);
                    for (int x = 0; x < width; x++) {
                        double sample = row.getDouble();
                        switch (x % 5) {
                            case 0 -> assertThat(sample).isCloseTo(-611d / 11, within(1e-6));
                            case 1 -> assertThat(sample).isZero();
                            case 2, 3 -> assertThat(sample).isEqualTo(MISSING);
                            case 4 -> assertThat(sample).isCloseTo(-601, within(1e-12));
                        }
                    }
                }
            }
        }
    }

    @Test
    void legacyPreparedRasterWithoutCalibrationStillProducesUnlabelledFloat64() throws IOException {
        var input = new Raster(5, false, null);
        var ref = input.calculate(CURRENT);
        assertThat(ref.metadata()).containsEntry("sampleType", "float64").doesNotContainKey("precision");
        assertThatIllegalArgumentException().isThrownBy(() -> AREA.preflight(List.of(ref), Map.of()));
    }

    @Test
    void directPreparedThresholdRequiresPositiveCalibrationAndCompleteSelection() throws IOException {
        for (String divisor : new String[]{null, "0", "-1", "unknown"}) {
            var input = new Raster(5, false, divisor);
            assertThatIllegalArgumentException().isThrownBy(() -> AREA.preflight(List.of(input.prepared()), Map.of()))
                    .withMessageContaining("calibration");
        }
        var input = new Raster(5, false, "10000");
        assertThat(AREA.preflight(List.of(input.prepared()), Map.of())).containsEntry("comparison", "GT");
        input.facts.remove("area.north");
        assertThatIllegalArgumentException().isThrownBy(() -> AREA.preflight(List.of(input.prepared()), Map.of()))
                .withMessageContaining("area");
    }

    @Test
    void datedInterpolationAndItsReboundIndexKeepTheirProvenance() throws IOException {
        var input = new Raster(5, false, "0");
        var dates = new AcquisitionPair(LocalDate.of(2025, 5, 26), LocalDate.of(2025, 6, 15),
                "May", "June", "after", "after - before");
        var index = input.calculate(dates.facts());
        assertThat(index.metadata()).containsEntry("precision", "aligned-ratio-v1");
        assertThat(AREA.preflight(List.of(index), Map.of())).containsEntry("comparison", "GT");
        var area = ThresholdArea.scan(input.openInput("result"), input.grid, null, 0);
        assertThat(area.validCells()).isEqualTo(3);
        assertThat(area.invalidCells()).isEqualTo(2);
    }
}
