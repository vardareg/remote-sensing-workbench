package tr.edu.iyte.gradplatform.plugin.compliance;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

class GenericGeoTIFFIngestorComplianceTest extends PluginCompliance {
    @Override
    Contract contract() {
        return new Contract(new PluginId("generic-geotiff-ingestor"), new PluginVersion("1.0.0"),
                PluginCategory.DATA_INGESTOR, List.of(
                        new PortDefinition("upload", INPUT, DataType.UPLOADED_GEOTIFF, true),
                        new PortDefinition("sourceRaster", OUTPUT, DataType.SOURCE_RASTER, true)),
                Set.of(), new ParameterSchema(Map.of()));
    }

    @Override
    Call fixture(boolean variant) throws IOException {
        return new Call(Map.of("upload", upload(variant)), Map.of());
    }

    @Override
    void verifyResult(Call call, Map<String, DataReference> outputs) throws IOException {
        var source = outputs.get("sourceRaster");
        assertCopy(call.inputs().get("upload"), source);
        var raster = artifacts.metadata(source.artifactId()).raster();
        assertEquals(4326, raster.srid());
        assertEquals(4, raster.width());
        assertEquals(3, raster.height());
    }
}
