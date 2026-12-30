CREATE TABLE pipeline_revision (
    pipeline_id text NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    -- Preserve JSON number representations when reloading scalar parameters.
    definition json NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (pipeline_id, revision),
    CHECK ((definition ->> 'id') IS NOT DISTINCT FROM pipeline_id),
    CHECK ((definition ->> 'revision')::bigint IS NOT DISTINCT FROM revision)
);
