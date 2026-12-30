package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static tr.edu.iyte.gradplatform.artifact.UnsupportedProduct.require;

/** EarthExplorer C2. The STAC URLs are inert identifiers, never GDAL inputs. */
final class LandsatManifest {
    private static final String INVALID = "INVALID_METADATA";
    private static final String MIXED = "MIXED_PRODUCT";
    private static final Pattern NAME = Pattern.compile(
            "(LC0[89]_L2S[PR]_\\d{6}_\\d{8}_\\d{8}_02_T[12])_(MTL\\.(?:txt|xml|json)|ANG\\.txt|"
            + "(?:SR|ST)_stac\\.json|thumb_(?:large|small)\\.jpeg|"
            + "(?:SR_B[1-7]|QA_PIXEL|QA_RADSAT|SR_QA_AEROSOL|ST_(?:B10|ATRAN|CDIST|DRAD|EMIS|EMSD|QA|TRAD|URAD))\\.TIF)");
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final String ROOT = "LANDSAT_METADATA_FILE";
    private static final List<String> ASSETS = List.of("coastal", "blue", "green", "red", "nir08", "swir16", "swir22");
    final String id;
    final Instant acquired;
    final String baseline;
    final RasterGrid grid;
    final Map<String, String> hashes = new HashMap<>();
    private final JsonNode contents;
    private final JsonNode calibration;
    private final Map<String, SafeTar.Member> members;

    static LandsatManifest read(SafeTar tar) throws IOException {
        try {
            return new LandsatManifest(tar);
        } catch (tools.jackson.core.JacksonException | java.time.DateTimeException | IllegalArgumentException
                 | ArithmeticException malformed) {
            throw new UnsupportedProduct(INVALID);
        }
    }

    private LandsatManifest(SafeTar tar) throws IOException {
        members = tar.members();
        String prefix = null;
        for (String name : members.keySet()) {
            var match = NAME.matcher(name);
            require(match.matches(), "UNSAFE_MEMBER");
            if (prefix == null) prefix = match.group(1);
            require(prefix.equals(match.group(1)), MIXED);
            require(!prefix.contains("_L2SR_") || !match.group(2).startsWith("ST_"), MIXED);
        }
        id = prefix;
        String[] parts = id.split("_");
        var mtl = JSON.readTree(tar.metadata(file("MTL.json"))).path(ROOT);
        checkCopies(mtl, tar);
        contents = mtl.path("PRODUCT_CONTENTS");
        var record = mtl.path("LEVEL2_PROCESSING_RECORD");
        var image = mtl.path("IMAGE_ATTRIBUTES");
        calibration = mtl.path("LEVEL2_SURFACE_REFLECTANCE_PARAMETERS");
        for (var group : List.of(contents, record)) {
            expect(group, "LANDSAT_PRODUCT_ID", id);
            expect(group, "PROCESSING_LEVEL", parts[1]);
            expect(group, "OUTPUT_FORMAT", "GEOTIFF");
        }
        expect(contents, "COLLECTION_NUMBER", "02");
        expect(contents, "COLLECTION_CATEGORY", parts[6]);
        expect(contents, "FILE_NAME_METADATA_ODL", file("MTL.txt"));
        expect(contents, "FILE_NAME_METADATA_XML", file("MTL.xml"));
        expect(image, "SPACECRAFT_ID", "LANDSAT_" + id.charAt(3));
        expect(image, "SENSOR_ID", "OLI_TIRS");
        expect(image, "WRS_TYPE", "2");
        int path = integer(image, "WRS_PATH"), row = integer(image, "WRS_ROW");
        require(path >= 1 && path <= 233 && row >= 1 && row <= 248
                && parts[2].equals(String.format(Locale.ROOT, "%03d%03d", path, row)), MIXED);
        var date = LocalDate.parse(parts[3], DateTimeFormatter.BASIC_ISO_DATE);
        expect(image, "DATE_ACQUIRED", date.toString());
        acquired = Instant.parse(date + "T" + value(image, "SCENE_CENTER_TIME"));
        var generated = Instant.parse(value(record, "DATE_PRODUCT_GENERATED"));
        require(!generated.isBefore(acquired) && generated.toString().startsWith(
                LocalDate.parse(parts[4], DateTimeFormatter.BASIC_ISO_DATE).toString()), MIXED);
        String software = value(record, "PROCESSING_SOFTWARE_VERSION");
        String algorithm = value(record, "ALGORITHM_SOURCE_SURFACE_REFLECTANCE");
        require(software.matches("LPGS_[0-9.]+") && algorithm.matches("LaSRC_[0-9.]+"), INVALID);
        baseline = software + " / " + algorithm;
        var sr = catalogue(tar, "SR");
        grid = grid(mtl.path("PROJECTION_ATTRIBUTES"), sr.path("properties"));
        if (members.containsKey(file("ST_stac.json"))) catalogue(tar, "ST");
        for (String name : members.keySet()) {
            require(name.endsWith("_stac.json") || hashes.containsKey(name), "INVALID_CHECKSUM");
        }
        for (String code : List.of("SR_B4", "SR_B5", "QA_PIXEL", "QA_RADSAT")) {
            require(members.containsKey(file(code + ".TIF")), "MISSING_LANDSAT_BAND");
        }
    }

