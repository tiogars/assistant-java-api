ALTER TABLE conversation ADD COLUMN context_version bigint NOT NULL DEFAULT 1;
ALTER TABLE conversation ADD COLUMN context_project_ids uuid[] NOT NULL DEFAULT '{}';
ALTER TABLE message ADD COLUMN context_version bigint NOT NULL DEFAULT 1;
ALTER TABLE message ADD COLUMN context_project_ids uuid[] NOT NULL DEFAULT '{}';
UPDATE message m SET context_project_ids = ARRAY[c.project_id]
FROM conversation c WHERE c.id = m.conversation_id;

CREATE TABLE pdf_text_page (
    file_id uuid NOT NULL REFERENCES file(id) ON DELETE CASCADE,
    sha256 varchar(64) NOT NULL,
    page_no integer NOT NULL,
    text text NOT NULL,
    search_vector tsvector GENERATED ALWAYS AS (to_tsvector('simple', text)) STORED,
    PRIMARY KEY (file_id, page_no)
);
CREATE INDEX pdf_page_search ON pdf_text_page USING gin(search_vector);
ALTER TABLE file ADD COLUMN pdf_index_state varchar(16) NOT NULL DEFAULT 'pending';
ALTER TABLE file ADD COLUMN pdf_index_error varchar(64);

ALTER TABLE proposal DROP CONSTRAINT proposal_operation_check;
ALTER TABLE proposal DROP CONSTRAINT proposal_check;
ALTER TABLE proposal ADD COLUMN target_task_id uuid REFERENCES task(id);
ALTER TABLE proposal ADD COLUMN result_task_id uuid REFERENCES task(id);
ALTER TABLE proposal ADD COLUMN context_version bigint;
ALTER TABLE proposal ADD COLUMN before_snapshot jsonb;
ALTER TABLE proposal ADD CONSTRAINT proposal_operation_check
    CHECK (operation IN ('create_note', 'update_note', 'trash_note', 'create_task', 'update_task'));
ALTER TABLE proposal ADD CONSTRAINT proposal_target_check CHECK (
    (operation IN ('update_note', 'trash_note') AND target_note_id IS NOT NULL
        AND target_task_id IS NULL AND base_version IS NOT NULL)
    OR (operation = 'update_task' AND target_task_id IS NOT NULL
        AND target_note_id IS NULL AND base_version IS NOT NULL)
    OR (operation IN ('create_note', 'create_task') AND target_note_id IS NULL
        AND target_task_id IS NULL AND base_version IS NULL)
);
