package tr.edu.iyte.gradplatform.artifact;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.analysis.BandMathTool;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class SatelliteBandsTest {
    @Test
    void picksOnlyRequestedSwirAndRejectsAMixedSentinelGrid() {
        assertThat(SatelliteBands.select(1, Set.of("NIR", "SWIR2")).roles())
                .containsExactly("B8A", "B12", "SCL");
        assertThat(SatelliteBands.select(1, Set.of("NIR", "SWIR1")).prepared())
                .containsExactly("NIR8A", "SWIR1");
        assertThatIllegalArgumentException().isThrownBy(() -> SatelliteBands.select(1, Set.of("red", "SWIR2")))
                .withMessageContaining("separate readers");
        assertThat(SatelliteBands.select(2, Set.of("NIR", "SWIR1")).roles())
                .containsExactly("SR_B5", "QA_PIXEL", "QA_RADSAT", "SR_B6");
        assertThat(SatelliteBands.select(2, Set.of("NIR", "red", "green", "SWIR1", "SWIR2")).prepared())
                .containsExactly("red", "NIR", "green", "SWIR1", "SWIR2");
    }

    @Test
    void catalogueEligibilityUsesDeclaredBandsAndTheNativeGrid() {
        var fine = new ProductMetadata.Grid(10, 32635, List.of(0, 10, 0, 20, 0, -10), 2, 2, 0,
                List.of("B03", "B04", "B08").stream().map(code ->
                        new ProductMetadata.Band(code, "BOA", "DN", 0, 10000, 8, "verified")).toList());
        var coarse = new ProductMetadata.Grid(20, 32635, List.of(0, 20, 0, 20, 0, -20), 1, 1, 0,
                List.of("B8A", "B12", "SCL").stream().map(code ->
                        new ProductMetadata.Band(code, "BOA", "DN", 0, 10000, 2, "verified")).toList());
        var product = new ProductMetadata(1, "S2", "fixture", "test", java.time.Instant.EPOCH,
                java.time.Instant.EPOCH, "test", "B04", Map.of(), List.of(fine, coarse), Map.of());
        assertThat(SatelliteBands.unavailable(product, List.of("green", "red"))).isNull();
        assertThat(SatelliteBands.unavailable(product, List.of("NIR", "SWIR2"))).isNull();
        assertThat(SatelliteBands.unavailable(product, List.of("NIR", "SWIR1"))).isEqualTo("Missing B11 at 20 m");
        assertThat(SatelliteBands.unavailable(product, List.of("green", "SWIR2"))).contains("separate readers");
        assertThat(SatelliteBands.unavailable(product, List.of("blue"))).isEqualTo("Missing band: blue");
    }

    @Test
    void everyNonEmptySubsetRoundTripsThroughBindingAndNativeTiff() {
        var options = List.of("red", "green", "SWIR1", "SWIR2");
        for (int mask = 1; mask < 16; mask++) {
            var selected = new java.util.HashSet<String>();
            for (int i = 0; i < 4; i++) if ((mask & (1 << i)) != 0) selected.add(options.get(i));
            for (int version : List.of(1, 2)) {
                if (version == 1 && (mask & 3) != 0 && (mask & 12) != 0) continue;
                var plan = SatelliteBands.select(version, selected);
                var facts = new HashMap<String, String>();
                for (var code : plan.roles()) facts.put(code + (version == 1 ? ".sha3" : ".sha512"), "verified");
                assertThat(SatelliteBands.select(version, SatelliteBands.required(facts))).isEqualTo(plan);
                var grid = new RasterMetadata(1, 1, plan.roles(), version == 1 ? 0.0 : null, 32635,
                        0, 0, plan.metres(), plan.metres());
                assertThat(SatelliteBands.from(grid)).isEqualTo(plan);
                assertThat(WindowTiff.size(grid)).isEqualTo(2048 + plan.roles().size() * 2L);
            }
        }
    }

    @Test
    void everySaturationBitAffectsOnlyIndicesUsingThatBand() {
        var facts = Map.of("SR_B4.sha512", "4", "SR_B3.sha512", "3", "SR_B6.sha512", "6", "SR_B7.sha512", "7");
        var roles = SatelliteBands.select(2, SatelliteBands.required(facts)).roles();
        var grid = new RasterMetadata(1, 1, roles, null, 32635, 0, 0, 30, 30);
        var row = WindowTiff.row(grid);
        for (String code : roles) row.putShort((short) (code.equals("QA_PIXEL") ? 128 : 12000));
        for (var pair : Map.of("NDVI", 4, "NDWI", 3, "NDMI", 6, "NBR", 7).entrySet()) {
            var quality = new LandsatQuality(facts, pair.getKey());
            for (int flags = 0; flags < 128; flags++) {
                row.putShort(6, (short) flags);
                boolean saturated = (flags & 16) != 0 || (flags & (1 << (pair.getValue() - 1))) != 0;
                assertThat(quality.code(row, 0, true)).isEqualTo(saturated ? 7 : 10);
            }
            row.putShort(6, (short) 2048);
            assertThat(quality.code(row, 0, true)).isEqualTo(6);
            assertThat(quality.code(row, 0, false)).isEqualTo(11);
        }
    }

    @Test
    void narrowNirAndSwirUseTheirOwnOffsetsAndNativeScl() {
        var facts = Map.of("B8A.offset", "-900", "B11.offset", "-1200", "B12.offset", "-1000",
                "B11.sha3", "11", "B12.sha3", "12");
        var grid = new RasterMetadata(1, 1, List.of("B8A", "B11", "B12", "SCL"), 0.0, 32635, 0, 0, 20, 20);
        var row = WindowTiff.row(grid);
        row.putShort((short) 1000).putShort((short) 1100).putShort((short) 1100).putShort((short) 6);
        var moisture = new SentinelQuality(facts, "NDMI");
        var burn = new SentinelQuality(facts, "NBR");
        assertThat(moisture.code(row, 0, true)).isEqualTo(14);
        assertThat(burn.code(row, 0, true)).isEqualTo(6);
        row.putShort(4, (short) 0);
        assertThat(burn.code(row, 0, true)).isEqualTo(13);
        row.putShort(6, (short) 7);
        assertThat(moisture.code(row, 0, true)).isEqualTo(7);
        assertThat(burn.code(row, 0, false)).isEqualTo(12);
    }

    @Test
    void directRebindingChecksOnlyTheTwoOperandsOfTheRequestedIndex() {
        var tool = new BandMathTool();
        for (var type : List.of(DataType.SOURCE_RASTER, DataType.PREPARED_RASTER)) {
            // A shared Landsat NDWI + NBR run intentionally omitted red and SWIR1.
            var source = new DataReference(ArtifactId.generate(), type, "image/tiff", 100, "SHA-256", "test",
                    Map.of("origin", "UPLOADED_PRODUCT", "SR_B3.sha512", "3", "SR_B5.sha512", "5", "SR_B7.sha512", "7"));
            for (String op : List.of("NDWI", "NBR")) {
                assertThat(tool.preflight(List.of(source), Map.of("operation", op))).isEmpty();
            }
            for (String op : List.of("NDVI", "NDMI")) {
                assertThatIllegalArgumentException().isThrownBy(() ->
                        tool.preflight(List.of(source), Map.of("operation", op))).withMessageContaining(op);
            }
            var narrow = new DataReference(ArtifactId.generate(), type, "image/tiff", 100, "SHA-256", "test",
                    Map.of("origin", "UPLOADED_PRODUCT", "B8A.sha3", "8A", "B11.sha3", "11", "SCL.sha3", "SCL"));
            assertThat(tool.preflight(List.of(narrow), Map.of("operation", "NDMI"))).isEmpty();
            assertThatIllegalArgumentException().isThrownBy(() ->
                    tool.preflight(List.of(narrow), Map.of("operation", "NDVI"))).withMessageContaining("NDVI");
        }
    }

    @Test
    void checksCombinedStorageAndScratchAgainstAvailableSpaceIncludingTheReserve() {
        var adapter = mock(GdalAdapter.class);
        var windows = new SatelliteWindows(adapter, mock(GdalCli.class), JsonMapper.builder().build(),
                new ProductLimits(100, 100, 100, 30));
        org.mockito.Mockito.doThrow(new IllegalArgumentException("Insufficient disk space"))
                .when(adapter).checkSpace(231);
        windows.checkChangeSpace(110, 21);
        windows.checkChangeSpace(70, 15);
        assertThatIllegalArgumentException().isThrownBy(() -> windows.checkChangeSpace(180, 21))
                .withMessageContaining("Insufficient disk space");
        assertThatIllegalArgumentException().isThrownBy(() -> windows.checkChangeSpace(Long.MAX_VALUE - 40, 21))
                .withMessageContaining("disk budget");
    }

    @Test
    void rejectsOversizedPreparationBeforeStartingAnyReaderWork() {
        var json = JsonMapper.builder().build();
        var cli = mock(GdalCli.class);
        var adapter = mock(GdalAdapter.class);
        var windows = new SatelliteWindows(adapter, cli, json, new ProductLimits(100, 100, 100, 0));
        var roles = List.of("SR_B4", "SR_B5", "QA_PIXEL", "QA_RADSAT", "SR_B3", "SR_B6", "SR_B7");
        var bands = roles.stream().map(code -> new ProductMetadata.Band(code, "SR", "DN", null, null,
                100, null, "verified", .0000275, -.2)).toList();
        var grid = new ProductMetadata.Grid(30, 32635, List.of(0, 30, 0, 330000, 0, -30), 11000, 11000, 0, bands);
        var product = new ProductMetadata(2, "LC08_L2SR", "fixture", "test", java.time.Instant.EPOCH,
                java.time.Instant.EPOCH, "test", "SR_B4", Map.of(), List.of(grid), Map.of());
        var input = new DataReference(ArtifactId.generate(), DataType.UPLOADED_PRODUCT, "application/x-tar",
                100, "SHA-256", "test", Map.of("inspection", json.writeValueAsString(product)));
        var area = new ProductRegion(32635, 0, 0, 330000, 330000, true);
        assertThatIllegalArgumentException().isThrownBy(() ->
                windows.plan(input, area, Set.of("red", "green", "NIR", "SWIR1", "SWIR2"), 2))
                .withMessageContaining("classic TIFF");
        verifyNoInteractions(cli, adapter);
    }

    @Test
    void refusesClassicTiffOffsetOverflow() {
        var grid = new RasterMetadata(11000, 11000, List.of("red", "NIR", "green", "SWIR1", "SWIR2"),
                -1e10, 32635, 0, 0, 330000, 330000);
        assertThatIllegalArgumentException().isThrownBy(() -> WindowTiff.header(grid));
    }
}
