package tr.edu.iyte.gradplatform.plugin.contract;

/** A plugin returned or attempted to publish an invalid output. */
public final class PluginOutputException extends IllegalArgumentException {
    public PluginOutputException(String message) {
        super(message);
    }

    public PluginOutputException(String message, Throwable cause) {
        super(message, cause);
    }
}
