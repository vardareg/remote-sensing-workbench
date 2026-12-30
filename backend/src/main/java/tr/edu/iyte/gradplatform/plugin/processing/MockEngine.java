package tr.edu.iyte.gradplatform.plugin.processing;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;

@Component
public final class MockEngine implements ProcessingEngine {
    private static final ParameterSchema SETTINGS = new ParameterSchema(Map.of("delayMs",
            new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), 0.0, 30_000.0)));
    private final PluginDescriptor descriptor;
    private final int delayMs;

    public MockEngine(CapabilityCatalogue catalogue, @Value("${iyte.mock-engine.delay-ms:0}") int delayMs) {
        if (!SETTINGS.validationErrors(Map.of("delayMs", delayMs)).isEmpty()) {
            throw new IllegalArgumentException("iyte.mock-engine.delay-ms must be between 0 and 30000");
        }
        this.delayMs = delayMs;
        var contract = catalogue.require(RASTER_PREPARE);
        descriptor = new PluginDescriptor(new PluginId("mock-engine"), new PluginVersion("1.0.0"),
                "Mock preparation", "Demonstration only. Copies the source raster without changing samples.",
                PluginCategory.PROCESSING_ENGINE, contract.ports(), Set.of(RASTER_PREPARE), contract.parameterSchema());
    }

    @Override
    public Set<DataType> recommendations() {
        return Set.of(DataType.UPLOADED_GEOTIFF);
    }

    @Override
    public Configuration configuration() {
        return new Configuration(SETTINGS, Map.of("delayMs", delayMs));
    }

    @Override
    public PluginDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Mock preparation interrupted", interrupted);
            }
        }
        var source = inputs.get("sourceRaster");
        var artifacts = context.artifacts();
        var raster = artifacts.inputRasterMetadata("sourceRaster");
        try (var input = artifacts.openInput("sourceRaster")) {
            var prepared = artifacts.publish("preparedRaster", source.mediaType(), source.metadata(),
                    raster, input::transferTo);
            return Map.of("preparedRaster", prepared);
        }
    }
}
