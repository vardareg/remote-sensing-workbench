package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import tr.edu.iyte.gradplatform.model.ProductMetadata;

import static tr.edu.iyte.gradplatform.artifact.UnsupportedProduct.require;

/** Single-tile compact L2A. Cross-check the SAFE identity, tile, declared images and native grids. */
final class SentinelProduct {
    private static final String MIXED = "MIXED_PRODUCT";
    private static final String GRID = "INVALID_GRID";
    private static final String CALIBRATION = "INVALID_CALIBRATION";
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final Map<Integer, List<String>> NATIVE = Map.of(
            10, List.of("B02", "B03", "B04", "B08"),
            20, List.of("B05", "B06", "B07", "B8A", "B11", "B12", "SCL"),
            60, List.of("B01", "B09"));
    private static final List<String> RESOLUTIONS = List.of("10", "20", "60");
    private final SafeManifest manifest;
    private final String[] id;
    private final String baseline;
    private final Instant start;
    private final SafeXml characteristics;
    private final String granule;
    private final String strip;
    private final SafeXml tile;
    private final Instant tileTime;
    private final Set<String> images = new HashSet<>();

    record Image(String code, RasterGrid grid, boolean preview) {}

    private SentinelProduct(SafeManifest manifest) throws IOException {
        this.manifest = manifest;
        id = manifest.productId().replace(".SAFE", "").split("_");
        var general = manifest.xml("MTD_MSIL2A.xml", "Level-2A_User_Product").one("General_Info");
        var info = general.one("Product_Info");
        characteristics = general.one("Product_Image_Characteristics");
        require(info.value("PROCESSING_LEVEL").equals("Level-2A") && info.value("PRODUCT_TYPE").equals("S2MSI2A"),
                "UNSUPPORTED_LEVEL");
        baseline = info.value("PROCESSING_BASELINE");
        start = Instant.parse(info.value("PRODUCT_START_TIME"));
        var take = info.one("Datatake");
        var generation = Instant.parse(info.value("GENERATION_TIME"));
        require(info.value("PRODUCT_URI").equals(manifest.productId()) && UTC.format(start).equals(id[2])
                && UTC.format(generation).equals(id[6])
                && baseline.matches("\\d{2}\\.\\d{2}") && id[3].equals("N" + baseline.replace(".", ""))
                && take.value("SPACECRAFT_NAME").equals("Sentinel-" + id[0].substring(1))
                && take.number("SENSING_ORBIT_NUMBER") == Integer.parseInt(id[4].substring(1))
                && Instant.parse(take.value("DATATAKE_SENSING_START")).equals(start), MIXED);
        require(Integer.parseInt(id[3].substring(1)) >= 400, "UNSUPPORTED_BASELINE");

        var organization = info.one("Product_Organisation").one("Granule_List").one("Granule");
        var tl = organization.attr("granuleIdentifier");
        var ds = organization.attr("datastripIdentifier");
        var match = Pattern.compile(id[0] + "_OPER_MSI_L2A_TL_([A-Z0-9]{4})_" + id[6]
                + "_(A\\d{6})_" + id[5] + "_N" + Pattern.quote(baseline)).matcher(tl);
        require(match.matches() && organization.attr("imageFormat").equals("JPEG2000"), MIXED);
        manifest.checkIdentity(id[0].substring(1), start, generation, match.group(2).substring(1), id[4].substring(1));
        String prefix = "DS_" + match.group(1) + "_" + id[6] + "_S";
        var data = Pattern.compile(id[0] + "_OPER_MSI_L2A_" + prefix + "(\\d{8}T\\d{6})_N"
                + Pattern.quote(baseline)).matcher(ds);
        require(data.matches(), MIXED);
        strip = "DATASTRIP/" + prefix + data.group(1) + "/";
        manifest.member(strip + "MTD_DS.xml");
        granule = "L2A_" + id[5] + "_" + match.group(2) + "_" + data.group(1);
        tile = manifest.xml(folder() + "MTD_TL.xml", "Level-2A_Tile_ID");
        var identity = tile.one("General_Info");
        tileTime = Instant.parse(identity.value("SENSING_TIME"));
        require(identity.value("TILE_ID").equals(tl) && identity.value("DATASTRIP_ID").equals(ds)
                && !tileTime.isBefore(start) && tileTime.isBefore(start.plusSeconds(3600)), MIXED);
        for (var image : organization.children("IMAGE_FILE")) {
            String key = image.text() + ".jp2";
            require(key.matches("GRANULE/" + granule + "/IMG_DATA/R(10|20|60)m/" + id[5] + "_" + id[2]
                    + "_(B0[1-9]|B8A|B11|B12|SCL|TCI|WVP|AOT)_\\1m\\.jp2") && images.add(key), MIXED);
            manifest.member(key);
        }
        manifest.validateLayout(folder(), strip, id[5] + "_" + id[2], images);
    }

