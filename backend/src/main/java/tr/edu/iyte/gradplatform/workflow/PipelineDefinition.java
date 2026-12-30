package tr.edu.iyte.gradplatform.workflow;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** Reusable graph data. Contract resolution and topology checks belong to workflow validation. */
public record PipelineDefinition(
        String id,
        @JsonDeserialize(using = RevisionDeserializer.class) long revision,
        String name,
        Map<String, Object> parameters,
        List<PipelineStage> stages,
        List<PipelineEdge> edges,
        List<PipelineInput> inputs,
        List<PipelineResult> results
) implements WorkflowObject {
    public PipelineDefinition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        parameters = copyParameters(parameters);
        stages = List.copyOf(stages);
        edges = List.copyOf(edges);
        inputs = List.copyOf(inputs);
        results = List.copyOf(results);
    }

    // A fractional edit base must never be truncated to an existing revision.
    public static final class RevisionDeserializer extends ValueDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Long.class, "Expected an integer revision");
            }
            return parser.getLongValue();
        }
    }

    // Keep only immutable JSON scalars supported by the plugin parameter model.
    static Map<String, Object> copyParameters(Map<String, Object> parameters) {
        var copy = Map.copyOf(parameters);
        copy.forEach((name, value) -> {
            if (!(value instanceof String || value instanceof Boolean || value instanceof Integer
                    || value instanceof Double number && Double.isFinite(number))) {
                throw new IllegalArgumentException("Unsupported parameter value for " + name);
            }
        });
        return copy;
    }
}
