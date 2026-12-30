-- A report is an immutable JSON result. The existing raster and preview constraints still apply.
ALTER TABLE artifact
    DROP CONSTRAINT artifact_logical_type_check,
    ADD CONSTRAINT artifact_logical_type_check CHECK (logical_type IN (
        'UPLOADED_GEOTIFF', 'SOURCE_RASTER', 'PREPARED_RASTER', 'DERIVED_RASTER',
        'SPECTRAL_PROFILE', 'RESULT_BUNDLE', 'UPLOADED_PRODUCT', 'THRESHOLD_REPORT'
    ));
