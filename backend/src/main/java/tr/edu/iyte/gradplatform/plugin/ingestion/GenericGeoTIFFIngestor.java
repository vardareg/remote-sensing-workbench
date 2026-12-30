package tr.edu.iyte.gradplatform.plugin.ingestion;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

@Component
public final class GenericGeoTIFFIngestor implements DataIngestor {
    private static final PluginDescriptor DESCRIPTOR = new PluginDescriptor(
            new PluginId("generic-geotiff-ingestor"), new PluginVersion("1.0.0"),
            "GeoTIFF ingestion", "Catalogue a north-up WGS 84 GeoTIFF as a source raster.",
            PluginCategory.DATA_INGESTOR, List.of(
                    new PortDefinition("upload", PortDirection.INPUT, DataType.UPLOADED_GEOTIFF, true),
                    new PortDefinition("sourceRaster", PortDirection.OUTPUT, DataType.SOURCE_RASTER, true)
            ), Set.of(), new ParameterSchema(Map.of()));

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        GeoTiffInspection image;
        try (var input = context.artifacts().openInput("upload")) {
            image = GeoTiffInspection.read(input);
        }
        var raster = image.raster();
        var metadata = Map.of("crs", "EPSG:" + raster.srid(), "sampleType", "uint16",
                "width", Integer.toString(raster.width()), "height", Integer.toString(raster.height()),
                "bandCount", Integer.toString(raster.bandNames().size()));
        var source = context.artifacts().publish("sourceRaster", "image/tiff", metadata, raster,
                output -> output.write(image.bytes()));
        return Map.of("sourceRaster", source);
    }
}
