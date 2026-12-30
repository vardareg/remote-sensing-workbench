package tr.edu.iyte.gradplatform.plugin.compliance;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

class SpectralProfileToolComplianceTest extends PluginCompliance {
    @Autowired JsonMapper json;

    @Override
    Contract contract() {
        return new Contract(new PluginId("spectral-profile"), new PluginVersion("1.0.0"),
                PluginCategory.ANALYSIS_TOOL, List.of(
                        new PortDefinition("raster", INPUT, DataType.PREPARED_RASTER, true),
                        new PortDefinition("result", OUTPUT, DataType.SPECTRAL_PROFILE, true)),
                Set.of(), new ParameterSchema(Map.of(
                        "longitude", new ParameterDefinition(ParameterType.NUMBER, true, null, Set.of(), -180.0, 180.0),
                        "latitude", new ParameterDefinition(ParameterType.NUMBER, true, null, Set.of(), -90.0, 90.0))));
    }

    private Call at(DataReference raster, double longitude, double latitude) {
        return new Call(Map.of("raster", raster), Map.of("longitude", longitude, "latitude", latitude));
    }

    @Override
    Call fixture(boolean variant) throws IOException {
        return variant ? at(preparedRaster("lightweight-engine", fixtureBytes()), 26.625, 38.32)
                : at(preparedRaster("mock-engine", fixtureBytes()), 26.605, 38.34);
    }

