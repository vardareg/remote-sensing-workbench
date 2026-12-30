package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.TreeSet;
import java.util.Map;

public record ParameterSchema(Map<String, ParameterDefinition> definitions) {
    public ParameterSchema {
        definitions = Map.copyOf(definitions);
        if (definitions.keySet().stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("Parameter names cannot be blank");
        }
    }

    public Map<String, Object> resolve(Map<String, ?> supplied) {
        var effective = new HashMap<String, Object>();
        for (var name : names(supplied)) {
            var value = resolveParameter(name, supplied);
            if (value != null) {
                effective.put(name, value);
            }
        }
        return Map.copyOf(effective);
    }

    /** Report all violations in name order using the same rules as invocation. */
    public Map<String, String> validationErrors(Map<String, ?> supplied) {
        var errors = new LinkedHashMap<String, String>();
        for (var name : names(supplied)) {
            try {
                resolveParameter(name, supplied);
            } catch (IllegalArgumentException error) {
                errors.put(name, error.getMessage());
            }
        }
        return Collections.unmodifiableMap(errors);
    }

    private TreeSet<String> names(Map<String, ?> supplied) {
        var names = new TreeSet<>(definitions.keySet());
        names.addAll(supplied.keySet());
        return names;
    }

    private Object resolveParameter(String name, Map<String, ?> supplied) {
        var definition = definitions.get(name);
        if (definition == null) {
            throw new IllegalArgumentException("Unknown parameter: " + name);
        }
        if (supplied.containsKey(name)) {
            return definition.validate(name, supplied.get(name));
        }
        if (definition.required() && definition.defaultValue() == null) {
            throw new IllegalArgumentException("Missing required parameter: " + name);
        }
        return definition.defaultValue();
    }
}
