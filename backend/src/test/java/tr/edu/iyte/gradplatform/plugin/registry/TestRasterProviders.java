package tr.edu.iyte.gradplatform.plugin.registry;

import java.io.IOException;
import java.util.Map;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.plugin.contract.ExecutionContext;
import tr.edu.iyte.gradplatform.plugin.contract.PluginDescriptor;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;
import tr.edu.iyte.gradplatform.plugin.contract.ProcessingEngine;

/** Import either or both configurations in workflow and execution tests. Payloads are synthetic bytes. */
public final class TestRasterProviders {
    public static final PluginId COPY = new PluginId("test.copy");
    public static final PluginId INVERT = new PluginId("test.invert");

    private TestRasterProviders() {}

    @TestConfiguration(proxyBeanMethods = false)
    public static class CopyConfiguration {
        @Bean
        ProcessingEngine copyProvider() {
            return new CopyProvider(RegistryFixtures.engineDescriptor(COPY.value()));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class InvertConfiguration {
        @Bean
        ProcessingEngine invertProvider() {
            return new InvertProvider(RegistryFixtures.engineDescriptor(INVERT.value()));
        }
    }

    private record CopyProvider(PluginDescriptor descriptor) implements ProcessingEngine {
        @Override
        public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                  ExecutionContext context) throws IOException {
            var source = inputs.get("sourceRaster");
            try (var input = context.artifacts().openInput("sourceRaster")) {
                var output = context.artifacts().publish("preparedRaster", source.mediaType(),
                        source.metadata(), input::transferTo);
                return Map.of("preparedRaster", output);
            }
        }
    }

    private record InvertProvider(PluginDescriptor descriptor) implements ProcessingEngine {
        @Override
        public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                  ExecutionContext context) throws IOException {
            var source = inputs.get("sourceRaster");
            try (var input = context.artifacts().openInput("sourceRaster")) {
                var output = context.artifacts().publish("preparedRaster", source.mediaType(), source.metadata(),
                        stream -> {
                            int sample;
                            while ((sample = input.read()) != -1) {
                                stream.write(255 - sample);
                            }
                        });
                return Map.of("preparedRaster", output);
            }
        }
    }
}