    static ProductMetadata inspect(ZipFile zip, Path dir, GdalAdapter adapter) throws IOException {
        try {
            var product = new SentinelProduct(new SafeManifest(zip));
            var selected = new LinkedHashMap<String, Image>();
            var metadata = product.describe(selected, adapter.version());
            product.manifest.verify(selected.keySet(), dir.resolve("member.jp2"),
                    key -> adapter.checkMember(dir, selected.get(key)));
            return metadata;
        } catch (NumberFormatException | DateTimeParseException | ArithmeticException invalid) {
            throw new UnsupportedProduct("INVALID_METADATA");
        }
    }

    private String folder() {
        return "GRANULE/" + granule + "/";
    }

    private String key(String code, int metres) {
        return folder() + "IMG_DATA/R" + metres + "m/" + id[5] + "_" + id[2] + "_" + code + "_" + metres + "m.jp2";
    }

    private Map<String, Integer> offsets() {
        var values = new HashMap<String, Integer>();
        var offsets = characteristics.one("BOA_ADD_OFFSET_VALUES_LIST");
        for (var item : offsets.children("BOA_ADD_OFFSET")) {
            require(values.put(item.attr("band_id"), Integer.parseInt(item.text())) == null, CALIBRATION);
        }
        var result = new HashMap<String, Integer>();
        var expected = List.of("B1","B2","B3","B4","B5","B6","B7","B8","B8A","B9","B10","B11","B12");
        for (var band : characteristics.one("Spectral_Information_List").children("Spectral_Information")) {
            String physical = band.attr("physicalBand");
            String code = physical.length() == 2 ? "B0" + physical.substring(1) : physical;
            String index = band.attr("bandId");
            require(expected.contains(physical) && index.equals(String.valueOf(expected.indexOf(physical)))
                    && !result.containsKey(code), CALIBRATION);
            if (!code.equals("B10")) {
                require(NATIVE.getOrDefault(band.number("RESOLUTION"), List.of()).contains(code), GRID);
            }
            result.put(code, values.get(index));
        }
        return result;
    }

    private Map<Integer, String> quality() {
        var classes = new TreeMap<Integer, String>();
        for (var entry : characteristics.one("Scene_Classification_List").children("Scene_Classification_ID")) {
            String label = entry.value("SCENE_CLASSIFICATION_TEXT");
            require(label.matches("SC_[A-Z_]+") && classes.put(entry.number("SCENE_CLASSIFICATION_INDEX"), label) == null,
                    "INVALID_QUALITY");
        }
        require(classes.size() == 12 && classes.firstKey() == 0 && classes.lastKey() == 11
                && "SC_NODATA".equals(classes.get(0)) && "SC_VEGETATION".equals(classes.get(4))
                && "SC_NOT_VEGETATED".equals(classes.get(5)) && "SC_WATER".equals(classes.get(6)), "INVALID_QUALITY");
        return classes;
    }

    private static Map<String, SafeXml> byResolution(SafeXml parent, String tag) {
        var map = new HashMap<String, SafeXml>();
        for (var element : parent.children(tag)) {
            require(map.put(element.attr("resolution"), element) == null, GRID);
        }
        require(map.keySet().equals(Set.copyOf(RESOLUTIONS)), GRID);
        return map;
    }

