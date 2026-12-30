package tr.edu.iyte.gradplatform.plugin.ingestion;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import tr.edu.iyte.gradplatform.artifact.ProductRegion;
import tr.edu.iyte.gradplatform.artifact.SatelliteWindows;
import tr.edu.iyte.gradplatform.artifact.SatelliteBands;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

abstract class SatelliteIngestor implements DataIngestor, InputPreflight {
    private final PluginDescriptor descriptor;
    private final SatelliteWindows windows;
    private final int productVersion;

    SatelliteIngestor(SatelliteWindows windows, String id, String title, String description,
                      int productVersion) {
        this.windows = windows;
        this.productVersion = productVersion;
        descriptor = new PluginDescriptor(new PluginId(id), new PluginVersion("1.0.0"), title, description,
                PluginCategory.DATA_INGESTOR, List.of(
                        new PortDefinition("upload", PortDirection.INPUT, DataType.UPLOADED_PRODUCT, true),
                        new PortDefinition("sourceRaster", PortDirection.OUTPUT, DataType.SOURCE_RASTER, true)
                ), Set.of(), schema());
    }

    private static ParameterSchema schema() {
        var fields = ProductRegion.PARAMETERS.stream().collect(Collectors.toMap(Function.identity(),
                name -> new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), null, null)));
        fields.put("fullScene", new ParameterDefinition(ParameterType.BOOLEAN, false, null, Set.of(), null, null));
        fields.put("polygon", new ParameterDefinition(ParameterType.STRING, false, null, Set.of(), null, null));
        return new ParameterSchema(fields);
    }

    @Override
    public PluginDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public PluginReadiness readiness() {
        return windows.readiness();
    }

    @Override
    public Map<String, String> preflight(List<DataReference> sources, Map<String, Object> parameters) {
        return preflight(sources, parameters, Set.of());
    }

    @Override
    public Map<String, String> preflight(List<DataReference> sources, Map<String, Object> parameters,
                                         Set<String> requiredBands) {
        if (sources.size() != 1 || sources.getFirst().type() != DataType.UPLOADED_PRODUCT) {
            throw new IllegalArgumentException("Choose one inspected satellite product.");
        }
        return windows.plan(sources.getFirst(), ProductRegion.from(parameters), requiredBands,
                productVersion).provenance();
    }

    @Override
    public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                              ExecutionContext context) throws IOException {
        var access = context.artifacts();
        var plan = windows.plan(inputs.get("upload"), ProductRegion.from(settings),
                SatelliteBands.required(access.provenance()), productVersion, access.provenance());
        var metadata = new java.util.HashMap<>(plan.provenance());
        // The requested edges can cut through cells. Keep them separately from the snapped grid.
        // Do not add fields to historical preflight bindings.
        ProductRegion.PARAMETERS.forEach(k -> metadata.put("area." + k, settings.get(k).toString()));
        metadata.put("area.fullScene", Boolean.toString(Boolean.TRUE.equals(settings.get("fullScene"))));
        var source = access.bindRaster("upload");
        return Map.of("sourceRaster", access.publish("sourceRaster", "image/tiff",
                metadata, plan.raster(), output -> {
                    output.write(WindowTiff.header(plan.raster()));
                    windows.read(source, plan, metadata, output);
                }));
    }
}
