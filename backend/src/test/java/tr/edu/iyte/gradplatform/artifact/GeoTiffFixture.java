package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.plugins.tiff.TIFFImageReadParam;

import static org.junit.jupiter.api.Assertions.*;

final class GeoTiffFixture {

    private GeoTiffFixture() {}

    static Path copyTo(Path directory) throws IOException {
        Path source = directory.resolve("green-red-nir.tif");
        try (var stream = GeoTiffFixture.class.getResourceAsStream("/fixtures/green-red-nir.tif")) {
            assertNotNull(stream);
            Files.copy(stream, source);
        }
        return source;
    }

    static String digest(Path source) throws IOException, NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
    }

    static IIOImage read(Path path) throws IOException {
        var reader = ImageIO.getImageReadersByFormatName("TIFF").next();
        try (var stream = ImageIO.createImageInputStream(path.toFile())) {
            reader.setInput(stream);
            var params = (TIFFImageReadParam) reader.getDefaultReadParam();
            params.setReadUnknownTags(true); // Keep the GDAL band descriptions and NoData.
            return reader.readAll(0, params);
        } finally {
            reader.dispose();
        }
    }

    static int inlineKey(int[] keys, int id) {
        // Four header words followed by four words per GeoKey.
        for (int i = 4; i < keys.length; i += 4) {
            if (keys[i] == id) {
                assertEquals(0, keys[i + 1]);
                assertEquals(1, keys[i + 2]);
                return keys[i + 3];
            }
        }
        return fail("Missing GeoKey " + id);
    }
}
