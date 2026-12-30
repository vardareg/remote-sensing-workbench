package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.*;

class ParameterSchemaTest {
    private final ParameterSchema schema = new ParameterSchema(Map.of(
            "index", new ParameterDefinition(ParameterType.STRING, true, null, Set.of("NDVI", "NDWI"), null, null),
            "band", new ParameterDefinition(ParameterType.INTEGER, false, 1, Set.of(), 1.0, 4.0),
            "scale", new ParameterDefinition(ParameterType.NUMBER, false, null, Set.of(), 0.0, 1.0),
            "preview", new ParameterDefinition(ParameterType.BOOLEAN, false, false, Set.of(), null, null)));

    @Test
    void resolvesDefaultsAndOmitsAbsentOptionalValues() {
        var values = schema.resolve(Map.of("index", "NDVI"));
        assertEquals(Map.of("index", "NDVI", "band", 1, "preview", false), values);
        assertThrows(UnsupportedOperationException.class, values::clear);
    }

    @Test
    void validationUsesInvocationDefaultsAndReportsIndependentViolationsInOrder() {
        assertTrue(schema.validationErrors(Map.of("index", "NDVI")).isEmpty());
        var errors = schema.validationErrors(Map.of("index", "other", "band", 5, "preview", 1));
        assertEquals(List.of("band", "index", "preview"), errors.keySet().stream().toList());
        assertThrows(UnsupportedOperationException.class, errors::clear);
    }

    @Test
    void acceptsOverridesAndInclusiveBounds() {
        var supplied = Map.of("index", "NDWI", "band", 4, "preview", true, "scale", 0.0);
        assertEquals(supplied, schema.resolve(supplied));
        var number = new ParameterDefinition(ParameterType.NUMBER, false, 1, Set.of(1.0), 0.0, 1.0);
        assertEquals(1.0, number.defaultValue());
        assertEquals(1.0, number.validate("scale", 1));
    }

    static Stream<Map<String, ?>> invalidParameters() {
        var explicitNull = new HashMap<String, Object>();
        explicitNull.put("index", "NDVI");
        explicitNull.put("band", null);
        return Stream.of(Map.of(), Map.of("index", "NDVI", "extra", true), Map.of("index", "unknown"),
                Map.of("index", 1), Map.of("index", "NDVI", "band", 1.5), Map.of("index", "NDVI", "band", 0),
                Map.of("index", "NDVI", "band", 5), Map.of("index", "NDVI", "preview", "true"),
                Map.of("index", "NDVI", "scale", Double.NaN), Map.of("index", "NDVI", "scale", 1.1), explicitNull);
    }

    @ParameterizedTest
    @MethodSource("invalidParameters")
    void rejectsMissingUnknownAndInvalidParameters(Map<String, ?> parameters) {
        assertThrows(IllegalArgumentException.class, () -> schema.resolve(parameters));
        assertFalse(schema.validationErrors(parameters).isEmpty());
    }

    @Test
    void integerBoundsMustContainAtLeastOneRepresentableValue() {
        assertThrows(IllegalArgumentException.class,
                () -> new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), 0.1, 0.9));
        assertThrows(IllegalArgumentException.class,
                () -> new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), Integer.MAX_VALUE + 1.0, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), null, Integer.MIN_VALUE - 1.0));

        var single = new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), -1.9, -0.1);
        assertEquals(-1, single.validate("offset", -1));
    }

    @Test
    void rejectsInconsistentDeclarations() {
        assertThrows(IllegalArgumentException.class,
                () -> new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), 2.0, 1.0));
        assertThrows(IllegalArgumentException.class,
                () -> new ParameterDefinition(ParameterType.INTEGER, false, 0, Set.of(), 1.0, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ParameterDefinition(ParameterType.STRING, false, "x", Set.of("y"), null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ParameterDefinition(ParameterType.STRING, false, null, Set.of(1), null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ParameterDefinition(ParameterType.BOOLEAN, false, null, Set.of(), 0.0, null));
    }

    @Test
    void snapshotsDefinitionsAndAllowedValues() {
        var choices = new HashSet<>(Set.of("NDVI"));
        var definitions = new HashMap<String, ParameterDefinition>();
        definitions.put("index", new ParameterDefinition(ParameterType.STRING, true, null, choices, null, null));
        var snapshot = new ParameterSchema(definitions);
        definitions.clear();
        choices.add("NDWI");
        assertThrows(IllegalArgumentException.class, () -> snapshot.resolve(Map.of("index", "NDWI")));
        assertThrows(UnsupportedOperationException.class, snapshot.definitions()::clear);
        assertThrows(UnsupportedOperationException.class, snapshot.definitions().get("index").allowedValues()::clear);
    }
}
