package tr.edu.iyte.gradplatform.plugin.contract;

public record PluginVersion(String value) {
    public PluginVersion {
        if (value == null || !value.matches("[0-9]+[.][0-9]+[.][0-9]+")) {
            throw new IllegalArgumentException("Expected plugin version in major.minor.patch format");
        }
    }
}
