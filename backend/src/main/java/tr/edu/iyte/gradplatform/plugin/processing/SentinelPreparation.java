package tr.edu.iyte.gradplatform.plugin.processing;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import tr.edu.iyte.gradplatform.artifact.SatelliteWindows;
import tr.edu.iyte.gradplatform.artifact.SatelliteBands;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.ArtifactAccess;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

final class SentinelPreparation {
    // Outside the range of any int offset + uint16 DN, even at quantification = 1.
    static final double MISSING = -1e10;

    record Calibration(int offset, int quantification) {
        Calibration {
            if (quantification <= 0) throw new IllegalArgumentException("Invalid BOA quantification");
        }

        static Calibration band(Map<String, String> metadata, String code) {
            return new Calibration(Integer.parseInt(metadata.get(code + ".offset")),
                    Integer.parseInt(metadata.get(code + ".quantification")));
        }

        double reflectance(int dn, int scl) {
            if (dn == 0 || scl < 4 || scl > 6) return MISSING;
            return ((double) dn + offset) / quantification;
        }
    }

    private SentinelPreparation() {}

    static DataReference prepare(ArtifactAccess access, RasterMetadata grid, DataReference input,
                                 SatelliteWindows windows) throws IOException {
        var metadata = new HashMap<>(input.metadata());
        var layout = SatelliteBands.from(grid);
        var bands = layout.prepared();
        var codes = layout.optical();
        int[] offsets = codes.stream().mapToInt(code -> layout.roles().indexOf(code) * 2).toArray();
        int stride = WindowTiff.pixelBytes(grid);
        int quality = layout.roles().indexOf("SCL") * 2;
        var scales = codes.stream().map(code -> Calibration.band(metadata, code)).toArray(Calibration[]::new);
        var prepared = new RasterMetadata(grid.width(), grid.height(), bands, MISSING,
                grid.srid(), grid.west(), grid.south(), grid.east(), grid.north());
        metadata.put("reflectanceDivisor", Integer.toString(scales[0].quantification()));
        metadata.put("sampleType", "float64");
        metadata.put("bandCount", Integer.toString(bands.size()));
        metadata.put("unit", "BOA reflectance");
        try (var raw = access.openInput("sourceRaster")) {
            WindowTiff.checkHeader(raw, grid);
            return LightweightEngine.publish(windows, access, metadata, prepared, output -> {
                int[] counts = new int[12];
                var row = WindowTiff.row(grid);
                var target = WindowTiff.row(prepared);
                output.write(WindowTiff.header(prepared));
                for (int y = 0; y < grid.height(); y++) {
                    WindowTiff.read(raw, row);
                    target.clear();
                    for (int x = 0; x < grid.width(); x++) {
                        int base = x * stride;
                        int scl = Short.toUnsignedInt(row.getShort(base + quality));
                        if (scl >= counts.length) throw new IOException("Unknown SCL class");
                        counts[scl]++;
                        for (int i = 0; i < scales.length; i++) {
                            int dn = Short.toUnsignedInt(row.getShort(base + offsets[i]));
                            target.putDouble(scales[i].reflectance(dn, scl));
                        }
                    }
                    output.write(target.array());
                }
                // All samples outside the polygon were cleared when writing the source window.
                counts[0] -= Integer.parseInt(metadata.getOrDefault("outside", "0"));
                for (int i = 0; i < counts.length; i++) metadata.put("scl." + i, Integer.toString(counts[i]));
            });
        }
    }
}
