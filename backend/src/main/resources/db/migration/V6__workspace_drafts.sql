CREATE TABLE workspace_draft (
    project_id uuid PRIMARY KEY REFERENCES workspace_project,
    draft_version bigint NOT NULL DEFAULT 1 CHECK (draft_version > 0),
    schema_version integer NOT NULL CHECK (schema_version > 0),
    base_revision bigint CHECK (base_revision > 0),
    document json NOT NULL CHECK (json_typeof(document) = 'object'),
    layout jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(layout) = 'object'),
    provider_preference text,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE draft_input (
    project_id uuid NOT NULL REFERENCES workspace_draft,
    stage_id text NOT NULL,
    port_name text NOT NULL,
    artifact_id uuid NOT NULL REFERENCES artifact,
    PRIMARY KEY (project_id, stage_id, port_name)
);
CREATE INDEX input_usage ON draft_input (artifact_id, project_id);

CREATE TABLE workspace_event (
    event_id uuid PRIMARY KEY,
    project_id uuid NOT NULL REFERENCES workspace_project,
    created_at timestamptz NOT NULL DEFAULT now(),
    kind text NOT NULL,
    summary text NOT NULL
);
CREATE INDEX workspace_history ON workspace_event (project_id, created_at DESC, event_id DESC);
