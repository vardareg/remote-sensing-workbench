package tr.edu.iyte.gradplatform.plugin.compliance;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.junit.jupiter.api.Assertions.*;

class ThresholdAreaToolComplianceTest extends PluginCompliance {
    @Autowired JsonMapper json;
    @Autowired ResultService results;

    @Override
    Contract contract() {
        return new Contract(new PluginId("threshold-area"), new PluginVersion("1.0.0"),
                PluginCategory.ANALYSIS_TOOL, List.of(
                        new PortDefinition("index", PortDirection.INPUT, DataType.DERIVED_RASTER, true),
                        new PortDefinition("report", PortDirection.OUTPUT, DataType.THRESHOLD_REPORT, true)),
                Set.of(), new ParameterSchema(Map.of("threshold", new ParameterDefinition(
                        ParameterType.NUMBER, true, null, Set.of(), null, null))));
    }

    @Override
    Call fixture(boolean masked) throws IOException {
        var grid = new RasterMetadata(3, 1, List.of("NDVI"), -1e10, 32635, 468000, 4240000, 468030, 4240010);
        var facts = Map.of("origin", "UPLOADED_PRODUCT", "precision", "calibrated-ratio-v1",
                "sampleType", "float64", "operation", "NDVI", "area.epsg", "32635",
                "area.west", "468001", "area.east", "468029", "area.north", "4240009", "area.south", "4240001");
        var ref = recordFixture(artifacts.publish(DataType.DERIVED_RASTER, "image/tiff", facts, grid, out -> {
            out.write(WindowTiff.header(grid));
            var line = WindowTiff.row(grid);
            for (double value : new double[]{.3, Math.nextUp(.3), -1e10}) {
                line.putDouble(masked ? -1e10 : value);
            }
            out.write(line.array());
        }));
        return new Call(Map.of("index", ref), Map.of("threshold", masked ? 0.0 : .3));
    }

    @Override
    void verifyResult(Call call, Map<String, DataReference> outputs) throws IOException {
        var report = outputs.get("report");
        var source = call.inputs().get("index");
        var data = json.readTree(results.thresholdReport(report.artifactId()));
        assertEquals(1, data.get("schemaVersion").asInt());
        assertEquals("GT", data.get("comparison").asString());
        assertEquals(report.metadata().get("jobId"), data.get("jobId").asString());
        assertEquals(source.artifactId().value().toString(), data.get("sourceArtifactId").asString());
        assertEquals("NDVI", data.get("index").asString());
        assertEquals(100, data.get("cellAreaM2").asInt());
        assertEquals(468001, data.get("selection").get("west").asInt());
        assertEquals(468000, data.get("grid").get("west").asInt());
        var area = data.get("area");
        if ((double) call.parameters().get("threshold") == 0) {
            assertTrue(area.get("percentOfValid").isNull());
            assertEquals("NO_VALID_CELLS", data.get("undefinedReason").asString());
        } else {
            assertEquals(2, area.get("validCells").asInt());
            assertEquals(1, area.get("aboveCells").asInt());
            assertEquals(50, area.get("percentOfValid").asDouble());
            assertTrue(data.get("undefinedReason").isNull());
        }
        assertThrows(ArtifactAccessException.class, () -> results.thresholdReport(source.artifactId()));
        assertThrows(ArtifactAccessException.class, () -> results.profile(report.artifactId()));
    }

    @Test
    void excludesTheGeographicFixtureBeforeAdmissionAndRequiresAFiniteThreshold() throws IOException {
        var check = (InputPreflight) plugin();
        assertThrows(IllegalArgumentException.class, () -> check.preflight(List.of(upload(false)), Map.of()));
        var schema = contract().schema();
        assertThrows(IllegalArgumentException.class, () -> schema.resolve(Map.of()));
        for (Object value : List.of("0.30", Double.NaN, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException.class, () -> schema.resolve(Map.of("threshold", value)));
        }
    }
}
