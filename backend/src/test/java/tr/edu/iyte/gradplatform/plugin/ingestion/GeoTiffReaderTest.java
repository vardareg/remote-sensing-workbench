package tr.edu.iyte.gradplatform.plugin.ingestion;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static javax.imageio.plugins.tiff.BaselineTIFFTagSet.*;
import static javax.imageio.plugins.tiff.GeoTIFFTagSet.TAG_GEO_KEY_DIRECTORY;
import static org.junit.jupiter.api.Assertions.*;

class GeoTiffReaderTest {
    private ByteBuffer fixture;

    @BeforeEach
    void loadFixture() throws IOException {
        try (var input = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            assertNotNull(input);
            fixture = ByteBuffer.wrap(input.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    @Test
    void rejectsContradictoryAngularUnits() {
        fixture.putShort(key(2054) + 6, (short) 9101); // radians
        assertInvalid();
    }

    @Test
    void rejectsConflictingGeographicKeys() {
        fixture.putShort(key(2054), (short) 2048);
        assertInvalid();
    }

    @Test
    void rejectsStripThatPointsIntoTheDirectory() {
        fixture.putInt(field(TAG_STRIP_OFFSETS) + 8, fixture.getInt(4));
        assertInvalid();
    }

    @Test
    void rejectsNonTopLeftOrientation() {
        int entry = field(TAG_PLANAR_CONFIGURATION);
        fixture.putShort(entry, (short) TAG_ORIENTATION);
        fixture.putShort(entry + 8, (short) ORIENTATION_ROW_0_BOTTOM_COLUMN_0_LEFT);
        assertInvalid();
    }

    @Test
    void rejectsInvalidBandDepthEvenWhenImageIoExpandsToShorts() {
        int bits = fixture.getInt(field(TAG_BITS_PER_SAMPLE) + 8);
        for (int i = 0; i < 3; i++) {
            fixture.putShort(bits + 2 * i, (short) 15);
        }
        assertInvalid();
    }

    private void assertInvalid() {
        assertThrows(InvalidGeoTiffException.class, () -> GeoTiffReader.inspect(fixture.array()));
    }

    private int field(int tag) {
        int directory = fixture.getInt(4);
        for (int i = 0; i < fixture.getShort(directory); i++) {
            int entry = directory + 2 + 12 * i;
            if (Short.toUnsignedInt(fixture.getShort(entry)) == tag) {
                return entry;
            }
        }
        return fail("No TIFF field " + tag);
    }

    private int key(int id) {
        int start = fixture.getInt(field(TAG_GEO_KEY_DIRECTORY) + 8);
        for (int i = 1; i <= fixture.getShort(start + 6); i++) {
            if (fixture.getShort(start + 8 * i) == id) {
                return start + 8 * i;
            }
        }
        return fail("No GeoKey " + id);
    }
}
