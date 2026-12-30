package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Null means no default or no bound. Bounds are inclusive and an empty set allows any valid value. */
public record ParameterDefinition(
        ParameterType type,
        boolean required,
        Object defaultValue,
        Set<?> allowedValues,
        Double minimum,
        Double maximum
) {
    public ParameterDefinition {
        Objects.requireNonNull(type, "type");
        if ((minimum != null || maximum != null) && type != ParameterType.INTEGER && type != ParameterType.NUMBER) {
            throw new IllegalArgumentException("Only numeric parameters support bounds");
        }
        if ((minimum != null && !Double.isFinite(minimum)) || (maximum != null && !Double.isFinite(maximum))
                || (minimum != null && maximum != null && minimum > maximum)) {
            throw new IllegalArgumentException("Invalid parameter bounds");
        }
        if (type == ParameterType.INTEGER) {
            double first = minimum == null ? Integer.MIN_VALUE : Math.max(Integer.MIN_VALUE, Math.ceil(minimum));
            double last = maximum == null ? Integer.MAX_VALUE : Math.min(Integer.MAX_VALUE, Math.floor(maximum));
            if (first > last) {
                throw new IllegalArgumentException("Parameter bounds contain no valid integer");
            }
        }
        allowedValues = allowedValues.stream()
                .map(value -> checked("allowed value", value, type, minimum, maximum))
                .collect(Collectors.toUnmodifiableSet());
        if (defaultValue != null) {
            defaultValue = checked("default", defaultValue, type, minimum, maximum);
            checkAllowed("default", defaultValue, allowedValues);
        }
    }

    Object validate(String name, Object value) {
        var checked = checked(name, value, type, minimum, maximum);
        checkAllowed(name, checked, allowedValues);
        return checked;
    }

    private static Object checked(String name, Object value, ParameterType type, Double minimum, Double maximum) {
        if (!type.accepts(value)) {
            throw new IllegalArgumentException("Expected " + type + " for " + name);
        }
        if (value instanceof Number number && ((minimum != null && number.doubleValue() < minimum)
                || (maximum != null && number.doubleValue() > maximum))) {
            throw new IllegalArgumentException("Out of bounds: " + name);
        }
        return type == ParameterType.NUMBER ? ((Number) value).doubleValue() : value;
    }

    private static void checkAllowed(String name, Object value, Set<?> allowed) {
        if (!allowed.isEmpty() && !allowed.contains(value)) {
            throw new IllegalArgumentException("Value not allowed for " + name);
        }
    }
}
