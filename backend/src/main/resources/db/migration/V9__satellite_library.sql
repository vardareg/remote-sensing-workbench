-- Products have no raster fields or graph ports. Their PNGs use an independent, typed parent key.
ALTER TABLE artifact
    DROP CONSTRAINT artifact_logical_type_check,
    ADD CONSTRAINT artifact_logical_type_check CHECK (logical_type IN (
        'UPLOADED_GEOTIFF', 'SOURCE_RASTER', 'PREPARED_RASTER', 'DERIVED_RASTER',
        'SPECTRAL_PROFILE', 'RESULT_BUNDLE', 'UPLOADED_PRODUCT'
    )),
    ADD COLUMN product_id uuid GENERATED ALWAYS AS
        (CASE WHEN logical_type = 'UPLOADED_PRODUCT' THEN artifact_id END) STORED UNIQUE,
    ADD COLUMN product_preview_of uuid UNIQUE REFERENCES artifact(product_id),
    DROP CONSTRAINT workflow_or_preview,
    ADD CONSTRAINT workflow_or_preview CHECK (
        num_nonnulls(logical_type, preview_of, product_preview_of) = 1
        AND (product_preview_of IS NULL OR (media_type = 'image/png' AND size_bytes BETWEEN 1 AND 1048576))
    );

-- V5 rows retain the original raster, error and readiness invariants.
ALTER TABLE library_item
    DROP CONSTRAINT library_item_inspection_state_check,
    DROP CONSTRAINT library_item_check,
    DROP CONSTRAINT library_item_check1,
    ADD COLUMN product_request_id uuid UNIQUE,
    ADD COLUMN product_upload uuid GENERATED ALWAYS AS
        (CASE WHEN product_request_id IS NOT NULL THEN upload_id END) STORED REFERENCES artifact(product_id),
    ADD COLUMN acquired_at timestamptz,
    ADD COLUMN product jsonb,
    ADD COLUMN coverage geometry(Polygon,4326),
    ADD CONSTRAINT inspection_status CHECK (
        inspection_state IN ('PENDING','READY','UNSUPPORTED','ERROR')
        AND (inspection_state IN ('READY','PENDING')) = (error_code IS NULL)
    ),
    ADD CONSTRAINT inspected_content CHECK (
        (inspection_state = 'READY' AND product_request_id IS NULL) = (raster IS NOT NULL)
        AND (inspection_state = 'READY' AND product_request_id IS NOT NULL) = (product IS NOT NULL)
        AND (inspection_state <> 'PENDING' OR product_request_id IS NOT NULL)
        AND (product IS NULL) = (acquired_at IS NULL)
        AND (product IS NULL) = (coverage IS NULL)
        AND (product IS NULL OR (jsonb_typeof(product) = 'object' AND product ? 'version'))
    ),
    ADD CONSTRAINT valid_product_coverage CHECK (
        NOT ST_IsEmpty(coverage) AND ST_IsValid(coverage)
        AND ST_XMin(coverage) >= -180 AND ST_XMax(coverage) <= 180
        AND ST_YMin(coverage) >= -90 AND ST_YMax(coverage) <= 90
        AND ST_XMax(coverage) - ST_XMin(coverage) < 180
    );
CREATE INDEX library_coverage_gist ON library_item USING gist (coverage);
CREATE INDEX artifact_product_digest ON artifact (digest) WHERE logical_type = 'UPLOADED_PRODUCT';
