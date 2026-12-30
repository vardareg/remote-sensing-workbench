-- Keep the complete binding, including scalar number representations, independent
-- of later pipeline revisions, plugin registration and server configuration.
CREATE TABLE execution_snapshot (
    snapshot_id uuid PRIMARY KEY,
    pipeline_id text NOT NULL,
    revision bigint NOT NULL,
    binding json NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (pipeline_id, revision) REFERENCES pipeline_revision (pipeline_id, revision),
    CHECK ((binding #>> '{definition,id}') IS NOT DISTINCT FROM pipeline_id),
    CHECK ((binding #>> '{definition,revision}')::bigint IS NOT DISTINCT FROM revision),
    CHECK (json_typeof(binding -> 'stages') IS NOT DISTINCT FROM 'object'),
    CHECK (json_typeof(binding -> 'inputs') IS NOT DISTINCT FROM 'object')
);

CREATE FUNCTION reject_snapshot_update() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Execution snapshots are immutable' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER immutable_execution_snapshot BEFORE UPDATE ON execution_snapshot
    FOR EACH ROW EXECUTE FUNCTION reject_snapshot_update();

-- Job progress is derived from the equally weighted persisted stage percentages.
CREATE TABLE execution_job (
    job_id uuid PRIMARY KEY,
    snapshot_id uuid NOT NULL UNIQUE REFERENCES execution_snapshot,
    state text NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    submitted_at timestamptz NOT NULL DEFAULT now(),
    started_at timestamptz,
    finished_at timestamptz,
    updated_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((state IN ('SUCCEEDED', 'FAILED')) = (finished_at IS NOT NULL)),
    CHECK (state = 'FAILED' OR (state = 'QUEUED') = (started_at IS NULL)),
    CHECK (submitted_at <= updated_at AND submitted_at <= started_at AND started_at <= updated_at
        AND coalesce(started_at, submitted_at) <= finished_at AND finished_at <= updated_at)
);

CREATE TABLE stage_execution (
    job_id uuid NOT NULL REFERENCES execution_job,
    stage_id text NOT NULL CHECK (btrim(stage_id) <> ''),
    plan_position integer NOT NULL CHECK (plan_position >= 0),
    state text NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'SKIPPED')),
    progress smallint NOT NULL DEFAULT 0 CHECK (progress BETWEEN 0 AND 100),
    started_at timestamptz,
    finished_at timestamptz,
    updated_at timestamptz NOT NULL DEFAULT now(),
    skip_reason text CHECK (btrim(skip_reason) <> ''),
    causal_stage_id text,
    PRIMARY KEY (job_id, stage_id),
    UNIQUE (job_id, plan_position),
    FOREIGN KEY (job_id, causal_stage_id) REFERENCES stage_execution (job_id, stage_id),
    CHECK ((state = 'SKIPPED') = (skip_reason IS NOT NULL)),
    CHECK (causal_stage_id IS NULL OR (state = 'SKIPPED' AND causal_stage_id <> stage_id)),
    CHECK ((state IN ('PENDING', 'SKIPPED')) = (started_at IS NULL)),
    CHECK ((state IN ('SUCCEEDED', 'FAILED', 'SKIPPED')) = (finished_at IS NOT NULL)),
    CHECK (started_at <= updated_at AND started_at <= finished_at AND finished_at <= updated_at),
    CHECK ((state = 'SUCCEEDED') = (progress = 100)),
    CHECK (state NOT IN ('PENDING', 'SKIPPED') OR progress = 0)
);

-- A terminal result names an existing stage output, never a second artifact copy.
CREATE TABLE stage_output (
    job_id uuid NOT NULL,
    stage_id text NOT NULL,
    port_name text NOT NULL CHECK (btrim(port_name) <> ''),
    artifact_id uuid NOT NULL REFERENCES artifact,
    PRIMARY KEY (job_id, stage_id, port_name),
    FOREIGN KEY (job_id, stage_id) REFERENCES stage_execution
);

CREATE TABLE job_result (
    job_id uuid NOT NULL,
    result_name text NOT NULL CHECK (btrim(result_name) <> ''),
    stage_id text NOT NULL,
    port_name text NOT NULL,
    PRIMARY KEY (job_id, result_name),
    FOREIGN KEY (job_id, stage_id, port_name) REFERENCES stage_output
);

-- A failed stage and its job share one root cause. Admission can fail before any stage runs.
CREATE TABLE execution_failure (
    job_id uuid PRIMARY KEY REFERENCES execution_job,
    stage_id text,
    code text NOT NULL CHECK (btrim(code) <> ''),
    message text NOT NULL CHECK (btrim(message) <> ''),
    occurred_at timestamptz NOT NULL DEFAULT now(),
    plugin_id text,
    plugin_version text,
    correlation_id text,
    FOREIGN KEY (job_id, stage_id) REFERENCES stage_execution,
    CHECK ((plugin_id IS NULL) = (plugin_version IS NULL))
);
