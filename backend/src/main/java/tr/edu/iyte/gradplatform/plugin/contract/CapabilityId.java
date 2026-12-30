package tr.edu.iyte.gradplatform.plugin.contract;

public record CapabilityId(String value) {
    public CapabilityId {
        if (value == null || !value.matches("[A-Za-z][A-Za-z0-9]*([._-][A-Za-z0-9]+)*")) {
            throw new IllegalArgumentException("Invalid capability identifier");
        }
    }
}
