package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.model.RasterInput;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static tr.edu.iyte.gradplatform.artifact.Jp2Selection.ROLES;

/** Local I/O only. No calibration, catalogue registration, workflow type or provider choice. */
@Component
final class GdalAdapter {
    private final LocalArtifactStore store;
    private final GdalCli cli;
    private final JsonMapper json;

    GdalAdapter(LocalArtifactStore store, GdalCli cli, JsonMapper json) {
        this.store = store;
        this.cli = cli;
        this.json = json;
    }

    record Output(ArtifactRepository.Payload raster, ArtifactRepository.Payload preview,
                  RasterGrid grid, GdalCli.Status tools) {}

    // The Spring singleton serializes admission, including verification, scratch and publication.
    synchronized Output prepare(RasterInput source, Jp2Selection selection, RasterGrid grid,
                                RasterBlocks.Visitor visitor) throws IOException {
        cli.checkRunning();
        var tools = cli.status();
        if (!tools.available()) {
            throw new IOException(tools.reason());
        }
        try (var work = store.rasterWorkspace(selection.requiredBytes(grid))) {
            var dir = work.directory();
            try (var input = store.verifiedZip(work, source)) {
                selection.materialize(input, dir);
            }
            for (var member : selection.members()) {
                extract(dir, member, grid);
            }
            RasterBlocks.stack(dir, grid, ROLES, RasterBlocks.EDGE, (x, y, width, height, planes) -> {
                cli.checkRunning();
                visitor.visit(x, y, width, height, planes);
            });
            encode(dir, grid);
            verifyTiff(dir, grid);
            preview(dir, grid);
            // Both digests and display bytes must exist before either immutable link becomes visible.
            try (var raster = store.stagedRasterFile(work, "grid.tif");
                 var png = store.stagedRasterFile(work, "display.png")) {
                cli.checkRunning();
                return new Output(finish(raster), finish(png), grid, tools);
            }
        }
    }

    // Reserve for native planes and the selected archive members. The scoped writer accounts for its own output.
    synchronized void read(RasterInput source, ProductMetadata product, ProductLimits limits,
                           RasterGrid grid, RasterGrid.Window crop, List<String> roles, RasterBlocks.RowFilter filter,
                           java.io.OutputStream output) throws IOException {
        cli.checkRunning();
        if (!cli.status().available()) throw new ProductArtifacts.ToolsUnavailable();
        long members = product.grids().stream().flatMap(g -> g.bands().stream())
                .filter(b -> roles.contains(b.code())).mapToLong(ProductMetadata.Band::bytes).sum();
        long bytes = members + (16L << 20) + grid.cells() * roles.size() * Short.BYTES;
        try (var work = store.rasterWorkspace(Math.addExact(limits.reserveBytes(), bytes))) {
            var dir = work.directory();
            var archive = store.pinArchive(work, BoundRaster.resolve(source));
            if (product.version() == 2) {
                try (var tar = SafeTar.open(archive, limits)) {
                    LandsatProduct.read(tar, dir, product, roles, grid, this);
                }
            } else {
                Jp2Selection selection;
                try (var zip = SafeZip.open(archive, limits)) {
                    selection = SentinelProduct.selection(zip, product, roles);
                    selection.materialize(zip, dir, limits.members());
                }
                for (var member : selection.members()) extract(dir, member, grid);
            }
            RasterBlocks.writeRows(dir, grid, crop, roles, filter, output);
        }
    }

