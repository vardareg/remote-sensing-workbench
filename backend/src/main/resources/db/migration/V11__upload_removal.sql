-- Pin uploaded inputs even after the corresponding project draft changes.
CREATE TABLE snapshot_upload (
    snapshot_id uuid NOT NULL REFERENCES execution_snapshot ON DELETE CASCADE,
    upload_id uuid NOT NULL REFERENCES artifact,
    PRIMARY KEY (snapshot_id, upload_id)
);
CREATE INDEX snapshot_upload_usage ON snapshot_upload (upload_id);

CREATE FUNCTION bound_uploads(binding json) RETURNS SETOF uuid
LANGUAGE sql IMMUTABLE AS $$
    SELECT DISTINCT (value #>> '{artifactId,value}')::uuid
    FROM json_each(binding->'inputs')
    WHERE value->>'type' IN ('UPLOADED_GEOTIFF','UPLOADED_PRODUCT')
$$;

INSERT INTO snapshot_upload
SELECT s.snapshot_id, u FROM execution_snapshot s, LATERAL bound_uploads(s.binding) u;

CREATE FUNCTION pin_snapshot_uploads() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO snapshot_upload SELECT NEW.snapshot_id, bound_uploads(NEW.binding);
    RETURN NEW;
END;
$$;
CREATE TRIGGER pin_snapshot_uploads AFTER INSERT ON execution_snapshot
FOR EACH ROW EXECUTE FUNCTION pin_snapshot_uploads();

-- Commit the exact private object names before attempting filesystem cleanup.
CREATE TABLE pending_upload_unlink (
    artifact_id uuid PRIMARY KEY,
    item_id uuid NOT NULL,
    storage_key text NOT NULL CHECK (storage_key = artifact_id::text)
);
CREATE INDEX pending_upload_item ON pending_upload_unlink (item_id);
