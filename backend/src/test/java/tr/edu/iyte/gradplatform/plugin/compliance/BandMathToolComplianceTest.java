package tr.edu.iyte.gradplatform.plugin.compliance;

import java.awt.image.DataBuffer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.imageio.plugins.tiff.TIFFDirectory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static javax.imageio.plugins.tiff.GeoTIFFTagSet.*;
import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

class BandMathToolComplianceTest extends PluginCompliance {
    @Override
    Contract contract() {
        return new Contract(new PluginId("band-math"), new PluginVersion("1.0.0"),
                PluginCategory.ANALYSIS_TOOL, List.of(
                        new PortDefinition("raster", INPUT, DataType.PREPARED_RASTER, true),
                        new PortDefinition("result", OUTPUT, DataType.DERIVED_RASTER, true)),
                Set.of(), new ParameterSchema(Map.of("operation", new ParameterDefinition(
                        ParameterType.STRING, true, null, Set.of("NDVI", "NDWI", "NDMI", "NBR"), null, null))));
    }

    @Override
    Call fixture(boolean variant) throws IOException {
        var ref = preparedRaster(variant ? "lightweight-engine" : "mock-engine", fixtureBytes());
        return call(ref, variant ? "NDWI" : "NDVI");
    }

    private Call call(DataReference ref, String operation) {
        return new Call(Map.of("raster", ref), Map.of("operation", operation));
    }

