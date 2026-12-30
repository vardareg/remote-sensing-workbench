package tr.edu.iyte.gradplatform.plugin.compliance;

import java.awt.image.DataBuffer;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.imageio.plugins.tiff.TIFFDirectory;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static javax.imageio.plugins.tiff.GeoTIFFTagSet.*;
import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

class LightweightEngineComplianceTest extends PluginCompliance {
    @Override
    Contract contract() {
        return new Contract(new PluginId("lightweight-engine"), new PluginVersion("1.0.0"),
                PluginCategory.PROCESSING_ENGINE, List.of(
                        new PortDefinition("sourceRaster", INPUT, DataType.SOURCE_RASTER, true),
                        new PortDefinition("preparedRaster", OUTPUT, DataType.PREPARED_RASTER, true)),
                Set.of(RASTER_PREPARE), new ParameterSchema(Map.of()));
    }

    @Override
    Call fixture(boolean variant) throws IOException {
        return new Call(Map.of("sourceRaster", sourceRaster(variant)), Map.of());
    }

    @Override
    void verifyResult(Call call, Map<String, DataReference> outputs) throws IOException {
        var source = call.inputs().get("sourceRaster");
        var prepared = outputs.get("preparedRaster");
        assertNotEquals(source.digest(), prepared.digest());
        assertEquals("image/tiff", prepared.mediaType());
        assertEquals("float32", prepared.metadata().get("sampleType"));
        var metadata = artifacts.metadata(prepared.artifactId());
        assertTrue(metadata.hasPreview());
        assertEquals(artifacts.metadata(source.artifactId()).raster(), metadata.raster());
        assertEquals(List.of("green", "red", "NIR"), metadata.raster().bandNames());
        assertEquals(65535.0, metadata.raster().noData());

        var original = reopen(source);
        var image = reopen(prepared);
        var before = TIFFDirectory.createFromMetadata(original.getMetadata());
        var tags = TIFFDirectory.createFromMetadata(image.getMetadata());
        assertArrayEquals(before.getTIFFField(TAG_GEO_KEY_DIRECTORY).getAsInts(),
                tags.getTIFFField(TAG_GEO_KEY_DIRECTORY).getAsInts());
        assertArrayEquals(new double[]{0, 0, 0, 26.60, 38.35, 0}, tags.getTIFFField(TAG_MODEL_TIE_POINT).getAsDoubles());
        assertArrayEquals(new double[]{0.01, 0.02, 0}, tags.getTIFFField(TAG_MODEL_PIXEL_SCALE).getAsDoubles());
        assertEquals(before.getTIFFField(42112).getAsString(0), tags.getTIFFField(42112).getAsString(0));
        assertEquals("65535", tags.getTIFFField(42113).getAsString(0));

        var samples = image.getRenderedImage().getData();
        assertEquals(DataBuffer.TYPE_FLOAT, samples.getTransferType());
        assertEquals(4, samples.getWidth());
        assertEquals(3, samples.getHeight());
        assertEquals(3, samples.getNumBands());
        int firstGreen = original.getRenderedImage().getData().getSample(0, 0, 0);
        for (int band = 0; band < 3; band++) {
            for (int pixel = 0; pixel < 12; pixel++) {
                int value = band == 0 && pixel == 0 ? firstGreen : 1000 * (band + 1) + pixel;
                double expected = pixel == 11 ? 65535 : Math.scalb((double) value, -16);
                assertEquals(expected, samples.getSampleDouble(pixel % 4, pixel / 4, band),
                        "band " + band + ", pixel " + pixel);
            }
        }
    }
}
