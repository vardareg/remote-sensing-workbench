package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.Arrays;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import tr.edu.iyte.gradplatform.model.DataType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class TypeCompatibilityServiceTest {

    private final TypeCompatibilityService service = new TypeCompatibilityService();

    static Stream<Arguments> typePairs() {
        return Arrays.stream(DataType.values()).flatMap(source ->
                Arrays.stream(DataType.values()).map(target -> Arguments.of(source, target)));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("typePairs")
    void acceptsOnlyExactMatches(DataType source, DataType target) {
        assertEquals(source.equals(target), service.isCompatible(source, target));
    }

    @Test
    void missingTypesNeverMatch() {
        assertFalse(service.isCompatible(null, DataType.SOURCE_RASTER));
        assertFalse(service.isCompatible(DataType.SOURCE_RASTER, null));
        assertFalse(service.isCompatible(null, null));
    }
}