    @Override
    void verifyResult(Call call, Map<String, DataReference> outputs) throws IOException {
        var ref = outputs.get("result");
        var operation = (String) call.parameters().get("operation");
        assertEquals(DataType.DERIVED_RASTER, ref.type());
        assertEquals("image/tiff", ref.mediaType());
        assertEquals("float32", ref.metadata().get("sampleType"));
        assertEquals(operation, ref.metadata().get("operation"));
        var grid = artifacts.metadata(call.inputs().get("raster").artifactId()).raster();
        assertEquals(new RasterMetadata(4, 3, List.of(operation), -9999.0, 4326,
                grid.west(), grid.south(), grid.east(), grid.north()), artifacts.metadata(ref.artifactId()).raster());

        var image = reopen(ref);
        var tags = TIFFDirectory.createFromMetadata(image.getMetadata());
        assertArrayEquals(new double[]{0, 0, 0, 26.60, 38.35, 0}, tags.getTIFFField(TAG_MODEL_TIE_POINT).getAsDoubles());
        assertArrayEquals(new double[]{0.01, 0.02, 0}, tags.getTIFFField(TAG_MODEL_PIXEL_SCALE).getAsDoubles());
        var source = TIFFDirectory.createFromMetadata(reopen(call.inputs().get("raster")).getMetadata());
        assertArrayEquals(source.getTIFFField(TAG_GEO_KEY_DIRECTORY).getAsInts(),
                tags.getTIFFField(TAG_GEO_KEY_DIRECTORY).getAsInts());
        assertEquals("-9999", tags.getTIFFField(42113).getAsString(0));
        assertTrue(tags.getTIFFField(42112).getAsString(0).contains("sample=\"0\" role=\"description\">" + operation));
        var pixels = image.getRenderedImage().getData();
        assertEquals(1, pixels.getNumBands());
        assertEquals(DataBuffer.TYPE_FLOAT, pixels.getTransferType());
        // Pixel i contains (1000+i, 2000+i, 3000+i). Common scaling cancels in both ratios.
        for (int i = 0; i < 11; i++) {
            double expected = operation.equals("NDVI") ? 1000.0 / (5000 + 2 * i) : -2000.0 / (4000 + 2 * i);
            assertEquals(expected, pixels.getSampleDouble(i % 4, i / 4, 0), 1e-7);
        }
        assertEquals(-9999, pixels.getSampleDouble(3, 2, 0));
        var preview = ImageIO.read(new ByteArrayInputStream(artifacts.preview(ref.artifactId())));
        assertEquals(0, preview.getRGB(3, 2) >>> 24);
        assertEquals(255, preview.getRGB(0, 0) >>> 24);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mock-engine", "lightweight-engine"})
    void bothOperationsShareOnePreparedInput(String engine) throws IOException {
        var ref = preparedRaster(engine, fixtureBytes());
        var vegetation = call(ref, "NDVI");
        var water = call(ref, "NDWI");
        var ndvi = invoke(plugin(), vegetation, null);
        var ndwi = invoke(plugin(), water, null);
        assertNotEquals(ndvi.get("result").artifactId(), ndwi.get("result").artifactId());
        verifyResult(vegetation, ndvi);
        verifyResult(water, ndwi);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mock-engine", "lightweight-engine"})
    void zeroSumsAndOnlyTheSelectedNoDataBandsAreMasked(String engine) throws IOException {
        var bytes = fixtureBytes();
        var strip = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).position(658);
        // Zero sums, red missing, green missing, then equal valid samples.
        for (int sample : new int[]{0, 0, 0, 1, 65535, 3, 65535, 1, 3, 2, 2, 2}) {
            strip.putShort((short) sample);
        }
        var ref = preparedRaster(engine, bytes);
        assertArrayEquals(new float[]{-9999, -9999, 0.5f, 0}, firstRow(ref, "NDVI"));
        assertArrayEquals(new float[]{-9999, -0.5f, -9999, 0}, firstRow(ref, "NDWI"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SWIR1", "SWIR2"})
    void readsTheNamedSwirAndKeepsValidZero(String swir) throws IOException {
        var bytes = replace(fixtureBytes(), ">green<", ">" + swir + "<");
        var strip = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).position(658);
        for (int sample : new int[]{0, 1, 0, 1, 65535, 3, 65535, 1, 3, 2, 1, 2}) {
            strip.putShort((short) sample);
        }
        var ref = preparedRaster("lightweight-engine", bytes);
        assertArrayEquals(new float[]{-9999, 0.5f, -9999, 0}, firstRow(ref, swir.equals("SWIR1") ? "NDMI" : "NBR"));
        assertThrows(IllegalArgumentException.class, () -> firstRow(ref, swir.equals("SWIR1") ? "NBR" : "NDMI"));
    }

    @Test
    void readsTheDeclaredNoDataMarkerEvenWhenItIsZero() throws IOException {
        var bytes = replace(fixtureBytes(), "65535", "00000");
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putShort(660, (short) 0);
        var ref = preparedRaster("mock-engine", bytes);
        assertEquals(-9999, firstRow(ref, "NDVI")[0]);
        assertEquals(-0.5f, firstRow(ref, "NDWI")[0]);
    }

    @Test
    void resolvesBandNamesAfterReorderingAndRejectsMissingOrAmbiguousRequiredBands() throws IOException {
        var duplicate = replace(fixtureBytes(), ">red<", ">nir<");
        var swapped = replace(duplicate, ">NIR<", ">RED<");
        var ref = preparedRaster("mock-engine", swapped);
        assertEquals(-0.2f, firstRow(ref, "NDVI")[0]);
        var missing = preparedRaster("mock-engine", replace(fixtureBytes(), ">red<", ">foo<"));
        assertEquals(-0.5f, firstRow(missing, "NDWI")[0]);
        assertEquals("Missing band: red", assertThrows(IllegalArgumentException.class,
                () -> firstRow(missing, "NDVI")).getMessage());
        var ambiguous = preparedRaster("lightweight-engine", duplicate);
        assertEquals("Ambiguous band: NIR", assertThrows(IllegalArgumentException.class,
                () -> firstRow(ambiguous, "NDWI")).getMessage());
    }

    // Equal-length ASCII replacements preserve the pinned TIFF's byte offsets.
    private byte[] replace(byte[] bytes, String from, String to) {
        assertEquals(from.length(), to.length());
        var content = new String(bytes, StandardCharsets.ISO_8859_1);
        assertTrue(content.contains(from));
        return content.replace(from, to).getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void operationIsRequiredAndLimitedToKnownIndices() throws IOException {
        var ref = preparedRaster("mock-engine", fixtureBytes());
        assertThrows(IllegalArgumentException.class, () -> invoke(plugin(),
                new Call(Map.of("raster", ref), Map.of()), null));
        assertThrows(IllegalArgumentException.class, () -> firstRow(ref, "NIR / red"));
    }

    private float[] firstRow(DataReference ref, String operation) throws IOException {
        var output = invoke(plugin(), call(ref, operation), null).get("result");
        return reopen(output).getRenderedImage().getData().getSamples(0, 0, 4, 1, 0, (float[]) null);
    }
}