    /** Calibrate and mask first. Nearest valid support gates the independently interpolated optical bands. */
    synchronized void align(RasterMetadata nativeGrid, RasterMetadata grid, CellSelection selection,
                            ContentWriter calibrated,
                            java.io.OutputStream output) throws IOException {
        long bytes = WindowTiff.size(nativeGrid) + 2 * WindowTiff.size(grid) + (16L << 20);
        try (var work = store.rasterWorkspace(bytes)) {
            var dir = work.directory();
            try (var source = Files.newOutputStream(dir.resolve("calibrated.tif"), CREATE_NEW)) {
                calibrated.writeTo(source);
            }
            for (String method : List.of("near", "bilinear")) {
                cli.warp(dir, "-q", "-of", "ENVI", "-co", "INTERLEAVE=BIP", "-ot", "Float64", "-wm", "64",
                        "-s_srs", "EPSG:" + nativeGrid.srid(), "-t_srs", "EPSG:" + grid.srid(), "-et", "0",
                        "-te", str((int) grid.west()), str((int) grid.south()), str((int) grid.east()), str((int) grid.north()),
                        "-ts", str(grid.width()), str(grid.height()), "-r", method,
                        "-srcnodata", "-1e10", "-dstnodata", "-1e10", "-wo", "UNIFIED_SRC_NODATA=NO",
                        "calibrated.tif", method + ".bin");
                var header = dir.resolve(method + ".hdr");
                if (Files.size(header) > 65536
                        || Files.size(dir.resolve(method + ".bin")) != (long) WindowTiff.rowBytes(grid) * grid.height()
                        || !Files.readAllLines(header).stream().map(line -> line.replace(" ", "").toLowerCase(Locale.ROOT))
                        .toList().containsAll(List.of("samples=" + grid.width(), "lines=" + grid.height(),
                                "bands=" + grid.bandNames().size(), "datatype=5", "headeroffset=0",
                                "interleave=bip", "byteorder=0"))) {
                    throw new IOException("Unexpected aligned reflectance layout.");
                }
            }
            try (var nearest = Files.newInputStream(dir.resolve("near.bin"), NOFOLLOW_LINKS);
                 var interpolated = Files.newInputStream(dir.resolve("bilinear.bin"), NOFOLLOW_LINKS)) {
                output.write(WindowTiff.header(grid));
                var mask = WindowTiff.row(grid);
                var values = WindowTiff.row(grid);
                for (int y = 0; y < grid.height(); y++) {
                    WindowTiff.read(nearest, mask);
                    WindowTiff.read(interpolated, values);
                    var inside = selection.row(grid, y);
                    for (int offset = 0; offset < values.capacity(); offset += Double.BYTES) {
                        if (mask.getDouble(offset) == grid.noData() || !Double.isFinite(values.getDouble(offset))
                                || inside != null && !inside.get(offset / WindowTiff.pixelBytes(grid))) {
                            values.putDouble(offset, grid.noData());
                        }
                    }
                    output.write(values.array());
                }
            }
        }
    }

    private static ArtifactRepository.Payload finish(ArtifactStore.Staged staged) throws IOException {
        var id = ArtifactId.generate();
        return new ArtifactRepository.Payload(id, staged.finish(id), staged.sizeBytes(),
                PayloadDigest.ALGORITHM, staged.sha256());
    }

    private void extract(Path dir, Jp2Selection.Member member, RasterGrid grid) throws IOException {
        var bands = verifyGrid(dir, "JP2OpenJPEG", member.file(), member.nativeGrid());
        String expected = member.role().equals("SCL") ? "Byte" : "UInt16";
        if (bands.size() != 1 || !expected.equals(bands.path(0).path("type").asString(""))) {
            throw new IOException("Unexpected JP2 sample type");
        }
        var window = member.nativeGrid().windowFor(grid);
        cli.translate(dir, "-q", "-if", "JP2OpenJPEG", "-of", "ENVI", "-ot", "UInt16",
                "-co", "INTERLEAVE=BSQ", "-ovr", "NONE", "-epo", "-r", "nearest", "-srcwin",
                str(window.column()), str(window.row()), str(window.width()), str(window.height()),
                "-outsize", str(grid.width()), str(grid.height()), member.file(), member.role() + ".bin");
        verifyLayout(dir, member.role(), grid, 1);
    }

    private static final class GridMismatch extends IOException {
        GridMismatch(String message) {
            super(message);
        }
    }

    private JsonNode verifyGrid(Path dir, String driver, String file, RasterGrid grid) throws IOException {
        String raw = cli.info(dir, "-if", driver, "-json", "-nomd", "-noct", "-norat", file);
        JsonNode info;
        try {
            info = json.readTree(raw);
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new IOException("Invalid GDAL grid information");
        }
        var files = info.path("files");
        if (!files.isArray() || files.size() != 1 || !file.equals(files.path(0).asString(""))) {
            throw new GridMismatch("Expected a standalone raster without sidecars");
        }
        var transform = info.path("geoTransform");
        int[] affine = {grid.west(), grid.spacing(), 0, grid.north(), 0, -grid.spacing()};
        if (!driver.equals(info.path("driverShortName").asString(""))
                || info.path("size").path(0).asInt(-1) != grid.width()
                || info.path("size").path(1).asInt(-1) != grid.height()
                || info.path("stac").path("proj:epsg").asInt(-1) != grid.epsg()
                || transform.size() != affine.length || !info.path("bands").isArray()) {
            throw new GridMismatch("Unexpected raster driver, dimensions or CRS");
        }
        for (int i = 0; i < affine.length; i++) {
            if (transform.path(i).asDouble(Double.NaN) != affine[i]) {
                throw new GridMismatch("Unexpected raster transform");
            }
        }
        return info.path("bands");
    }