    @Override
    void verifyResult(Call call, Map<String, DataReference> outputs) throws IOException {
        var profile = read(call, outputs.get("result"));
        if (call.parameters().get("longitude").equals(26.625)) {
            assertPixel(profile, 2, 1, 1006 / 65536.0, 2006 / 65536.0, 3006 / 65536.0);
        } else {
            assertPixel(profile, 0, 0, 1000.0, 2000.0, 3000.0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mock-engine", "lightweight-engine"})
    void samplesInteriorGridLinesAndOuterPixelsWithoutInterpolation(String engine) throws IOException {
        var ref = preparedRaster(engine, fixtureBytes());
        double scale = engine.equals("mock-engine") ? 1 : 1.0 / 65536;
        assertPixel(sample(ref, 26.625, 38.32), 2, 1, 1006 * scale, 2006 * scale, 3006 * scale);
        assertPixel(sample(ref, 26.60, 38.35), 0, 0, 1000 * scale, 2000 * scale, 3000 * scale);
        assertPixel(sample(ref, 26.62, 38.33), 2, 1, 1006 * scale, 2006 * scale, 3006 * scale);
        assertPixel(sample(ref, Math.nextDown(26.62), Math.nextUp(38.33)), 1, 0,
                1001 * scale, 2001 * scale, 3001 * scale);
        assertPixel(sample(ref, Math.nextDown(26.64), 38.35), 3, 0, 1003 * scale, 2003 * scale, 3003 * scale);
        assertPixel(sample(ref, 26.60, Math.nextUp(38.29)), 0, 2, 1008 * scale, 2008 * scale, 3008 * scale);
        assertPixel(sample(ref, 26.635, 38.30), 3, 2, null, null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mock-engine", "lightweight-engine"})
    void decimalPixelScalesKeepGridLinesAndExclusiveEdgesStable(String engine) throws IOException {
        var bytes = fixtureBytes();
        // The pinned TIFF's ModelPixelScale and ModelTiepoint give a 4 by 3 grid.
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putDouble(492, 0.05).putDouble(500, 0.1);
        buffer.putDouble(540, 0.1).putDouble(548, 0.4);
        var ref = preparedRaster(engine, bytes);
        var grid = artifacts.metadata(ref).raster();
        assertEquals(0.3, grid.east());
        assertEquals(0.1, grid.south());
        // Simulate a previously catalogued footprint computed in binary floating point.
        jdbc.update("UPDATE artifact SET footprint = ST_MakeEnvelope(?, ?, ?, ?, 4326) WHERE artifact_id = ?",
                0.1, 0.4 - 3 * 0.1, 0.1 + 4 * 0.05, 0.4, ref.artifactId().value());
        double scale = engine.equals("mock-engine") ? 1 : 1.0 / 65536;
        assertAll(
                () -> assertPixel(sample(ref, 0.15, 0.3), 1, 1, 1005 * scale, 2005 * scale, 3005 * scale),
                () -> assertPixel(sample(ref, Math.nextDown(0.15), Math.nextUp(0.3)), 0, 0,
                        1000 * scale, 2000 * scale, 3000 * scale),
                () -> assertThrows(IllegalArgumentException.class, () -> sample(ref, 0.3, 0.2)),
                () -> assertThrows(IllegalArgumentException.class, () -> sample(ref, 0.2, 0.1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mock-engine", "lightweight-engine"})
    void keepsValidZeroAndOtherBandsWhenOneSampleIsNoData(String engine) throws IOException {
        var bytes = fixtureBytes();
        // First pixel of the little-endian M2 fixture.
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putShort(658, (short) 0).putShort(660, (short) 65535);
        var ref = preparedRaster(engine, bytes);
        assertPixel(sample(ref, 26.605, 38.34), 0, 0, 0.0, null,
                engine.equals("mock-engine") ? 3000.0 : 3000 / 65536.0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mock-engine", "lightweight-engine"})
    void rejectsOutsideCoordinatesWithoutClampingOrPublishing(String engine) throws IOException {
        var ref = preparedRaster(engine, fixtureBytes());
        int before = jdbc.queryForObject("SELECT count(*) FROM artifact", Integer.class);
        for (var call : List.of(at(ref, Math.nextDown(26.60), 38.32), at(ref, 26.64, 38.32),
                at(ref, 26.62, Math.nextUp(38.35)), at(ref, 26.62, 38.29), at(ref, 38.32, 26.625))) {
            var error = assertThrows(IllegalArgumentException.class, () -> invoke(plugin(), call, null));
            assertEquals("Coordinate outside prepared raster", error.getMessage());
        }
        assertEquals(before, jdbc.queryForObject("SELECT count(*) FROM artifact", Integer.class));
    }

    @Test
    void requiresBothNumericCoordinatesWithinWgs84Ranges() {
        var schema = plugin().descriptor().parameterSchema();
        assertEquals(Set.of("longitude", "latitude"), schema.validationErrors(Map.of()).keySet());
        for (var invalid : List.of(Map.of("longitude", 181, "latitude", 0),
                Map.of("longitude", 0, "latitude", -91), Map.of("longitude", "26.6", "latitude", 38.3),
                Map.of("longitude", Double.NaN, "latitude", 0))) {
            assertThrows(IllegalArgumentException.class, () -> schema.resolve(invalid));
        }
    }

    private JsonNode sample(DataReference ref, double longitude, double latitude) throws IOException {
        var call = at(ref, longitude, latitude);
        return read(call, invoke(plugin(), call, null).get("result"));
    }

    private JsonNode read(Call call, DataReference result) throws IOException {
        assertEquals(DataType.SPECTRAL_PROFILE, result.type());
        assertEquals("application/json", result.mediaType());
        try (var input = artifacts.open(result, DataType.SPECTRAL_PROFILE)) {
            var profile = json.readTree(input);
            var id = call.inputs().get("raster").artifactId().value().toString();
            assertEquals(id, profile.get("preparedRasterId").asString());
            assertEquals(json.valueToTree(call.parameters()), profile.get("coordinate"));
            return profile;
        }
    }

    private void assertPixel(JsonNode profile, int column, int row, Double green, Double red, Double nir) {
        assertEquals(column, profile.at("/pixel/column").asInt());
        assertEquals(row, profile.at("/pixel/row").asInt());
        var bands = profile.get("bands");
        assertEquals(3, bands.size());
        var expected = new Double[]{green, red, nir};
        for (int i = 0; i < 3; i++) {
            assertEquals(List.of("green", "red", "NIR").get(i), bands.get(i).get("name").asString());
            var value = bands.get(i).get("value");
            if (expected[i] == null) {
                assertTrue(value.isNull());
            } else {
                assertTrue(value.isNumber());
                assertEquals(expected[i], value.asDouble());
            }
        }
    }
}
