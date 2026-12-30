package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

class SafeManifestTest {
    private static final String ROOT = "S2B_MSIL2A_20250526T085559_N0511_R007_T35SMC_20250526T112954.SAFE/";
    private static final Instant START = Instant.parse("2025-05-26T08:55:59.024Z");
    private static final Instant GENERATED = Instant.parse("2025-05-26T11:29:54Z");

    @TempDir Path dir;

    // These fixtures exercise the SAFE layer after the container checks.
    private ZipFile zip(String id, String key) throws IOException {
        String metadata = """
                <XFDU version="esa/safe/sentinel/1.1/sentinel-2/msi/archive_l2a_user_product">
                <metadataSection>
                <metadataObject ID="platform"><metadataWrap><xmlData>
                <platform><number>2B</number></platform></xmlData></metadataWrap></metadataObject>
                <metadataObject ID="acquisitionPeriod"><metadataWrap><xmlData>
                <acquisitionPeriod><startTime>%s</startTime></acquisitionPeriod></xmlData></metadataWrap></metadataObject>
                <metadataObject ID="measurementOrbitReference"><metadataWrap><xmlData><orbitReference>
                <orbitNumber>042933</orbitNumber><relativeOrbitNumber>007</relativeOrbitNumber>
                </orbitReference></xmlData></metadataWrap></metadataObject>
                <metadataObject ID="processing"><metadataWrap><xmlData><processing start="%s"/>
                </xmlData></metadataWrap></metadataObject>
                </metadataSection>
                <dataObjectSection><dataObject ID="%s"><byteStream size="4">
                <fileLocation href="./%s" locatorType="URL"/>
                <checksum checksumName="SHA3-256">%s</checksum></byteStream></dataObject></dataObjectSection>
                </XFDU>
                """.formatted(START, GENERATED, id, key, "a".repeat(64));
        var file = dir.resolve("control.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new ZipEntry(ROOT + "manifest.safe"));
            out.write(metadata.getBytes(UTF_8));
            out.putNextEntry(new ZipEntry(ROOT + key));
            out.write("<x/>".getBytes(UTF_8));
        }
        return new ZipFile(file.toFile());
    }

    @Test
    void manifestIdentityMustAgreeWithProductAndGranule() throws Exception {
        try (var zip = zip("metadata", "MTD_MSIL2A.xml")) {
            var safe = new SafeManifest(zip);
            safe.checkIdentity("2B", START, GENERATED, "042933", "007");
            assertThatThrownBy(() -> safe.checkIdentity("2B", START.plusMillis(1), GENERATED, "042933", "007"))
                    .isInstanceOf(UnsupportedProduct.class).hasMessage("MIXED_PRODUCT");
            assertThatThrownBy(() -> safe.checkIdentity("2B", START, GENERATED, "042934", "007"))
                    .isInstanceOf(UnsupportedProduct.class).hasMessage("MIXED_PRODUCT");
            assertThatThrownBy(() -> safe.xml("MTD_MSIL2A.xml", "x"))
                    .isInstanceOf(UnsupportedProduct.class).hasMessage("MEMBER_MISMATCH");
        }
    }

    @Test
    void anImageCannotBorrowTheIdentityOfAnotherBand() throws Exception {
        try (var zip = zip("IMG_DATA_Band_B04_10m_Tile1_Data", "GRANULE/G/IMG_DATA/R10m/T35SMC_20250526T085559_B08_10m.jp2")) {
            assertThatThrownBy(() -> new SafeManifest(zip))
                    .isInstanceOf(UnsupportedProduct.class).hasMessage("MIXED_PRODUCT");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GRANULE/G/QI_DATA/foreign.jp2", "GRANULE/G/AUX_DATA/MTD_TL.xml",
            "DATASTRIP/D/OTHER/MTD_DS.xml", "GRANULE/G/QI_DATA/T35SMC_20250615T085559_PVI.jp2"})
    void noExtraProductsUnderAuxiliaryDirectories(String member) throws Exception {
        try (var zip = zip("unrelated", member)) {
            var safe = new SafeManifest(zip);
            assertThatThrownBy(() -> safe.validateLayout("GRANULE/G/", "DATASTRIP/D/", "T35SMC_20250526T085559", Set.of()))
                    .isInstanceOf(UnsupportedProduct.class).hasMessage("MIXED_PRODUCT");
        }
    }
}
