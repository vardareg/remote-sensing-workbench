package tr.edu.iyte.gradplatform.artifact;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static tr.edu.iyte.gradplatform.artifact.UnsupportedProduct.require;

/** Original compact SAFE. Member names are lookup keys, never filesystem arguments. */
final class SafeManifest {
    private static final Pattern BAND = Pattern.compile(".+/IMG_DATA/R(10|20|60)m/[^/]+_([A-Z0-9]+)_\\1m\\.jp2");
    private static final Pattern REPORT = Pattern.compile(
            "QI_DATA/(FORMAT_CORRECTNESS|GENERAL_QUALITY|GEOMETRIC_QUALITY|RADIOMETRIC_QUALITY|SENSOR_QUALITY)\\.xml");
    private final SafeXml metadata;
    private final ZipFile zip;
    private final String root;
    private final Map<String, String> digests = new HashMap<>();
    private final byte[] buffer = new byte[65536];

    SafeManifest(ZipFile zip) throws IOException {
        this.zip = zip;
        var first = zip.entries().nextElement().getName();
        root = first.substring(0, first.indexOf('/') + 1);
        require(root.matches("S2[ABC]_MSIL2A_\\d{8}T\\d{6}_N\\d{4}_R\\d{3}_T\\d{2}[A-Z]{3}_\\d{8}T\\d{6}\\.SAFE/"),
                "UNSUPPORTED_LEVEL");
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            var name = entries.nextElement().getName();
            require(name.startsWith(root), "MIXED_PRODUCT");
            var path = name.substring(root.length());
            require(path.matches("(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]+\\.(xml|jp2|jpg|png|xsd|html|xsl)")
                    || path.equals("manifest.safe") || path.matches("GRANULE/[^/]+/AUX_DATA/AUX_(CAMSFO|ECMWFT)"),
                    "UNSAFE_MEMBER");
        }
        var manifest = xml("manifest.safe", "XFDU");
        require(manifest.attr("version").endsWith("/msi/archive_l2a_user_product"), "UNSUPPORTED_LEVEL");
        metadata = manifest.one("metadataSection");
        var ids = new HashSet<String>();
        for (var data : manifest.one("dataObjectSection").children("dataObject")) {
            var stream = data.one("byteStream");
            var location = stream.one("fileLocation");
            String key = location.attr("href").substring(2);
            String id = data.attr("ID");
            require(location.attr("locatorType").equals("URL") && ids.add(id), "INVALID_MANIFEST");
            var band = BAND.matcher(key);
            if (band.matches()) {
                require(id.equals("IMG_DATA_Band_" + band.group(2) + "_" + band.group(1) + "m_Tile1_Data"),
                        "MIXED_PRODUCT");
            }
            var checksum = stream.one("checksum");
            String sha3 = checksum.text().toLowerCase(java.util.Locale.ROOT);
            require(checksum.attr("checksumName").equals("SHA3-256") && sha3.matches("[0-9a-f]{64}")
                    && digests.put(key, sha3) == null, "INVALID_MANIFEST");
            var entry = zip.getEntry(root + key);
            require(entry != null, key.contains("/IMG_DATA/") ? "MISSING_BAND" : "MISSING_MEMBER");
            require(entry.getSize() == Long.parseLong(stream.attr("size")), "MEMBER_MISMATCH");
        }
    }

    private SafeXml metadata(String id) {
        var matches = metadata.children("metadataObject").stream().filter(node -> node.attr("ID").equals(id)).toList();
        require(matches.size() == 1, "INVALID_MANIFEST");
        return matches.getFirst().one("metadataWrap").one("xmlData");
    }

    void checkIdentity(String platform, Instant start, Instant generation, String orbit, String relative) {
        var orbitInfo = metadata("measurementOrbitReference").one("orbitReference");
        require(metadata("platform").one("platform").value("number").equals(platform)
                && Instant.parse(metadata("acquisitionPeriod").one("acquisitionPeriod").value("startTime")).equals(start)
                && Instant.parse(metadata("processing").one("processing").attr("start")).equals(generation)
                && orbitInfo.value("orbitNumber").equals(orbit)
                && orbitInfo.value("relativeOrbitNumber").equals(relative), "MIXED_PRODUCT");
    }

    String productId() {
        return root.substring(0, root.length() - 1);
    }

    ZipEntry member(String key) {
        require(digests.containsKey(key), "INVALID_MANIFEST");
        return zip.getEntry(root + key);
    }

    String digest(String key) {
        return digests.get(key);
    }

    SafeXml xml(String key, String tag) throws IOException {
        var entry = zip.getEntry(root + key);
        require(entry != null && entry.getSize() <= 1048576, "INVALID_METADATA");
        require(key.equals("manifest.safe") || digests.containsKey(key), "INVALID_MANIFEST");
        var bytes = new ByteArrayOutputStream((int) entry.getSize());
        verifyEntry(entry, digests.get(key), bytes);
        return SafeXml.read(bytes.toByteArray(), tag);
    }

    interface GridCheck {
        void verify(String key) throws IOException;
    }

    private static boolean auxiliary(String key, String granule, String strip, String tile) {
        if (key.startsWith(strip)) {
            String name = key.substring(strip.length());
            return name.equals("MTD_DS.xml") || REPORT.matcher(name).matches();
        }
        if (!key.startsWith(granule)) return false;
        String name = key.substring(granule.length());
        return name.equals("MTD_TL.xml") || REPORT.matcher(name).matches() || name.equals("QI_DATA/L2A_QUALITY.xml")
                || name.equals("QI_DATA/" + tile + "_PVI.jp2") || name.matches("AUX_DATA/AUX_(CAMSFO|ECMWFT)")
                || name.matches("QI_DATA/MSK_((CLDPRB|SNWPRB)_(20|60)m|CLASSI_B00|(DETFOO|QUALIT)_B(0[1-9]|1[0-2]|8A))\\.jp2");
    }

    void validateLayout(String granule, String strip, String tile, Set<String> images) {
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            String key = entries.nextElement().getName().substring(root.length());
            boolean extra = key.equals("manifest.safe") || key.equals(productId().replace(".SAFE", "-ql.jpg"))
                    || key.matches("HTML/(banner_[123]\\.png|star_bg\\.jpg)")
                    || key.matches("rep_info/S2_(PDI_Level-2A_(Datastrip|Tile)_Metadata|User_Product_Level-2A_Metadata)\\.xsd");
            require(extra || digests.containsKey(key), "INVALID_MANIFEST");
            require(extra || images.contains(key) || key.equals("MTD_MSIL2A.xml") || key.equals("INSPIRE.xml")
                    || key.equals("HTML/UserProduct_index.html") || key.equals("HTML/UserProduct_index.xsl")
                    || auxiliary(key, granule, strip, tile), "MIXED_PRODUCT");
        }
    }

    /** Stream every CRC and declared SHA3. Only the current checked JP2 is materialized. */
    void verify(Set<String> selected, Path local, GridCheck check) throws IOException {
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            String key = entry.getName().substring(root.length());
            boolean materialize = selected.contains(key);
            if (materialize) require(entry.getSize() <= (256L << 20), "ZIP_LIMIT");
            try (var out = materialize ? Files.newOutputStream(local, CREATE_NEW) : OutputStream.nullOutputStream()) {
                verifyEntry(entry, digests.get(key), out);
            }
            if (materialize) {
                check.verify(key);
                Files.delete(local);
            }
        }
    }

    private void verifyEntry(ZipEntry entry, String expected, OutputStream output) throws IOException {
        var crc = new CRC32();
        var sha = sha3();
        long size = 0;
        try (var input = zip.getInputStream(entry)) {
            byte[] head = input.readNBytes(512);
            var magic = HexFormat.of().formatHex(head, 0, Math.min(6, head.length));
            require(!magic.startsWith("504b") && !magic.startsWith("1f8b") && !magic.startsWith("377abcaf271c")
                    && !magic.startsWith("52617221") && !(head.length > 262
                    && new String(head, 257, 5, java.nio.charset.StandardCharsets.US_ASCII).equals("ustar")),
                    "UNSAFE_MEMBER");
            if (entry.getName().endsWith(".jp2")) require(magic.equals("0000000c6a50"), "INVALID_BAND");
            crc.update(head);
            sha.update(head);
            output.write(head);
            size += head.length;
            for (int n; (n = input.read(buffer)) != -1;) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Inspection interrupted");
                crc.update(buffer, 0, n);
                sha.update(buffer, 0, n);
                output.write(buffer, 0, n);
                size += n;
            }
        }
        require(size == entry.getSize() && crc.getValue() == entry.getCrc()
                && (expected == null || expected.equals(HexFormat.of().formatHex(sha.digest()))), "MEMBER_MISMATCH");
    }

    private static MessageDigest sha3() {
        try {
            return MessageDigest.getInstance("SHA3-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
