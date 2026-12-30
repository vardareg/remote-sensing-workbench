-- The grid used by the reader and the stored payload are immutable. Repair only
-- catalogue geometries whose old four corners corroborate all native grid fields.
CREATE TEMP TABLE footprint_review ON COMMIT DROP AS
WITH grids AS (
    SELECT artifact_id, footprint, width, height,
        metadata ?| ARRAY['nativeSrid','nativeMetres','nativeWest','nativeNorth'] AS has_native,
        CASE WHEN (metadata->>'nativeSrid') ~ '^[0-9]{5}$' THEN (metadata->>'nativeSrid')::integer END AS srid,
        CASE WHEN (metadata->>'nativeMetres') IN ('10','20','30')
            THEN (metadata->>'nativeMetres')::integer END AS step,
        CASE WHEN pg_input_is_valid(metadata->>'nativeWest', 'double precision')
            THEN (metadata->>'nativeWest')::double precision END AS west,
        CASE WHEN pg_input_is_valid(metadata->>'nativeNorth', 'double precision')
            THEN (metadata->>'nativeNorth')::double precision END AS north
    FROM artifact WHERE footprint IS NOT NULL
), envelopes AS (
    SELECT artifact_id, footprint, has_native,
        CASE WHEN (srid BETWEEN 32601 AND 32660 OR srid BETWEEN 32701 AND 32760)
                AND width <= 12000 AND height <= 12000
                AND west >= -100000 AND west + width::float8 * step <= 1210000
                AND north <= 10200000 AND north - height::float8 * step >=
                    CASE WHEN srid BETWEEN 32601 AND 32660 AND step=30 THEN -10000000 ELSE -110000 END
            THEN ST_MakeEnvelope(west, north - height::float8 * step, west + width::float8 * step, north, srid)
        END AS native_grid
    FROM grids
), candidates AS MATERIALIZED (
    SELECT artifact_id, footprint, has_native, native_grid,
        CASE WHEN ST_Equals(footprint, ST_Transform(native_grid, 4326))
            THEN ST_Transform(ST_Segmentize(native_grid, 1000), 4326)
        END AS replacement
    FROM envelopes
)
SELECT artifact_id, replacement,
    CASE WHEN NOT has_native THEN 'geographic'
         WHEN native_grid IS NULL THEN 'missing or invalid native grid'
         WHEN replacement IS NULL THEN 'grid and original footprint disagree'
         WHEN NOT ST_IsValid(replacement) OR ST_XMax(replacement)-ST_XMin(replacement) >= 180
            THEN 'invalid or wrapped footprint'
         WHEN ST_OrderingEquals(footprint, replacement) THEN 'unchanged'
         ELSE 'repair' END AS decision
FROM candidates;

DO $$
DECLARE group_count record;
BEGIN
    FOR group_count IN SELECT decision, count(*) AS total FROM footprint_review GROUP BY decision ORDER BY decision LOOP
        RAISE NOTICE 'Raster footprint review: % = %', group_count.decision, group_count.total;
    END LOOP;
END;
$$;

UPDATE artifact a SET footprint=r.replacement
FROM footprint_review r WHERE a.artifact_id=r.artifact_id AND r.decision='repair';
