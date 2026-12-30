package tr.edu.iyte.gradplatform.plugin.contract;

public class PluginUnavailableException extends IllegalStateException {
    public PluginUnavailableException(PluginId id, String reason) {
        super("Plugin " + id.value() + " unavailable: " + reason);
    }
}
