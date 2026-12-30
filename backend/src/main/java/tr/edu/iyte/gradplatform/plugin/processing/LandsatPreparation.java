package tr.edu.iyte.gradplatform.plugin.processing;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import tr.edu.iyte.gradplatform.artifact.SatelliteWindows;
import tr.edu.iyte.gradplatform.artifact.LandsatQuality;
import tr.edu.iyte.gradplatform.artifact.SatelliteBands;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.ArtifactAccess;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

/** Calibration and validity are per band. A saturated red sample must not hide valid green and NIR. */
final class LandsatPreparation {
    static final double MISSING = -1e10;

    private LandsatPreparation() {}

    record Calibration(double multiplier, double additive, int band) {
        Calibration {
            if (multiplier != 0.0000275 || additive != -0.2 || band < 1 || band > 7) {
                throw new IllegalArgumentException("Expected Collection 2 Level-2 SR calibration");
            }
        }

        static Calibration from(Map<String, String> metadata, int band) {
            String prefix = "SR_B" + band;
            return new Calibration(Double.parseDouble(metadata.get(prefix + ".multiplier")),
                    Double.parseDouble(metadata.get(prefix + ".additive")), band);
        }

        double sample(int dn, int pixel, int radsat) {
            if (dn == 0 || !LandsatQuality.accepts(pixel, radsat, band)) {
                return MISSING;
            }
            return dn * multiplier + additive;
        }
    }

    static DataReference prepare(ArtifactAccess access, RasterMetadata grid, DataReference input,
                                 SatelliteWindows windows) throws IOException {
        var metadata = new HashMap<>(input.metadata());
        var layout = SatelliteBands.from(grid);
        var bands = layout.prepared();
        var codes = layout.optical();
        int[] offsets = codes.stream().mapToInt(code -> layout.roles().indexOf(code) * 2).toArray();
        int stride = WindowTiff.pixelBytes(grid);
        int quality = layout.roles().indexOf("QA_PIXEL") * 2;
        var scales = codes.stream().map(code -> Calibration.from(metadata, code.charAt(4) - '0'))
                .toArray(Calibration[]::new);
        var prepared = new RasterMetadata(grid.width(), grid.height(), bands, MISSING,
                grid.srid(), grid.west(), grid.south(), grid.east(), grid.north());
        // The accepted calibration is exactly (11 * DN - 80000) / 400000.
        metadata.put("reflectanceDivisor", "400000");
        metadata.put("sampleType", "float64");
        metadata.put("bandCount", Integer.toString(bands.size()));
        metadata.put("unit", "Surface reflectance");
        try (var raw = access.openInput("sourceRaster")) {
            WindowTiff.checkHeader(raw, grid);
            return LightweightEngine.publish(windows, access, metadata, prepared, output -> {
                var row = WindowTiff.row(grid);
                var target = WindowTiff.row(prepared);
                output.write(WindowTiff.header(prepared));
                for (int y = 0; y < grid.height(); y++) {
                    WindowTiff.read(raw, row);
                    target.clear();
                    for (int x = 0; x < grid.width(); x++) {
                        int base = x * stride;
                        int pixel = Short.toUnsignedInt(row.getShort(base + quality));
                        int radsat = Short.toUnsignedInt(row.getShort(base + quality + 2));
                        for (int i = 0; i < scales.length; i++) {
                            int dn = Short.toUnsignedInt(row.getShort(base + offsets[i]));
                            target.putDouble(scales[i].sample(dn, pixel, radsat));
                        }
                    }
                    output.write(target.array());
                }
            });
        }
    }
}
