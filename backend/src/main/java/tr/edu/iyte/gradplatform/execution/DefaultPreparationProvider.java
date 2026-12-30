package tr.edu.iyte.gradplatform.execution;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;
import tr.edu.iyte.gradplatform.plugin.contract.ProcessingEngine;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;

@Component
public final class DefaultPreparationProvider {
    private final PluginId id;

    public DefaultPreparationProvider(PluginRegistry registry, CapabilityCatalogue catalogue,
                                      @Value("${iyte.execution.default-provider:}") String configured) {
        if (configured.isBlank()) {
            throw new IllegalArgumentException("Missing iyte.execution.default-provider for raster.prepare");
        }
        id = new PluginId(configured);
        var plugin = registry.find(id).orElseThrow(() ->
                new IllegalArgumentException("Unknown default provider: " + configured));
        if (!(plugin instanceof ProcessingEngine)) {
            throw new IllegalArgumentException("Default provider must be a ProcessingEngine: " + configured);
        }
        catalogue.require(RASTER_PREPARE).validateDescriptor(registry.descriptor(id).orElseThrow());
    }

    public PluginId id() {
        return id;
    }
}
