package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.List;
import java.util.Map;

public record OperationDefinition(String operationId, String label, Map<String, Object> preset,
                                  boolean basic, List<String> requiredBands, String inputPort,
                                  String outputPort, String displayType) {
    public OperationDefinition {
        preset = Map.copyOf(preset);
        requiredBands = List.copyOf(requiredBands);
        if (!operationId.matches("[A-Za-z][A-Za-z0-9]*([._-][A-Za-z0-9]+)*") || label.isBlank() || displayType.isBlank()) {
            throw new IllegalArgumentException("Invalid operation");
        }
    }
}
