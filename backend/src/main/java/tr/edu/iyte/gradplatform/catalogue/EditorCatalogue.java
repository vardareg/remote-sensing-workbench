package tr.edu.iyte.gradplatform.catalogue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.execution.DefaultPreparationProvider;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

/** Workflow contracts are fixed at registration. Provider readiness is sampled per request. */
@Service
public class EditorCatalogue {
    public record Snapshot(List<PluginEntry> plugins, List<CapabilityEntry> capabilities,
                           List<Compatibility> compatibility, List<Provider> providers,
                           Map<String, String> unavailableReaders) {}

    public record Provider(String id, String displayName, String version, String capability, boolean ready,
                           String reason, boolean defaultProvider, List<DataType> supportedUploads,
                           List<DataType> recommendations) {}

    public record PluginEntry(String id, String version, String displayName, String description,
                              PluginCategory category, List<PortDefinition> ports, List<String> capabilities,
                              Map<String, Parameter> parameterSchema, List<OperationDefinition> operations) {}

    public record CapabilityEntry(String id, PluginCategory category, List<PortDefinition> ports,
                                  Map<String, Parameter> parameterSchema) {}

    public record Parameter(ParameterType type, boolean required, Object defaultValue, List<?> allowedValues,
                            Double minimum, Double maximum) {}

    public record Compatibility(DataType source, DataType target, boolean compatible) {}

    private final PluginRegistry registry;
    private final DefaultPreparationProvider defaults;
    private final List<PluginEntry> plugins;
    private final List<CapabilityEntry> capabilities;
    private final List<Compatibility> compatibility;

    public EditorCatalogue(PluginRegistry registry, CapabilityCatalogue catalogue, TypeCompatibilityService types,
                           DefaultPreparationProvider defaults) {
        this.registry = registry;
        this.defaults = defaults;
        plugins = registry.descriptors().stream()
                .map(d -> new PluginEntry(d.id().value(), d.version().value(), d.displayName(), d.description(),
                        d.category(), ports(d.ports()), d.capabilities().stream().map(CapabilityId::value).sorted().toList(),
                        schema(d.parameterSchema()), d.operations()))
                .toList();
        capabilities = catalogue.contracts().stream()
                .sorted(Comparator.comparing(c -> c.id().value()))
                .map(c -> new CapabilityEntry(c.id().value(), c.category(), ports(c.ports()), schema(c.parameterSchema())))
                .toList();
        var compatibility = new ArrayList<Compatibility>();
        for (var source : DataType.values()) {
            for (var target : DataType.values()) {
                compatibility.add(new Compatibility(source, target, types.isCompatible(source, target)));
            }
        }
        this.compatibility = List.copyOf(compatibility);
    }

    public boolean available(PluginId id) {
        return registry.find(id).map(PluginReadiness::check).map(PluginReadiness::ready).orElse(false);
    }

    public Snapshot snapshot() {
        var capability = CapabilityCatalogue.RASTER_PREPARE;
        var providers = registry.descriptors().stream()
                .filter(d -> d.capabilities().contains(capability))
                .map(d -> {
                    var engine = (ProcessingEngine) registry.find(d.id()).orElseThrow();
                    var status = PluginReadiness.check(engine);
                    return new Provider(d.id().value(), d.displayName(), d.version().value(), capability.value(),
                            status.ready(), status.reason(), d.id().equals(defaults.id()),
                            engine.supportedUploads().stream().sorted().toList(),
                            engine.recommendations().stream().sorted().toList());
                }).toList();
        var unavailable = new TreeMap<String, String>();
        for (var plugin : plugins) {
            if (plugin.category() == PluginCategory.DATA_INGESTOR) {
                var status = PluginReadiness.check(registry.find(new PluginId(plugin.id())).orElseThrow());
                if (!status.ready()) unavailable.put(plugin.id(), status.reason());
            }
        }
        return new Snapshot(plugins, capabilities, compatibility, providers, unavailable);
    }

    private static List<PortDefinition> ports(List<PortDefinition> ports) {
        return ports.stream().sorted(Comparator.comparing(PortDefinition::direction)
                .thenComparing(PortDefinition::name)).toList();
    }

    private static Map<String, Parameter> schema(ParameterSchema schema) {
        var parameters = new TreeMap<String, Parameter>();
        schema.definitions().forEach((name, definition) -> {
            Comparator<Object> order = switch (definition.type()) {
                case INTEGER, NUMBER -> Comparator.comparingDouble(value -> ((Number) value).doubleValue());
                case BOOLEAN, STRING -> Comparator.comparing(Object::toString);
            };
            parameters.put(name, new Parameter(definition.type(), definition.required(), definition.defaultValue(),
                    definition.allowedValues().stream().sorted(order).toList(), definition.minimum(), definition.maximum()));
        });
        return Collections.unmodifiableMap(parameters);
    }
}
