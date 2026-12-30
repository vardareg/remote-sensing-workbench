package tr.edu.iyte.gradplatform.plugin.compliance;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.junit.jupiter.api.Assertions.*;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

class MockEngineComplianceTest extends PluginCompliance {
    @Override
    Contract contract() {
        return new Contract(new PluginId("mock-engine"), new PluginVersion("1.0.0"),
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
        assertCopy(source, prepared);
        assertEquals(source.metadata(), prepared.metadata());
        assertEquals(artifacts.metadata(source.artifactId()).raster(), artifacts.metadata(prepared.artifactId()).raster());
    }
}
