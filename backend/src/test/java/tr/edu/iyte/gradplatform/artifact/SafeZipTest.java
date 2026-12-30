package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class SafeZipTest {
    @TempDir Path root;
    private final ProductLimits limits = new ProductLimits(4096, 2, 16, 1);
    private static final String FOLDER = "S2B_MSIL2A_20250526T085559_N0511_R007_T35SMC_20250526T112954.SAFE/";

    private Path zip(String... names) throws IOException {
        Path file = root.resolve("original.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(file))) {
            byte[] content = new byte[8];
            var crc = new CRC32();
            crc.update(content);
            for (String name : names) {
                var entry = new ZipEntry(name);
                entry.setSize(content.length);
                entry.setCrc(crc.getValue());
                entry.setMethod(ZipEntry.STORED);
                out.putNextEntry(entry);
                out.write(content);
                out.closeEntry();
            }
        }
        return file;
    }

    @Test
    void exactCountAndByteLimits() throws Exception {
        var file = zip("a/b", "a/c");
        try (var safe = SafeZip.open(file, limits)) {
            assertEquals(2, safe.size());
        }
        for (var limit : new ProductLimits[]{new ProductLimits(4096, 1, 16, 1),
                new ProductLimits(4096, 2, 15, 1), new ProductLimits(Files.size(file) - 1, 2, 16, 1)}) {
            assertThrows(UnsupportedProduct.class, () -> SafeZip.open(file, limit));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"../a", "/absolute", "a/../b", "file:/b", "a\\b", "a//b", "a/.", "a/./b"})
    void invalidNames(String name) {
        assertThrows(UnsupportedProduct.class, () -> SafeZip.open(zip(name), limits));
    }

    @Test
    void rejectAliasesMixedRootsAndNestedArchives() throws Exception {
        assertThrows(UnsupportedProduct.class, () -> SafeZip.open(zip("a/b", "a/B"), limits));
        try (var mixed = SafeZip.open(zip(FOLDER + "a.xml", "other/b.xml"), limits)) {
            assertEquals("MIXED_PRODUCT", assertThrows(UnsupportedProduct.class, () -> new SafeManifest(mixed)).getMessage());
        }
        try (var nested = SafeZip.open(zip(FOLDER + "nested.zip"), limits)) {
            assertEquals("UNSAFE_MEMBER", assertThrows(UnsupportedProduct.class, () -> new SafeManifest(nested)).getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"symlink", "localName", "overlap", "encryption", "trailing", "truncated"})
    void conflictingOrDangerousHeaders(String fault) throws Exception {
        var file = zip("test/data.xml");
        var bytes = Files.readAllBytes(file);
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int index = buffer.getInt(bytes.length - 6);
        switch (fault) {
            case "symlink" -> buffer.putShort(index + 40, (short) 0120777);
            case "localName" -> buffer.put(30, (byte) '.');
            case "overlap" -> buffer.putInt(index + 42, 1);
            case "encryption" -> buffer.putShort(index + 8, (short) 1);
            case "trailing" -> bytes = java.util.Arrays.copyOf(bytes, bytes.length + 1);
            case "truncated" -> bytes = java.util.Arrays.copyOf(bytes, bytes.length - 1);
        }
        Files.write(file, bytes);
        assertThrows(UnsupportedProduct.class, () -> SafeZip.open(file, limits));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///no-file'>]><x>&e;</x>",
            "<x xmlns:i='http://www.w3.org/2001/XInclude'><i:include href='local'/></x>",
            "<x><fileLocation href='https://example.invalid'/></x>",
            "<x><fileLocation href='./../remote'/></x>"
    })
    void noExternalOrAmbiguousMetadata(String xml) {
        assertThrows(UnsupportedProduct.class, () -> SafeXml.read(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8), "x"));
    }

    @Test
    void ambiguousMetadata() {
        var xml = SafeXml.read("<x><a/><a/></x>".getBytes(java.nio.charset.StandardCharsets.UTF_8), "x");
        assertThrows(UnsupportedProduct.class, () -> xml.one("a"));
    }
}
