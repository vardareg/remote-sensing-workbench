package tr.edu.iyte.gradplatform.plugin.contract;

/** A live status snapshot, independent of the plugin's immutable descriptor. */
public record PluginReadiness(boolean ready, String reason) {
    public PluginReadiness {
        if (ready && reason != null) {
            throw new IllegalArgumentException("A ready plugin cannot have an unavailability reason");
        }
        if (!ready && (reason == null || reason.isBlank())) {
            throw new IllegalArgumentException("An unavailable plugin must provide a reason");
        }
    }

    public static PluginReadiness check(Plugin plugin) {
        try {
            var status = plugin.readiness();
            return status == null ? unavailable("No readiness reported") : status;
        } catch (RuntimeException failure) {
            return unavailable("Readiness check failed");
        }
    }

    public static PluginReadiness available() {
        return new PluginReadiness(true, null);
    }

    public static PluginReadiness unavailable(String reason) {
        return new PluginReadiness(false, reason);
    }
}