    // Reject contradictory ODL, XML and JSON fields. Do not flatten Level-1 and Level-2 calibration.
    private void checkCopies(JsonNode mtl, SafeTar tar) throws IOException {
        var xml = SafeXml.read(tar.metadata(file("MTL.xml")), ROOT);
        String text = new String(tar.metadata(file("MTL.txt")), StandardCharsets.US_ASCII);
        var lines = text.lines().map(String::strip).iterator();
        require(lines.hasNext() && lines.next().equals("GROUP = " + ROOT), INVALID);
        var seen = new java.util.HashSet<String>();
        while (lines.hasNext()) {
            String line = lines.next();
            if (line.equals("END_GROUP = " + ROOT)) {
                require(lines.hasNext() && lines.next().equals("END") && !lines.hasNext()
                        && seen.size() == mtl.size(), INVALID);
                return;
            }
            require(line.startsWith("GROUP = "), INVALID);
            String group = line.substring(8);
            require(seen.add(group) && mtl.path(group).isObject(), INVALID);
            var section = xml.one(group);
            var keys = new java.util.HashSet<String>();
            while (true) {
                require(lines.hasNext(), INVALID);
                String field = lines.next();
                if (field.equals("END_GROUP = " + group)) break;
                String[] pair = field.split(" = ", 2);
                require(pair.length == 2 && keys.add(pair[0]), INVALID);
                String expected = section.value(pair[0]);
                require(pair[1].equals(expected) || pair[1].equals("\"" + expected + "\""), MIXED);
                expect(mtl.path(group), pair[0], expected);
            }
            require(keys.size() == mtl.path(group).size(), INVALID);
        }
        throw new UnsupportedProduct(INVALID);
    }

    private JsonNode catalogue(SafeTar tar, String kind) throws IOException {
        var doc = JSON.readTree(tar.metadata(file(kind + "_stac.json")));
        expect(doc, "collection", "landsat-c2l2-" + kind.toLowerCase(Locale.ROOT));
        expect(doc, "id", file(kind));
        var props = doc.path("properties");
        expect(props, "platform", "LANDSAT_" + id.charAt(3));
        require(Instant.parse(value(props, "datetime")).equals(acquired), MIXED);
        var assets = doc.path("assets");
        require(assets.isObject(), INVALID);
        for (var e : assets.properties()) {
            if (e.getKey().equals("index")) continue;
            var asset = e.getValue();
            String href = value(asset, "href");
            String name = href.substring(href.lastIndexOf('/') + 1);
            require(href.endsWith("/" + id + "/" + name) && NAME.matcher(name).matches()
                    && name.startsWith(id + "_") && !name.endsWith("_stac.json"), MIXED);
            if (name.matches(".+_SR_B[1-7]\\.TIF")) {
                require(kind.equals("SR") && e.getKey().equals(ASSETS.get(name.charAt(name.length() - 5) - '1')), MIXED);
            }
            if (name.endsWith("_QA_PIXEL.TIF")) require(e.getKey().equals("qa_pixel"), MIXED);
            if (name.endsWith("_QA_RADSAT.TIF")) require(e.getKey().equals("qa_radsat"), MIXED);
            String hash = value(asset, "file:checksum");
            require(hash.matches("1340[0-9a-f]{128}"), "INVALID_CHECKSUM");
            String previous = hashes.put(name, hash.substring(4));
            require(previous == null || previous.equals(hash.substring(4)), "INVALID_CHECKSUM");
        }
        return doc;
    }

