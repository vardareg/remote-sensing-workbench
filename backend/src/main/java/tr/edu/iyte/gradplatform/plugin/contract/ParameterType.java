package tr.edu.iyte.gradplatform.plugin.contract;

public enum ParameterType {
    STRING,
    BOOLEAN,
    INTEGER,
    NUMBER;

    boolean accepts(Object value) {
        return switch (this) {
            case STRING -> value instanceof String;
            case BOOLEAN -> value instanceof Boolean;
            case INTEGER -> value instanceof Integer;
            case NUMBER -> value instanceof Integer || (value instanceof Double d && Double.isFinite(d));
        };
    }
}
