-- Keep previously published revisions and their immutable execution JSON on the original arithmetic.
ALTER TABLE pipeline_revision ADD COLUMN calculation_policy text NOT NULL DEFAULT 'LEGACY'
    CHECK (calculation_policy IN ('LEGACY', 'SATELLITE_FLOAT64'));
ALTER TABLE pipeline_revision ALTER COLUMN calculation_policy SET DEFAULT 'SATELLITE_FLOAT64';
