CREATE TABLE artifact (
    artifact_id uuid PRIMARY KEY,
    logical_type text CHECK (logical_type IN (
        'UPLOADED_GEOTIFF', 'SOURCE_RASTER', 'PREPARED_RASTER',
        'DERIVED_RASTER', 'SPECTRAL_PROFILE', 'RESULT_BUNDLE'
    )),
    media_type text NOT NULL CHECK (btrim(media_type) <> ''),
    size_bytes bigint NOT NULL CHECK (size_bytes >= 0),
    digest_algorithm text NOT NULL CHECK (btrim(digest_algorithm) <> ''),
    digest text NOT NULL CHECK (btrim(digest) <> ''),
    storage_key text NOT NULL UNIQUE CHECK (btrim(storage_key) <> ''),
    metadata jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(metadata) = 'object'),
    created_at timestamptz NOT NULL DEFAULT now(),

    width integer CHECK (width > 0),
    height integer CHECK (height > 0),
    band_names text[] CHECK (cardinality(band_names) > 0 AND array_ndims(band_names) = 1
        AND array_position(band_names, NULL) IS NULL),
    no_data double precision,
    footprint geometry(Polygon, 4326),
    CONSTRAINT valid_footprint CHECK (
        NOT ST_IsEmpty(footprint) AND ST_IsValid(footprint)
        AND ST_XMin(footprint) >= -180 AND ST_XMax(footprint) <= 180
        AND ST_YMin(footprint) >= -90 AND ST_YMax(footprint) <= 90
    ),
    CONSTRAINT raster_fields CHECK (
        CASE WHEN logical_type IN ('SOURCE_RASTER', 'PREPARED_RASTER', 'DERIVED_RASTER')
            THEN width IS NOT NULL AND height IS NOT NULL AND band_names IS NOT NULL AND footprint IS NOT NULL
            ELSE width IS NULL AND height IS NULL AND band_names IS NULL AND footprint IS NULL AND no_data IS NULL
        END
    ),

    -- Only catalogued rasters can be targets of auxiliary preview references.
    raster_id uuid GENERATED ALWAYS AS (CASE WHEN width IS NOT NULL THEN artifact_id END) STORED UNIQUE,
    preview_of uuid REFERENCES artifact (raster_id),
    CONSTRAINT workflow_or_preview CHECK ((logical_type IS NULL) = (preview_of IS NOT NULL))
);

CREATE INDEX artifact_footprint_gist ON artifact USING gist (footprint);
CREATE INDEX artifact_preview_of_idx ON artifact (preview_of) WHERE preview_of IS NOT NULL;
