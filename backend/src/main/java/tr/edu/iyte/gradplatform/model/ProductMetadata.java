package tr.edu.iyte.gradplatform.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Version 1 describes compact SAFE. Version 2 describes Landsat Collection 2 surface reflectance. */
public record ProductMetadata(int version, String productId, String granule, String baseline, Instant acquiredAt,
                              Instant tileTime, String gdalVersion, String previewBand, Map<Integer, String> qualityClasses,
                              List<Grid> grids, Map<String, String> limitations) {
    public ProductMetadata {
        qualityClasses = Map.copyOf(qualityClasses);
        grids = List.copyOf(grids);
        limitations = Map.copyOf(limitations);
    }

    public record Grid(int metres, int epsg, List<Integer> transform, int width, int height,
                       int noData, List<Band> bands) {
        public Grid {
            transform = List.copyOf(transform);
            bands = List.copyOf(bands);
        }
    }

    /** BOA uses (DN + offset) / quantification. SR uses DN * multiplier + additive. QA is unscaled. */
    public record Band(String code, String role, String unit, Integer offset, Integer quantification,
                       long bytes, String sha3,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String sha512,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Double multiplier,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Double additive) {
        public Band(String code, String role, String unit, Integer offset, Integer quantification, long bytes, String sha3) {
            this(code, role, unit, offset, quantification, bytes, sha3, null, null, null);
        }
    }
}
