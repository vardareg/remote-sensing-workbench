package tr.edu.iyte.gradplatform.model;

public enum DataType {
    UPLOADED_GEOTIFF,
    UPLOADED_PRODUCT,
    SOURCE_RASTER,
    PREPARED_RASTER,
    DERIVED_RASTER,
    SPECTRAL_PROFILE,
    RESULT_BUNDLE,
    THRESHOLD_REPORT;

    public boolean isUpload() {
        return this == UPLOADED_GEOTIFF || this == UPLOADED_PRODUCT;
    }
}