    private RasterGrid grid(JsonNode p, JsonNode props) {
        expect(p, "MAP_PROJECTION", "UTM");
        expect(p, "DATUM", "WGS84");
        expect(p, "ELLIPSOID", "WGS84");
        expect(p, "ORIENTATION", "NORTH_UP");
        int zone = integer(p, "UTM_ZONE"), epsg = gridInteger(props.path("proj:epsg"));
        int w = integer(p, "REFLECTIVE_SAMPLES"), h = integer(p, "REFLECTIVE_LINES");
        require(zone >= 1 && zone <= 60 && (epsg == 32600 + zone || epsg == 32700 + zone)
                && w > 0 && h > 0 && w <= WindowTiff.MAX_EDGE && h <= WindowTiff.MAX_EDGE
                && integer(p, "GRID_CELL_SIZE_REFLECTIVE") == 30, "INVALID_GRID");
        // MTL names the outermost pixel centres. GDAL and our grid use the upper left edge.
        int west = Math.subtractExact(integer(p, "CORNER_UL_PROJECTION_X_PRODUCT"), 15);
        int north = Math.addExact(integer(p, "CORNER_UL_PROJECTION_Y_PRODUCT"), 15);
        var grid = new RasterGrid(epsg, west, north, 30, w, h);
        for (String corner : List.of("UL", "UR", "LL", "LR")) {
            String key = "CORNER_" + corner + "_PROJECTION_";
            require(integer(p, key + "X_PRODUCT") == (corner.endsWith("L") ? west + 15 : grid.east() - 15)
                    && integer(p, key + "Y_PRODUCT") == (corner.startsWith("U") ? north - 15 : grid.south() + 15),
                    "INVALID_GRID");
        }
        var shape = props.path("proj:shape");
        require(shape.isArray() && shape.size() == 2 && gridInteger(shape.path(0)) == h
                && gridInteger(shape.path(1)) == w, "INVALID_GRID");
        var transform = props.path("proj:transform");
        int[] expected = {30, 0, west, 0, -30, north};
        require(transform.isArray() && transform.size() == expected.length, "INVALID_GRID");
        for (int i = 0; i < expected.length; i++) {
            require(transform.path(i).isNumber() && transform.path(i).asDouble(Double.NaN) == expected[i],
                    "INVALID_GRID");
        }
        new RasterMetadata(w, h, List.of("red"), null, epsg, west, grid.south(), grid.east(), north);
        return grid;
    }

    ProductMetadata.Band band(String code) {
        String name = file(code + ".TIF");
        var member = members.get(name);
        boolean optical = code.startsWith("SR_B");
        String field = optical ? "BAND_" + code.charAt(4) : code.equals("QA_PIXEL")
                ? "QUALITY_L1_PIXEL" : "QUALITY_L1_RADIOMETRIC_SATURATION";
        expect(contents, "FILE_NAME_" + field, name);
        expect(contents, "DATA_TYPE_" + field, "UINT16");
        Double mult = null, add = null;
        if (optical) {
            mult = Double.valueOf(value(calibration, "REFLECTANCE_MULT_" + field));
            add = Double.valueOf(value(calibration, "REFLECTANCE_ADD_" + field));
            require(mult == 0.0000275 && add == -0.2 && integer(calibration, "QUANTIZE_CAL_MIN_" + field) == 1
                    && integer(calibration, "QUANTIZE_CAL_MAX_" + field) == 65535, "INVALID_CALIBRATION");
        }
        return new ProductMetadata.Band(code, optical ? "SR" : code, optical ? "DN" : "bits",
                null, null, member.bytes(), null, hashes.get(name), mult, add);
    }

    String file(String suffix) {
        return id + "_" + suffix;
    }

    private static String value(JsonNode section, String key) {
        String value = section.path(key).asString("");
        require(!value.isBlank(), INVALID);
        return value;
    }

    private static void expect(JsonNode section, String key, String expected) {
        require(expected.equals(value(section, key)), MIXED);
    }

    private static int gridInteger(JsonNode number) {
        require(number.isIntegralNumber() && number.canConvertToInt(), "INVALID_GRID");
        return number.asInt();
    }

    private static int integer(JsonNode section, String key) {
        return new java.math.BigDecimal(value(section, key)).intValueExact();
    }
}
