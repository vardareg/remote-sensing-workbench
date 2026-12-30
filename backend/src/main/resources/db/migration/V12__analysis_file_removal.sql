-- Only outputs identified through deleted projects enter this set. A later
-- project deletion can release an output that was still shared the first time.
CREATE TABLE retired_analysis (
    artifact_id uuid PRIMARY KEY REFERENCES artifact ON DELETE CASCADE,
    interactive boolean NOT NULL DEFAULT false
);
CREATE TABLE analysis_dependency (
    consumer uuid NOT NULL REFERENCES artifact ON DELETE CASCADE,
    source uuid NOT NULL REFERENCES artifact ON DELETE CASCADE,
    PRIMARY KEY (consumer, source)
);
CREATE INDEX analysis_dependency_source ON analysis_dependency(source);

-- Uploaded inputs already have their own pins (V11). Standalone jobs may
-- instead bind any generated output directly, even an entire result bundle.
CREATE TABLE snapshot_analysis_input (
    snapshot_id uuid NOT NULL REFERENCES execution_snapshot ON DELETE CASCADE,
    artifact_id uuid NOT NULL REFERENCES artifact,
    PRIMARY KEY (snapshot_id, artifact_id)
);
CREATE INDEX snapshot_analysis_usage ON snapshot_analysis_input(artifact_id);
CREATE FUNCTION bound_analysis_inputs(binding json) RETURNS SETOF uuid
LANGUAGE sql IMMUTABLE AS $$
    SELECT DISTINCT (value #>> '{artifactId,value}')::uuid
    FROM json_each(binding->'inputs')
    WHERE value->>'type' NOT IN ('UPLOADED_GEOTIFF','UPLOADED_PRODUCT')
$$;
INSERT INTO snapshot_analysis_input
SELECT snapshot_id, ref FROM execution_snapshot, LATERAL bound_analysis_inputs(binding) ref;
CREATE FUNCTION pin_analysis_inputs() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO snapshot_analysis_input SELECT NEW.snapshot_id, bound_analysis_inputs(NEW.binding);
    RETURN NEW;
END;
$$;
CREATE TRIGGER pin_analysis_inputs AFTER INSERT ON execution_snapshot
FOR EACH ROW EXECUTE FUNCTION pin_analysis_inputs();

-- Map-click profiles are published outside the job's stage_output table.
INSERT INTO analysis_dependency
SELECT profile.artifact_id, raster.artifact_id FROM artifact profile
JOIN artifact raster ON raster.artifact_id::text = profile.metadata->>'preparedRasterId'
WHERE profile.logical_type='SPECTRAL_PROFILE' AND raster.logical_type='PREPARED_RASTER';
CREATE FUNCTION link_spectral_profile() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO analysis_dependency VALUES (NEW.artifact_id, (NEW.metadata->>'preparedRasterId')::uuid);
    RETURN NEW;
END;
$$;
CREATE TRIGGER link_spectral_profile AFTER INSERT ON artifact
FOR EACH ROW WHEN (NEW.logical_type='SPECTRAL_PROFILE' AND NEW.metadata ? 'preparedRasterId')
EXECUTE FUNCTION link_spectral_profile();

ALTER TABLE pending_upload_unlink RENAME TO pending_artifact_unlink;