    private List<RasterGrid> nativeGrids() {
        var geo = tile.one("Geometric_Info").one("Tile_Geocoding");
        String crs = geo.value("HORIZONTAL_CS_CODE");
        int zone = Integer.parseInt(id[5].substring(1, 3));
        require(zone >= 1 && zone <= 60 && id[5].substring(3, 4).matches("[C-HJ-NP-X]"), GRID);
        int epsg = (id[5].charAt(3) < 'N' ? 32700 : 32600) + zone;
        require(crs.equals("EPSG:" + epsg), GRID);
        var sizes = byResolution(geo, "Size");
        var positions = byResolution(geo, "Geoposition");
        var grids = new ArrayList<RasterGrid>();
        for (String resolution : RESOLUTIONS) {
            int step = Integer.parseInt(resolution);
            var size = sizes.get(resolution);
            var position = positions.get(resolution);
            int x = position.number("ULX"), y = position.number("ULY");
            require(position.number("XDIM") == step && position.number("YDIM") == -step
                    && size.number("NCOLS") == 109800 / step && size.number("NROWS") == 109800 / step
                    && x > -100000 && x < 1100000 && y >= 0 && y <= 10200000
                    && (grids.isEmpty() || grids.getFirst().west() == x && grids.getFirst().north() == y), GRID);
            grids.add(new RasterGrid(epsg, x, y, step, size.number("NCOLS"), size.number("NROWS")));
        }
        return grids;
    }

    static Jp2Selection selection(ZipFile archive, ProductMetadata inspected, List<String> roles) throws IOException {
        var product = new SentinelProduct(new SafeManifest(archive));
        // Verify the product and tile XML against the inspected archive before using any calibration.
        if (!product.describe(new LinkedHashMap<>(), inspected.gdalVersion()).equals(inspected)) {
            throw new IOException("SAFE metadata changed since inspection");
        }
        var members = new ArrayList<Jp2Selection.Member>();
        for (var code : roles) {
            int step = Jp2Selection.spacing(code);
            var key = product.key(code, step);
            members.add(new Jp2Selection.Member(code, inspected.productId() + "/" + key,
                    product.manifest.member(key).getSize(), product.manifest.digest(key),
                    ProductRegion.nativeGrid(inspected, step)));
        }
        return new Jp2Selection(members);
    }

    private ProductMetadata describe(Map<String, Image> selected, String version) {
        require(images.contains(key("B04", 10)) && images.contains(key("B08", 10))
                && images.contains(key("SCL", 20)), "MISSING_BAND");
        var nodata = characteristics.children("Special_Values").stream()
                .filter(value -> value.value("SPECIAL_VALUE_TEXT").equals("NODATA")).toList();
        require(nodata.size() == 1 && nodata.getFirst().number("SPECIAL_VALUE_INDEX") == 0, CALIBRATION);
        int divisor = characteristics.one("QUANTIFICATION_VALUES_LIST").number("BOA_QUANTIFICATION_VALUE");
        require(divisor > 0, CALIBRATION);
        var offsets = offsets();
        var classes = quality();
        var grids = new ArrayList<ProductMetadata.Grid>();
        boolean hasColor = images.contains(key("TCI", 60));
        for (var grid : nativeGrids()) {
            int step = grid.spacing();
            var bands = new ArrayList<ProductMetadata.Band>();
            for (String code : NATIVE.get(step)) {
                var key = key(code, step);
                if (!images.contains(key)) continue;
                boolean scl = code.equals("SCL");
                require(scl || offsets.get(code) != null, CALIBRATION);
                bands.add(new ProductMetadata.Band(code, scl ? "SCENE_CLASSIFICATION" : "BOA",
                        scl ? "class" : "DN", scl ? null : offsets.get(code), scl ? null : divisor,
                        manifest.member(key).getSize(), manifest.digest(key)));
                selected.put(key, new Image(code, grid, !hasColor && code.equals("B04")));
            }
            if (step == 60 && hasColor) selected.put(key("TCI", 60), new Image("TCI", grid, true));
            grids.add(new ProductMetadata.Grid(step, grid.epsg(), List.of(grid.west(), step, 0, grid.north(), 0, -step),
                    grid.width(), grid.height(), 0, bands));
        }

        var limitations = new LinkedHashMap<String, String>();
        if (!images.contains(key("B03", 10))) limitations.put("NDWI", "Missing B03 at 10 m");
        if (!images.contains(key("B8A", 20)) || !images.contains(key("B11", 20))) {
            limitations.put("NDMI", "Requires B8A and B11 at 20 m");
        }
        if (!images.contains(key("B8A", 20)) || !images.contains(key("B12", 20))) {
            limitations.put("NBR", "Requires B8A and B12 at 20 m");
        }
        return new ProductMetadata(1, manifest.productId(), granule, baseline, start, tileTime, version,
                hasColor ? "TCI" : "B04", classes, grids, limitations);
    }
}
