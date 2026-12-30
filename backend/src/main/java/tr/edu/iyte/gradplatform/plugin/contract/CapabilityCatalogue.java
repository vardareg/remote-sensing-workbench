package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.model.DataType;

@Component
public class CapabilityCatalogue {
    public static final CapabilityId RASTER_PREPARE = new CapabilityId("raster.prepare");

    private static final List<CapabilityContract> CONTRACTS = List.of(
            new CapabilityContract(RASTER_PREPARE, PluginCategory.PROCESSING_ENGINE, List.of(
                    new PortDefinition("sourceRaster", PortDirection.INPUT, DataType.SOURCE_RASTER, true),
                    new PortDefinition("preparedRaster", PortDirection.OUTPUT, DataType.PREPARED_RASTER, true)
            ), new ParameterSchema(Map.of()))
    );

    public List<CapabilityContract> contracts() {
        return CONTRACTS;
    }

    public Optional<CapabilityContract> find(CapabilityId id) {
        return CONTRACTS.stream()
                .filter(contract -> contract.id().equals(id))
                .findFirst();
    }

    public CapabilityContract require(CapabilityId id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("Unknown capability: " + id.value()));
    }
}
