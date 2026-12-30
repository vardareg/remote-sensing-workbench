package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.*;

class SafeTarTest {
    @TempDir Path directory;
    private static final ProductLimits LIMITS = new ProductLimits(4096, 2, 8, 0);

    private static byte[] entry(String name, char type) {
        var data = new byte[2048];
        put(data, 0, name);
        put(data, 124, "00000000005\0");
        Arrays.fill(data, 148, 156, (byte) 32);
        data[156] = (byte) type;
        put(data, 257, "ustar\00000");
        int sum = 0;
        for (byte b : data) sum += Byte.toUnsignedInt(b);
        put(data, 148, String.format(Locale.ROOT, "%06o\0 ", sum));
        put(data, 512, "hello");
        return data;
    }

    private static void put(byte[] data, int start, String text) {
        System.arraycopy(text.getBytes(US_ASCII), 0, data, start, text.length());
    }

    private SafeTar open(byte[] bytes, ProductLimits limits) throws IOException {
        return SafeTar.open(Files.write(directory.resolve("bundle.tar"), bytes), limits);
    }

    @Test
    void acceptsOnlyBoundedPayloadsAndChecksEveryRead() throws Exception {
        var data = entry("A.TIF", '0');
        try (var tar = open(data, LIMITS)) {
            assertThat(tar.metadata("A.TIF")).isEqualTo("hello".getBytes(US_ASCII));
            assertThatThrownBy(() -> tar.copy("A.TIF", "0".repeat(128), OutputStream.nullOutputStream()))
                    .isInstanceOf(UnsupportedProduct.class).hasMessage("INVALID_CHECKSUM");
        }
        for (var limit : new ProductLimits[]{new ProductLimits(1024, 2, 8, 0),
                new ProductLimits(4096, 2, 4, 0)}) {
            assertThatThrownBy(() -> open(data, limit)).isInstanceOf(UnsupportedProduct.class);
        }
    }

    @Test
    void rejectsAliasesLinksExtensionOverridesDuplicatesAndHiddenBytes() {
        for (String name : new String[]{"../A.TIF", "A/B.TIF", "A\\B.TIF", "/A.TIF", "A.tar.gz", "A\0B.TIF"}) {
            assertThatThrownBy(() -> open(entry(name, '0'), LIMITS)).isInstanceOf(UnsupportedProduct.class);
        }
        for (char type : "1234567gxLK".toCharArray()) {
            assertThatThrownBy(() -> open(entry("././@PaxHeader", type), LIMITS)).isInstanceOf(UnsupportedProduct.class);
        }
        for (int offset : new int[]{0, 124, 148, 517, 1024, 2047}) {
            var data = entry("A.TIF", '0');
            data[offset]++;
            assertThatThrownBy(() -> open(data, LIMITS)).isInstanceOf(UnsupportedProduct.class);
        }
        var data = entry("A.TIF", '0');
        assertThatThrownBy(() -> open(Arrays.copyOf(data, 1536), LIMITS)).isInstanceOf(UnsupportedProduct.class);
        var duplicate = Arrays.copyOf(data, 3072);
        System.arraycopy(data, 0, duplicate, 1024, 1024);
        assertThatThrownBy(() -> open(duplicate, LIMITS)).hasMessage("UNSAFE_MEMBER");
        System.arraycopy(entry("B.TIF", '0'), 0, duplicate, 1024, 1024);
        assertThatThrownBy(() -> open(duplicate, new ProductLimits(4096, 1, 20, 0))).hasMessage("TAR_LIMIT");
    }
}
