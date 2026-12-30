package tr.edu.iyte.gradplatform.artifact;

import java.io.OutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.model.RasterInput;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.PluginReadiness;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

/** Bounded native windows. The caller supplies a scoped handle, never a filename or member selector. */
@Component
public final class SatelliteWindows {
    public record Plan(ProductMetadata product, RasterMetadata raster, Map<String, String> provenance) {}

    private final GdalAdapter adapter;
    private final GdalCli cli;
    private final JsonMapper json;
    private final ProductLimits limits;
    private final ProjectedOverlap overlap;

    SatelliteWindows(GdalAdapter adapter, GdalCli cli, JsonMapper json, ProductLimits limits) {
        this(adapter, cli, json, limits, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    SatelliteWindows(GdalAdapter adapter, GdalCli cli, JsonMapper json, ProductLimits limits, ProjectedOverlap overlap) {
        this.overlap = overlap;
        this.adapter = adapter;
        this.cli = cli;
        this.json = json;
        this.limits = limits;
    }

    public PluginReadiness readiness() {
        var status = cli.status();
        return status.available() ? PluginReadiness.available() : PluginReadiness.unavailable(status.reason());
    }

    public Plan plan(DataReference input, ProductRegion region, java.util.Set<String> requiredBands,
                     int expectedVersion) {
        return plan(input, region, requiredBands, expectedVersion, Map.of());
    }

    public ProductMetadata inspect(DataReference input) {
        if (input == null || input.type() != DataType.UPLOADED_PRODUCT
                || !input.metadata().containsKey("inspection")) {
            throw new IllegalArgumentException("Choose two ready satellite products.");
        }
        return json.readValue(input.metadata().get("inspection"), ProductMetadata.class);
    }

    /** Per-reader sizes, derived during preflight without adding volatile free space to replay facts. */
    public record PairedPlan(Map<String, String> provenance, long sourceBytes, long preparedBytes,
                             long indexBytes, long scratchBytes) {}

    public void checkChangeSpace(long stored, long scratch) {
        if (stored < 0 || scratch < 0 || Long.MAX_VALUE - stored < scratch
                || Long.MAX_VALUE - stored - scratch < limits.reserveBytes()) {
            throw new IllegalArgumentException("The combined change analysis exceeds the disk budget.");
        }
        adapter.checkSpace(limits.reserveBytes() + stored + scratch);
    }

    public PairedPlan paired(DataReference input, ProductMetadata before, ProductMetadata after, ProductRegion area,
                       java.util.Set<String> requiredBands, int version, String role) {
        var selection = SatelliteBands.select(version, requiredBands);
        int step = selection.metres();
        var first = ProductRegion.nativeGrid(before, step);
        var second = ProductRegion.nativeGrid(after, step);
        var facts = new HashMap<String, String>();
        RasterGrid target;
        if (first.epsg() == second.epsg()) {
            target = CommonGrid.resolve(first, second, area);
        } else {
            var coverage = overlap.resolve(first, second, area);
            target = coverage.grid();
            facts.put("coverageRows", coverage.rows());
        }
        var tile = role.equals("before") ? first : second;
        var grid = tile.epsg() == target.epsg() ? CommonGrid.readWindow(tile, target)
                : overlap.sourceWindow(tile, target);
        if (!grid.equals(target)) {
            cli.requireWarp();
            WindowTiff.checkedHeaderBytes(new RasterMetadata(target.width(), target.height(), selection.prepared(),
                    -1e10, target.epsg(), target.west(), target.south(), target.east(), target.north()),
                    selection.optical().size() * Double.BYTES);
        }
        facts.put("acquisition", role);
        facts.put("alignment", grid.equals(target) ? "native-window-v1" : "masked-bilinear-nearest-v1");
        facts.put("sourceWindow", json.writeValueAsString(grid));
        facts.put("targetGrid", json.writeValueAsString(target));
        facts.put("sourceDigest", input.digest());
        var plan = plan(input, area, requiredBands, version, facts);
        int stride = selection.optical().size() * Double.BYTES;
        long plane = target.cells() * Double.BYTES;
        long prepared = target.cells() * stride + 8192;
        long members = memberBytes(plan.product(), selection.roles());
        var cover = step == 10 ? ProductRegion.cover(tile, grid) : grid;
        long extraction = members + cover.cells() * selection.roles().size() * Short.BYTES;
        long alignment = grid.equals(target) ? 0 : grid.cells() * stride + 8192 + 2 * prepared;
        return new PairedPlan(plan.provenance(), WindowTiff.size(plan.raster()), prepared,
                plane + 8192, Math.max(extraction, alignment) + (32L << 20));
    }

    private static long memberBytes(ProductMetadata product, java.util.List<String> roles) {
        return product.grids().stream().flatMap(g -> g.bands().stream())
                .filter(b -> roles.contains(b.code())).mapToLong(ProductMetadata.Band::bytes).sum();
    }

    public Plan plan(DataReference input, ProductRegion region, java.util.Set<String> requiredBands,
                     int expectedVersion, Map<String, String> binding) {
        var product = inspect(input);
        if (product.version() != expectedVersion || expectedVersion < 1 || expectedVersion > 2) {
            throw new IllegalArgumentException("Select a ready product that matches the chosen reader.");
        }
        boolean landsat = expectedVersion == 2;
        var selection = SatelliteBands.select(expectedVersion, requiredBands);
        var tile = ProductRegion.nativeGrid(product, selection.metres());
        var grid = binding.containsKey("sourceWindow")
                ? json.readValue(binding.get("sourceWindow"), RasterGrid.class) : region.resolve(tile);
        var window = tile.windowFor(grid);
        String missing = selection.missing(product);
        if (missing != null) throw new IllegalArgumentException(missing);
        var roles = selection.roles();
        var raster = new RasterMetadata(grid.width(), grid.height(), roles, landsat ? null : 0.0, grid.epsg(),
                grid.west(), grid.south(), grid.east(), grid.north());
        int optical = selection.optical().size();
        WindowTiff.checkedHeaderBytes(raster, optical * Double.BYTES);
        var metadata = new HashMap<String, String>();
        if (binding.containsKey("sourceWindow")) {
            for (var key : java.util.List.of("coverageRows", "target.coverageRows")) {
                if (binding.containsKey(key)) metadata.put(key, binding.get(key));
            }
            for (var key : java.util.List.of("acquisition", "alignment", "sourceWindow", "targetGrid", "sourceDigest")) {
                metadata.put(key, binding.get(key));
            }
        }
        metadata.put("origin", input.type().name());
        metadata.put("productId", product.productId());
        metadata.put("acquiredAt", product.acquiredAt().toString());
        metadata.put("baseline", product.baseline());
        metadata.put("sourceColumn", Integer.toString(window.column()));
        metadata.put("sourceRow", Integer.toString(window.row()));
        metadata.put("width", Integer.toString(grid.width()));
        metadata.put("height", Integer.toString(grid.height()));
        metadata.put("crs", "EPSG:" + grid.epsg());
        metadata.put("resolution", grid.spacing() + " m");
        metadata.put("gdal", cli.status().version());
        metadata.put("drivers", String.join(",", cli.status().drivers()));
        metadata.put("quality", landsat
                ? "QA_PIXEL bits 0-5, QA_RADSAT terrain bit 11 and per-band saturation bit n-1"
                : grid.spacing() == 20 ? "SCL 20 m native, accept 4/5/6" : "SCL 20 m nearest, accept 4/5/6");
        if (landsat) {
            metadata.put("level", product.productId().split("_")[1]);
            metadata.put("collection", "02");
            metadata.put("fill", "SR DN 0");
        }
        // Keep older rectangle and full-scene preflight facts identical for replay.
        if (region.polygon() != null) {
            metadata.put("polygon", region.polygon());
            metadata.put("selection", "closed-centres-v1");
        }
        // Keep the native halo. Apply the requested ring and footprint on the target after interpolation.
        if ("masked-bilinear-nearest-v1".equals(metadata.get("alignment"))) {
            for (var key : java.util.List.of("polygon", "coverageRows")) {
                if (metadata.containsKey(key)) metadata.put("target." + key, metadata.remove(key));
            }
        }
        metadata.put("sampleType", "uint16");
        metadata.put("bandCount", Integer.toString(roles.size()));
        for (String code : roles) {
            var band = product.grids().stream().flatMap(g -> g.bands().stream())
                    .filter(b -> b.code().equals(code)).findFirst().orElseThrow();
            if (landsat) {
                metadata.put(code + ".sha512", band.sha512());
                if (band.role().equals("SR")) {
                    metadata.put(code + ".multiplier", band.multiplier().toString());
                    metadata.put(code + ".additive", band.additive().toString());
                }
            } else {
                metadata.put(code + ".sha3", band.sha3());
            }
            if (!landsat && !code.equals("SCL")) {
                metadata.put(code + ".offset", band.offset().toString());
                metadata.put(code + ".quantification", band.quantification().toString());
            }
        }
        // Include extraction planes, raw and prepared strips and one index per pair.
        long members = memberBytes(product, roles);
        long perCell = 4L * roles.size() + 8L * (optical + optical - 1);
        long required = members + (32L << 20) + grid.cells() * Math.max(56, perCell);
        if (limits.reserveBytes() > Long.MAX_VALUE - required) {
            throw new IllegalArgumentException("The configured free-space reserve exceeds the raster disk budget.");
        }
        adapter.checkSpace(limits.reserveBytes() + required);
        return new Plan(product, raster, Map.copyOf(metadata));
    }

    public DataReference align(tr.edu.iyte.gradplatform.plugin.contract.ArtifactAccess access,
                               Map<String, String> metadata, RasterMetadata nativeGrid,
                               ContentWriter writer) throws IOException {
        var target = json.readValue(metadata.get("targetGrid"), RasterGrid.class);
        var grid = new RasterMetadata(target.width(), target.height(), nativeGrid.bandNames(), nativeGrid.noData(),
                target.epsg(), target.west(), target.south(), target.east(), target.north());
        for (var key : java.util.List.of("polygon", "coverageRows")) {
            if (metadata.containsKey("target." + key)) metadata.put(key, metadata.remove("target." + key));
        }
        metadata.put("width", Integer.toString(grid.width()));
        metadata.put("height", Integer.toString(grid.height()));
        metadata.put("crs", "EPSG:" + grid.srid());
        metadata.put("reflectanceDivisor", "0");
        var selection = new CellSelection(metadata);
        return access.publish("preparedRaster", "image/tiff", metadata, grid,
                output -> adapter.align(nativeGrid, grid, selection, writer, output));
    }

    public void read(RasterInput source, Plan plan, Map<String, String> metadata, OutputStream output) throws IOException {
        var tile = ProductRegion.nativeGrid(plan.product(), plan.raster().metres());
        var raster = plan.raster();
        var grid = new RasterGrid(raster.srid(), (int) raster.west(), (int) raster.north(),
                tile.spacing(), raster.width(), raster.height());
        var cover = tile.spacing() == 10 ? ProductRegion.cover(tile, grid) : grid;
        var crop = cover.windowFor(grid);
        QualityMask.Filter mask = plan.product().version() == 2
                ? new LandsatQuality.Filter(raster, metadata) : new SentinelQuality.Filter(raster, metadata);
        adapter.read(source, plan.product(), limits, cover, crop, raster.bandNames(), mask, output);
        mask.save(metadata);
    }
}
