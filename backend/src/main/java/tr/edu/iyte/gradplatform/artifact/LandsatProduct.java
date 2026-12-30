package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import tr.edu.iyte.gradplatform.model.ProductMetadata;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static tr.edu.iyte.gradplatform.artifact.UnsupportedProduct.require;

/** One verified file at a time, including when an execution reopens the archived inputs. */
final class LandsatProduct {
    private static final Map<Integer, String> PIXEL_BITS = Map.of(
            0, "Fill", 1, "Dilated cloud", 2, "Cirrus", 3, "Cloud", 4, "Cloud shadow",
            5, "Snow", 6, "Clear", 7, "Water");

    private LandsatProduct() {}

    static ProductMetadata inspect(SafeTar tar, Path dir, GdalAdapter adapter) throws IOException {
        var manifest = LandsatManifest.read(tar);
        var g = manifest.grid;
        var bands = new ArrayList<ProductMetadata.Band>();
        for (var name : tar.members().keySet().stream().sorted().toList()) {
            if (name.endsWith("_stac.json")) continue;
            if (name.matches(".+_(SR_B[1-7]|QA_PIXEL|QA_RADSAT)\\.TIF")) {
                String code = name.substring(manifest.id.length() + 1, name.length() - 4);
                var band = manifest.band(code);
                bands.add(band);
                materialize(dir, tar, name, band);
                adapter.checkLandsat(dir, g, code);
                Files.delete(dir.resolve("member.tif"));
            } else {
                tar.copy(name, manifest.hashes.get(name), OutputStream.nullOutputStream());
            }
        }
        var grid = new ProductMetadata.Grid(30, g.epsg(), List.of(g.west(), 30, 0, g.north(), 0, -30),
                g.width(), g.height(), 0, bands);
        Map<String, String> limitations = bands.stream().anyMatch(b -> b.code().equals("SR_B3"))
                ? Map.of() : Map.of("NDWI", "Missing SR_B3 at 30 m");
        return new ProductMetadata(2, manifest.id, manifest.id.split("_")[2], manifest.baseline,
                manifest.acquired, manifest.acquired, adapter.version(), "SR_B4", PIXEL_BITS, List.of(grid), limitations);
    }

    static void read(SafeTar tar, Path dir, ProductMetadata product, List<String> roles,
                     RasterGrid target, GdalAdapter adapter) throws IOException {
        var manifest = LandsatManifest.read(tar);
        require(manifest.id.equals(product.productId()) && manifest.acquired.equals(product.acquiredAt())
                && manifest.baseline.equals(product.baseline())
                && manifest.grid.equals(ProductRegion.nativeGrid(product, 30)), "MIXED_PRODUCT");
        for (var code : roles) {
            var band = manifest.band(code);
            require(product.grids().getFirst().bands().contains(band), "MIXED_PRODUCT");
            materialize(dir, tar, manifest.file(code + ".TIF"), band);
            adapter.extractLandsat(dir, manifest.grid, target, code);
            Files.delete(dir.resolve("member.tif"));
        }
    }

    private static void materialize(Path dir, SafeTar tar, String name, ProductMetadata.Band band) throws IOException {
        try (var out = Files.newOutputStream(dir.resolve("member.tif"), CREATE_NEW)) {
            tar.copy(name, band.sha512(), out);
        }
    }
}