    private static void verifyLayout(Path dir, String name, RasterGrid grid, int bands) throws IOException {
        Path header = dir.resolve(name + ".hdr");
        if (Files.size(header) > 65536) {
            throw new IOException("Oversized ENVI header");
        }
        var lines = Files.readAllLines(header).stream()
                .map(line -> line.replace(" ", "").toLowerCase(Locale.ROOT)).toList();
        if (!lines.containsAll(List.of("samples=" + grid.width(), "lines=" + grid.height(), "bands=" + bands,
                "headeroffset=0", "datatype=12", "interleave=bsq", "byteorder=0"))) {
            throw new IOException("Unexpected ENVI layout");
        }
    }

    private void encode(Path dir, RasterGrid grid) throws IOException {
        Files.writeString(dir.resolve("stack.hdr"), String.format(Locale.ROOT, """
                ENVI
                samples = %d
                lines = %d
                bands = 3
                header offset = 0
                file type = ENVI Standard
                data type = 12
                interleave = bsq
                byte order = 0
                band names = {%s}
                """, grid.width(), grid.height(), String.join(",", ROLES)), CREATE_NEW);
        cli.translate(dir, "-q", "-if", "ENVI", "-of", "GTiff", "-a_nodata", "0",
                "-a_srs", "EPSG:" + grid.epsg(), "-a_ullr", str(grid.west()), str(grid.north()),
                str(grid.east()), str(grid.south()), "-co", "TILED=YES", "-co", "COMPRESS=DEFLATE",
                "-co", "PHOTOMETRIC=MINISBLACK", "stack.bin", "grid.tif");
    }

    private void verifyTiff(Path dir, RasterGrid grid) throws IOException {
        var bands = verifyGrid(dir, "GTiff", "grid.tif", grid);
        if (bands.size() != ROLES.size()) {
            throw new IOException("Unexpected GeoTIFF band count");
        }
        for (int i = 0; i < ROLES.size(); i++) {
            var band = bands.path(i);
            if (!ROLES.get(i).equals(band.path("description").asString(""))
                    || !"UInt16".equals(band.path("type").asString(""))
                    || band.path("noDataValue").asDouble(Double.NaN) != 0 || band.has("mask")) {
                throw new IOException("Unexpected GeoTIFF band or validity");
            }
        }
        cli.translate(dir, "-q", "-if", "GTiff", "-of", "ENVI", "-co", "INTERLEAVE=BSQ", "grid.tif", "check.bin");
        verifyLayout(dir, "check", grid, ROLES.size());
        if (Files.mismatch(dir.resolve("stack.bin"), dir.resolve("check.bin")) != -1) {
            throw new IOException("GeoTIFF samples differ after reopening");
        }
    }

    private void preview(Path dir, RasterGrid grid) throws IOException {
        double scale = Math.min(1, 256.0 / Math.max(grid.width(), grid.height()));
        int width = Math.max(1, (int) Math.round(grid.width() * scale));
        int height = Math.max(1, (int) Math.round(grid.height() * scale));
        cli.translate(dir, "-q", "-if", "GTiff", "-of", "PNG", "-b", "1", "-ot", "Byte", "-scale",
                "0", "10000", "0", "255", "-outsize", str(width), str(height), "grid.tif", "display.png");
        checkPng(dir, width, height);
    }

    void checkSpace(long required) {
        store.checkSpace(required);
    }

    String version() {
        return cli.status().version();
    }

