package tr.edu.iyte.gradplatform.plugin.contract;

public record PluginId(String value) {
    public PluginId {
        if (value == null || !value.matches("[A-Za-z][A-Za-z0-9]*([._-][A-Za-z0-9]+)*")) {
            throw new IllegalArgumentException("Invalid plugin identifier");
        }
    }
}
