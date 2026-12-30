package tr.edu.iyte.gradplatform.plugin.contract;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import tr.edu.iyte.gradplatform.model.DataType;

import static org.junit.jupiter.api.Assertions.*;

class PluginContractTest {

    @Test
    void identitiesAndVersionsHaveValueSemantics() {
        assertEquals(new PluginId("mock-engine"), new PluginId("mock-engine"));
        assertEquals("raster.prepare", new CapabilityId("raster.prepare").value());
        assertNotEquals(new PluginVersion("1.0.0"), new PluginVersion("1.0.1"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "invalid name", "invalid..name", "../path"})
    void rejectsMalformedNames(String name) {
        assertThrows(IllegalArgumentException.class, () -> new PluginId(name));
        assertThrows(IllegalArgumentException.class, () -> new CapabilityId(name));
        assertThrows(IllegalArgumentException.class,
                () -> new PortDefinition(name, PortDirection.INPUT, DataType.SOURCE_RASTER, true));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "1.0", "1.0.x", "1.0.0.0"})
    void rejectsMalformedVersions(String version) {
        assertThrows(IllegalArgumentException.class, () -> new PluginVersion(version));
    }

    @Test
    void portsRetainDirectionTypeAndRequiredFlag() {
        var input = new PortDefinition("sourceRaster", PortDirection.INPUT, DataType.SOURCE_RASTER, true);
        var output = new PortDefinition("preview", PortDirection.OUTPUT, DataType.DERIVED_RASTER, false);

        assertEquals("sourceRaster", input.name());
        assertEquals(PortDirection.INPUT, input.direction());
        assertEquals(DataType.SOURCE_RASTER, input.type());
        assertTrue(input.required());
        assertEquals(PortDirection.OUTPUT, output.direction());
        assertFalse(output.required());
    }

    @Test
    void portsRequireDirectionAndType() {
        assertThrows(NullPointerException.class, () -> new PortDefinition("input", null, DataType.SOURCE_RASTER, true));
        assertThrows(NullPointerException.class, () -> new PortDefinition("input", PortDirection.INPUT, null, true));
    }
}
