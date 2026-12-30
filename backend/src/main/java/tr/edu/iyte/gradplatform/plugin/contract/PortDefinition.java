package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.Objects;

import tr.edu.iyte.gradplatform.model.DataType;

public record PortDefinition(String name, PortDirection direction, DataType type, boolean required, String requiredIndex) {
    public PortDefinition(String name, PortDirection direction, DataType type, boolean required) {
        this(name, direction, type, required, null);
    }

    public PortDefinition {
        if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("Invalid port name");
        }
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(type, "type");
        if (requiredIndex != null && (direction != PortDirection.INPUT || type != DataType.DERIVED_RASTER
                || requiredIndex.isBlank())) {
            throw new IllegalArgumentException("An index constraint requires a derived raster input");
        }
    }
}
