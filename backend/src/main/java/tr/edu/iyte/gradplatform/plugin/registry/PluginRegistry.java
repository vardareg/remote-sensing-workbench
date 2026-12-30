package tr.edu.iyte.gradplatform.plugin.registry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue;
import tr.edu.iyte.gradplatform.plugin.contract.CapabilityId;
import tr.edu.iyte.gradplatform.plugin.contract.Plugin;
import tr.edu.iyte.gradplatform.plugin.contract.PluginCategory;
import tr.edu.iyte.gradplatform.plugin.contract.PluginDescriptor;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;
import tr.edu.iyte.gradplatform.plugin.contract.PortDirection;

@Component
public class PluginRegistry {
    private static final Logger logger = LoggerFactory.getLogger(PluginRegistry.class);

    private int initializedCount;
    private final Map<PluginId, Plugin> byId;
    private final Map<PluginId, PluginDescriptor> descriptors;
    private final List<Plugin> all;
    private final Map<PluginCategory, List<Plugin>> byCategory;
    private final Map<CapabilityId, List<Plugin>> byCapability;

    public PluginRegistry(List<Plugin> plugins, CapabilityCatalogue catalogue) {
        var instances = new HashMap<PluginId, Plugin>();
        var sorted = new TreeMap<PluginId, PluginDescriptor>(Comparator.comparing(PluginId::value));
        for (var plugin : plugins) {
            var descriptor = plugin.descriptor();
            if (descriptor == null) {
                throw new IllegalArgumentException("Missing plugin descriptor for " + plugin.getClass().getName());
            }
            if (instances.putIfAbsent(descriptor.id(), plugin) != null) {
                throw new IllegalArgumentException("Duplicate plugin ID: " + descriptor.id().value());
            }
            validateDescriptor(plugin, descriptor);
            for (var capability : descriptor.capabilities()) {
                catalogue.require(capability).validateDescriptor(descriptor);
            }
            sorted.put(descriptor.id(), descriptor);
        }

        var categories = new HashMap<PluginCategory, List<Plugin>>();
        var capabilities = new HashMap<CapabilityId, List<Plugin>>();
        for (var descriptor : sorted.values()) {
            var plugin = instances.get(descriptor.id());
            categories.computeIfAbsent(descriptor.category(), key -> new ArrayList<>()).add(plugin);
            for (var capability : descriptor.capabilities()) {
                capabilities.computeIfAbsent(capability, key -> new ArrayList<>()).add(plugin);
            }
        }
        descriptors = Collections.unmodifiableMap(sorted);
        byId = Map.copyOf(instances);
        all = sorted.keySet().stream().map(byId::get).toList();
        byCategory = freeze(categories);
        byCapability = freeze(capabilities);
    }

    @PostConstruct
    private void initializePlugins() {
        for (var plugin : all) {
            try {
                plugin.initialize();
                initializedCount++;
            } catch (Exception failure) {
                // Spring does not destroy a bean whose own initialization failed.
                shutdownPlugins();
                throw new IllegalStateException("Failed to initialize plugin " + plugin.descriptor().id().value(), failure);
            }
        }
    }

    @PreDestroy
    private void shutdownPlugins() {
        while (initializedCount > 0) {
            var plugin = all.get(--initializedCount);
            try {
                plugin.onShutdown();
            } catch (Exception failure) {
                logger.warn("Failed to shut down plugin {}", plugin.descriptor().id().value(), failure);
            }
        }
    }

    private static void validateDescriptor(Plugin plugin, PluginDescriptor descriptor) {
        var id = descriptor.id().value();
        for (var category : PluginCategory.values()) {
            if (category.matches(plugin) != (descriptor.category() == category)) {
                throw new IllegalArgumentException("Inconsistent plugin category for " + id);
            }
        }
        var names = new HashSet<String>();
        var missing = EnumSet.allOf(PortDirection.class);
        for (var port : descriptor.ports()) {
            if (!names.add(port.name())) {
                throw new IllegalArgumentException("Duplicate port " + port.name() + " for " + id);
            }
            missing.remove(port.direction());
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Missing " + missing + " ports for " + id);
        }
    }

    private static <K> Map<K, List<Plugin>> freeze(Map<K, List<Plugin>> index) {
        index.replaceAll((key, plugins) -> List.copyOf(plugins));
        return Map.copyOf(index);
    }

    /** Registration snapshots in ascending plugin ID order. */
    public List<PluginDescriptor> descriptors() {
        return List.copyOf(descriptors.values());
    }

    /** The descriptor checked at registration, without consulting the live plugin. */
    public Optional<PluginDescriptor> descriptor(PluginId id) {
        return Optional.ofNullable(descriptors.get(id));
    }

    public Optional<Plugin> find(PluginId id) {
        return Optional.ofNullable(byId.get(id));
    }

    public List<Plugin> all() {
        return all;
    }

    public List<Plugin> byCategory(PluginCategory category) {
        return byCategory.getOrDefault(category, List.of());
    }

    public List<Plugin> providers(CapabilityId capability) {
        return byCapability.getOrDefault(capability, List.of());
    }
}
