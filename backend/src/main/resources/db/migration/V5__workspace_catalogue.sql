CREATE TABLE workspace_project (
    project_id uuid PRIMARY KEY,
    pipeline_id text UNIQUE NOT NULL,
    client_request_id uuid UNIQUE NOT NULL,
    creation_command jsonb NOT NULL,
    project_version bigint NOT NULL DEFAULT 1 CHECK (project_version > 0),
    display_name text NOT NULL CHECK (length(btrim(display_name)) BETWEEN 1 AND 120),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX project_recent ON workspace_project (updated_at DESC, project_id DESC);

CREATE TABLE library_item (
    item_id uuid PRIMARY KEY,
    upload_id uuid UNIQUE NOT NULL REFERENCES artifact,
    display_name text NOT NULL CHECK (btrim(display_name) <> ''),
    created_at timestamptz NOT NULL DEFAULT now(),
    inspection_state text NOT NULL CHECK (inspection_state IN ('READY','UNSUPPORTED','ERROR')),
    error_code text,
    raster jsonb,
    CHECK ((inspection_state = 'READY') = (error_code IS NULL)),
    CHECK ((inspection_state = 'READY') = (raster IS NOT NULL)),
    CHECK (jsonb_typeof(raster) = 'object')
);
CREATE INDEX library_recent ON library_item (created_at DESC, item_id DESC);
