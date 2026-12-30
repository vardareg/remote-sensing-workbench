package tr.edu.iyte.gradplatform.plugin.processing;

import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import javax.imageio.IIOImage;
import javax.imageio.plugins.tiff.TIFFDirectory;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.artifact.SatelliteWindows;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.GeoTiffIO;

import static javax.imageio.plugins.tiff.BaselineTIFFTagSet.TAG_SAMPLE_FORMAT;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;

@Component
public final class LightweightEngine implements ProcessingEngine {
    private final PluginDescriptor descriptor;

    private final SatelliteWindows windows;

    public LightweightEngine(CapabilityCatalogue catalogue) {
        this(catalogue, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LightweightEngine(CapabilityCatalogue catalogue, SatelliteWindows windows) {
        this.windows = windows;
        var contract = catalogue.require(RASTER_PREPARE);
        descriptor = new PluginDescriptor(new PluginId("lightweight-engine"), new PluginVersion("1.0.0"),
                "Lightweight preparation", "Scale fixture samples by 1/65536 or calibrate and mask satellite surface reflectance.",
                PluginCategory.PROCESSING_ENGINE, contract.ports(), Set.of(RASTER_PREPARE), contract.parameterSchema());
    }

    @Override
    public Set<DataType> supportedUploads() {
        return Set.of(DataType.UPLOADED_GEOTIFF, DataType.UPLOADED_PRODUCT);
    }

    @Override
    public Set<DataType> recommendations() {
        return Set.of(DataType.UPLOADED_PRODUCT);
    }

    @Override
    public PluginDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        var artifacts = context.artifacts();
        var raster = artifacts.inputRasterMetadata("sourceRaster");
        var source = inputs.get("sourceRaster");
        if (source.origin() == DataType.UPLOADED_PRODUCT) {
            return Map.of("preparedRaster", raster.bandNames().contains("QA_PIXEL")
                    ? LandsatPreparation.prepare(artifacts, raster, source, windows)
                    : SentinelPreparation.prepare(artifacts, raster, source, windows));
        }
        var metadata = new HashMap<>(source.metadata());
        metadata.put("sampleType", "float32");
        try (var input = artifacts.openInput("sourceRaster")) {
            var image = prepare(input, raster);
            var prepared = artifacts.publish("preparedRaster", "image/tiff", metadata, raster,
                    output -> GeoTiffIO.write(image, output));
            return Map.of("preparedRaster", prepared);
        }
    }

    static DataReference publish(SatelliteWindows windows, ArtifactAccess access, Map<String, String> metadata,
                                 RasterMetadata grid, ContentWriter calibrated) throws IOException {
        if ("masked-bilinear-nearest-v1".equals(metadata.get("alignment"))) {
            return windows.align(access, metadata, grid, calibrated);
        }
        return access.publish("preparedRaster", "image/tiff", metadata, grid, calibrated);
    }

    private static IIOImage prepare(InputStream input, RasterMetadata raster) throws IOException {
        var image = GeoTiffIO.read(input);
        var source = image.getRenderedImage();
        var samples = source.getData();
        if (samples.getTransferType() != DataBuffer.TYPE_USHORT || samples.getWidth() != raster.width()
                || samples.getHeight() != raster.height() || samples.getNumBands() != raster.bandNames().size()) {
            throw new IOException("Expected a uint16 GeoTIFF matching the source catalogue");
        }

        var colors = source.getColorModel();
        var model = new ComponentColorModel(colors.getColorSpace(), colors.hasAlpha(),
                colors.isAlphaPremultiplied(), colors.getTransparency(), DataBuffer.TYPE_FLOAT);
        var scaled = model.createCompatibleWritableRaster(raster.width(), raster.height());
        for (int y = 0; y < raster.height(); y++) {
            for (int x = 0; x < raster.width(); x++) {
                for (int band = 0; band < samples.getNumBands(); band++) {
                    int value = samples.getSample(x, y, band);
                    // A power of two keeps every fraction exact and below any positive integer NoData.
                    float result = raster.noData() != null && value == raster.noData() ? value : value / 65536f;
                    scaled.setSample(x, y, band, result);
                }
            }
        }
        var tags = TIFFDirectory.createFromMetadata(image.getMetadata());
        tags.removeTIFFField(TAG_SAMPLE_FORMAT); // Let the writer infer IEEE floating point.
        var prepared = new BufferedImage(model, scaled, model.isAlphaPremultiplied(), null);
        return new IIOImage(prepared, null, tags.getAsMetadata());
    }
}
