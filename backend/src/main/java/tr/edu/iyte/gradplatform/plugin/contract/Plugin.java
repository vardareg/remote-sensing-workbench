package tr.edu.iyte.gradplatform.plugin.contract;

import java.io.IOException;
import java.util.Map;

import tr.edu.iyte.gradplatform.model.DataReference;

/** Implementations are shared across jobs and must keep execution state local to each call. */
public interface Plugin {
    PluginDescriptor descriptor();

    /** Called once after all plugin descriptors have passed validation. */
    default void initialize() throws Exception {}

    /** Implementations with changing availability must provide a thread-safe snapshot. */
    default PluginReadiness readiness() {
        return PluginReadiness.available();
    }

    /** Only the registry owns this hook. Spring may infer close or shutdown as bean destroy methods. */
    default void onShutdown() throws Exception {}

    /** Called by PluginInvoker with immutable inputs and effective settings. */
    Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                       ExecutionContext context) throws IOException;
}
