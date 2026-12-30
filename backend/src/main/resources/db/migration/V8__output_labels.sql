ALTER TABLE workspace_draft ADD COLUMN output_labels jsonb NOT NULL DEFAULT '{}'
    CHECK (jsonb_typeof(output_labels) = 'object');
ALTER TABLE project_run ADD COLUMN output_labels jsonb NOT NULL DEFAULT '{}'
    CHECK (jsonb_typeof(output_labels) = 'object');
