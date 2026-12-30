package tr.edu.iyte.gradplatform.artifact;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.model.RasterMetadata;

/** Physical planes in a single reader output, in their on-disk order. */
public record SatelliteBands(int metres, List<String> roles) {
    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("B04", "red"), Map.entry("B08", "NIR"), Map.entry("B03", "green"),
            Map.entry("B8A", "NIR8A"), Map.entry("B11", "SWIR1"), Map.entry("B12", "SWIR2"),
            Map.entry("SR_B4", "red"), Map.entry("SR_B5", "NIR"), Map.entry("SR_B3", "green"),
            Map.entry("SR_B6", "SWIR1"), Map.entry("SR_B7", "SWIR2"));

    public SatelliteBands {
        roles = List.copyOf(roles);
    }

    public static int resolution(int version, Collection<String> bands) {
        if (version == 2) return 30;
        if (!bands.contains("SWIR1") && !bands.contains("SWIR2")) return 10;
        if (bands.contains("red") || bands.contains("green")) {
            throw new IllegalArgumentException("Connect the 10 m and 20 m indices to separate readers and preparations.");
        }
        return 20;
    }

    public static SatelliteBands select(int version, Collection<String> bands) {
        int metres = resolution(version, bands);
        var roles = new ArrayList<String>();
        if (metres == 10) {
            // Preserve the original profile and the exact P3–P6 replay facts.
            roles.addAll(bands.contains("green") ? Jp2Selection.WITH_GREEN : Jp2Selection.ROLES);
        } else if (metres == 20) {
            roles.add("B8A");
            if (bands.contains("SWIR1")) roles.add("B11");
            if (bands.contains("SWIR2")) roles.add("B12");
            roles.add("SCL");
        } else {
            if (bands.contains("red") || !bands.contains("SWIR1") && !bands.contains("SWIR2")) roles.add("SR_B4");
            roles.addAll(List.of("SR_B5", "QA_PIXEL", "QA_RADSAT"));
            if (bands.contains("green")) roles.add("SR_B3");
            if (bands.contains("SWIR1")) roles.add("SR_B6");
            if (bands.contains("SWIR2")) roles.add("SR_B7");
        }
        return new SatelliteBands(metres, roles);
    }

    /** Recover the same selection from an immutable binding, including pre-P7 runs. */
    public static Set<String> required(Map<String, String> facts) {
        var bands = new java.util.HashSet<String>();
        NAMES.forEach((code, name) -> {
            if (facts.containsKey(code + ".sha3") || facts.containsKey(code + ".sha512")) bands.add(name);
        });
        return Set.copyOf(bands);
    }

    /** Resolve a catalogue operation against the same native selection used by the reader. */
    public static String unavailable(ProductMetadata product, List<String> required) {
        if (required.isEmpty()) return null;
        SatelliteBands layout;
        try {
            layout = select(product.version(), required);
        } catch (IllegalArgumentException mixed) {
            return mixed.getMessage();
        }
        String missing = layout.missing(product);
        if (missing != null) return missing;
        var available = layout.prepared();
        for (String band : required) {
            String name = layout.metres == 20 && band.equals("NIR") ? "NIR8A" : band;
            if (available.stream().noneMatch(name::equalsIgnoreCase)) return "Missing band: " + band;
        }
        return null;
    }

    public String missing(ProductMetadata product) {
        for (var role : roles) {
            int step = role.equals("SCL") ? 20 : metres;
            if (product.grids().stream().noneMatch(g -> g.metres() == step
                    && g.bands().stream().anyMatch(b -> b.code().equals(role)))) {
                return "Missing " + role + " at " + step + " m";
            }
        }
        return null;
    }

    public List<String> optical() {
        return roles.stream().filter(NAMES::containsKey).toList();
    }

    public List<String> prepared() {
        return optical().stream().map(NAMES::get).toList();
    }

    public static SatelliteBands from(RasterMetadata grid) {
        var names = grid.bandNames().stream().filter(NAMES::containsKey).map(NAMES::get).toList();
        var expected = select(grid.metres() == 30 ? 2 : 1, names);
        if (expected.metres != grid.metres() || !expected.roles.equals(grid.bandNames())) {
            throw new IllegalArgumentException("Expected native optical and quality planes on one grid.");
        }
        return expected;
    }
}