    synchronized ProductMetadata inspect(RasterWorkspace work, ArtifactRepository.Payload product,
                                         ProductLimits limits, boolean landsat) throws IOException {
        cli.checkRunning();
        var archive = store.pinArchive(work, product);
        if (landsat) {
            try (var tar = SafeTar.open(archive, limits)) {
                return LandsatProduct.inspect(tar, work.directory(), this);
            }
        }
        try (var zip = SafeZip.open(archive, limits)) {
            return SentinelProduct.inspect(zip, work.directory(), this);
        }
    }

    void checkLandsat(Path dir, RasterGrid grid, String code) throws IOException {
        verifyLandsat(dir, grid, code);
        if (code.equals("SR_B4")) {
            int side = Math.max(grid.width(), grid.height());
            int width = Math.max(1, Math.round(grid.width() * 512f / side));
            int height = Math.max(1, Math.round(grid.height() * 512f / side));
            cli.translate(dir, "-q", "-if", "GTiff", "-of", "PNG", "-ot", "Byte", "-scale", "7273", "21818",
                    "0", "255", "-outsize", str(width), str(height), "-r", "bilinear", "member.tif", "display.png");
            checkPng(dir, width, height);
        }
    }

    private void verifyLandsat(Path dir, RasterGrid grid, String code) throws IOException {
        if (!cli.status().available()) throw new ProductArtifacts.ToolsUnavailable();
        try {
            var bands = verifyGrid(dir, "GTiff", "member.tif", grid);
            var band = bands.path(0);
            UnsupportedProduct.require(bands.size() == 1 && "UInt16".equals(band.path("type").asString(""))
                    && !band.has("mask") && (!band.has("noDataValue") || code.startsWith("SR_B")
                    && band.path("noDataValue").asDouble(-1) == 0), "INVALID_BAND");
        } catch (GridMismatch mismatch) {
            throw new UnsupportedProduct("INVALID_GRID");
        }
    }

    void extractLandsat(Path dir, RasterGrid scene, RasterGrid target, String code) throws IOException {
        verifyLandsat(dir, scene, code);
        var window = scene.windowFor(target);
        cli.translate(dir, "-q", "-if", "GTiff", "-of", "ENVI", "-ot", "UInt16",
                "-co", "INTERLEAVE=BSQ", "-ovr", "NONE", "-epo", "-srcwin",
                str(window.column()), str(window.row()), str(window.width()), str(window.height()),
                "member.tif", code + ".bin");
        verifyLayout(dir, code, target, 1);
    }

    void checkMember(Path dir, SentinelProduct.Image image) throws IOException {
        if (!cli.status().available()) throw new ProductArtifacts.ToolsUnavailable();
        JsonNode bands;
        try {
            bands = verifyGrid(dir, "JP2OpenJPEG", "member.jp2", image.grid());
        } catch (GridMismatch mismatch) {
            throw new UnsupportedProduct("INVALID_GRID");
        }
        boolean color = image.code().equals("TCI");
        String type = color || image.code().equals("SCL") ? "Byte" : "UInt16";
        UnsupportedProduct.require(bands.size() == (color ? 3 : 1), "INVALID_BAND");
        for (var band : bands) {
            UnsupportedProduct.require(type.equals(band.path("type").asString("")), "INVALID_BAND");
        }
        if (image.preview()) {
            var args = new java.util.ArrayList<>(List.of("-q", "-if", "JP2OpenJPEG", "-of", "PNG", "-ot", "Byte",
                    "-outsize", "512", "512", "-r", "bilinear"));
            if (!color) args.addAll(List.of("-scale", "0", "10000", "0", "255"));
            args.addAll(List.of("member.jp2", "display.png"));
            cli.translate(dir, args.toArray(String[]::new));
            checkPng(dir, 512, 512);
        }
    }

    private static void checkPng(Path dir, int width, int height) throws IOException {
        Path png = dir.resolve("display.png");
        if (Files.size(png) > 1024 * 1024) {
            throw new IOException("Oversized raster preview");
        }
        try (var input = Files.newInputStream(png, NOFOLLOW_LINKS);
             var image = new MemoryCacheImageInputStream(input)) {
            var reader = ImageIO.getImageReadersByFormatName("PNG").next();
            try {
                reader.setInput(image);
                if (reader.getWidth(0) != width || reader.getHeight(0) != height) {
                    throw new IOException("Unexpected PNG dimensions");
                }
                reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    private static String str(int n) {
        return Integer.toString(n);
    }
}
