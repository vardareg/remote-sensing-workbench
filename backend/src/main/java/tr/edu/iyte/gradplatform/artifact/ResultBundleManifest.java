package tr.edu.iyte.gradplatform.artifact;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;

/** The stored JSON shape. Children keep their original catalogue identities. */
public record ResultBundleManifest(DataReference ndvi, DataReference ndwi, DataReference profile) {
    public ResultBundleManifest {
        requireChild("ndvi", ndvi, DataType.DERIVED_RASTER);
        requireChild("ndwi", ndwi, DataType.DERIVED_RASTER);
        requireChild("profile", profile, DataType.SPECTRAL_PROFILE);
    }

    private static void requireChild(String name, DataReference child, DataType expected) {
        if (child == null || child.type() != expected) {
            throw new IllegalArgumentException("Expected " + expected + " for bundle child " + name);
        }
    }
}
