CREATE TABLE project_run (
    job_id uuid PRIMARY KEY REFERENCES execution_job,
    project_id uuid NOT NULL REFERENCES workspace_project,
    request_id uuid NOT NULL,
    draft_version bigint CHECK (draft_version > 0),
    replayed_from uuid,
    input_names jsonb NOT NULL CHECK (jsonb_typeof(input_names) = 'object'),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (project_id, request_id),
    UNIQUE (project_id, job_id),
    FOREIGN KEY (project_id, replayed_from) REFERENCES project_run (project_id, job_id),
    CHECK ((draft_version IS NULL) <> (replayed_from IS NULL))
);
CREATE INDEX project_run_recent ON project_run (project_id, created_at DESC, job_id DESC);
