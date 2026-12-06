-- Target per-resource model (docs: conception/donnees). Lives in the dedicated "assistant" schema
-- so it never collides with the legacy template tables (tags, tasks, ...).

CREATE TABLE account (
    id uuid PRIMARY KEY,
    username varchar(200) NOT NULL UNIQUE,
    display_name varchar(80) NOT NULL,
    locale varchar(20) NOT NULL DEFAULT 'fr-FR',
    timezone varchar(64) NOT NULL DEFAULT 'Europe/Paris',
    ai_enabled boolean NOT NULL DEFAULT false,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE workspace (
    id uuid PRIMARY KEY,
    kind varchar(16) NOT NULL CHECK (kind IN ('personal', 'company')),
    name varchar(120) NOT NULL,
    owner_account_id uuid NOT NULL REFERENCES account (id),
    default_project_id uuid,
    ai_allowed boolean NOT NULL DEFAULT false,
    ai_daily_token_budget bigint NOT NULL DEFAULT 200000 CHECK (ai_daily_token_budget >= 0),
    voice_daily_seconds_budget bigint NOT NULL DEFAULT 1800 CHECK (voice_daily_seconds_budget >= 0),
    storage_limit_bytes bigint NOT NULL DEFAULT 1073741824 CHECK (storage_limit_bytes >= 0),
    storage_used_bytes bigint NOT NULL DEFAULT 0 CHECK (storage_used_bytes >= 0),
    storage_reserved_bytes bigint NOT NULL DEFAULT 0 CHECK (storage_reserved_bytes >= 0),
    deleted_at timestamptz,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX workspace_one_personal ON workspace (owner_account_id)
    WHERE kind = 'personal' AND deleted_at IS NULL;

CREATE TABLE membership (
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    account_id uuid NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    role varchar(16) NOT NULL CHECK (role IN ('owner', 'admin', 'editor', 'reader')),
    state varchar(16) NOT NULL DEFAULT 'active' CHECK (state IN ('active', 'revoked')),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, account_id)
);

CREATE TABLE project (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    name varchar(120) NOT NULL,
    description varchar(2000) NOT NULL DEFAULT '',
    archived_at timestamptz,
    deleted_at timestamptz,
    trash_batch uuid,
    created_by uuid,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX project_workspace ON project (workspace_id, created_at DESC, id DESC);

CREATE TABLE category (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    name varchar(60) NOT NULL,
    normalized_name varchar(60) NOT NULL,
    color varchar(7),
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, normalized_name)
);

CREATE TABLE tag (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    name varchar(60) NOT NULL,
    normalized_name varchar(60) NOT NULL,
    color varchar(7),
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, normalized_name)
);

CREATE TABLE note (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    project_id uuid NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    category_id uuid REFERENCES category (id) ON DELETE SET NULL,
    title varchar(200) NOT NULL,
    blocks jsonb NOT NULL DEFAULT '[]',
    body_text text NOT NULL DEFAULT '',
    search_vector tsvector GENERATED ALWAYS AS (
        to_tsvector('simple', coalesce(title, '') || ' ' || coalesce(body_text, ''))) STORED,
    deleted_at timestamptz,
    trash_batch uuid,
    created_by uuid,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX note_workspace ON note (workspace_id, created_at DESC, id DESC);
CREATE INDEX note_search ON note USING gin (search_vector);

CREATE TABLE note_tag (
    workspace_id uuid NOT NULL,
    note_id uuid NOT NULL REFERENCES note (id) ON DELETE CASCADE,
    tag_id uuid NOT NULL REFERENCES tag (id) ON DELETE CASCADE,
    PRIMARY KEY (workspace_id, note_id, tag_id)
);

CREATE TABLE note_revision (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    note_id uuid NOT NULL REFERENCES note (id) ON DELETE CASCADE,
    revision_no bigint NOT NULL,
    title varchar(200) NOT NULL,
    blocks jsonb NOT NULL,
    project_id_snapshot uuid NOT NULL,
    category_id_snapshot uuid,
    tag_ids_snapshot uuid[] NOT NULL DEFAULT '{}',
    actor_id uuid,
    origin varchar(16) NOT NULL CHECK (origin IN ('manual', 'ai', 'restoration', 'classification')),
    proposal_id uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, note_id, revision_no)
);

CREATE TABLE conversation (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    project_id uuid NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    title varchar(200) NOT NULL,
    subject varchar(80),
    deleted_at timestamptz,
    trash_batch uuid,
    created_by uuid,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE message (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    conversation_id uuid NOT NULL REFERENCES conversation (id) ON DELETE CASCADE,
    sequence_no bigint NOT NULL,
    role varchar(16) NOT NULL CHECK (role IN ('user', 'assistant')),
    text text NOT NULL DEFAULT '',
    status varchar(16) NOT NULL CHECK (status IN ('queued', 'streaming', 'completed', 'failed', 'cancelled')),
    reply_to_id uuid,
    created_by uuid,
    execution_id uuid,
    sources jsonb NOT NULL DEFAULT '[]',
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, conversation_id, sequence_no)
);

CREATE TABLE task (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    project_id uuid NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    name varchar(120) NOT NULL,
    kind varchar(32) NOT NULL CHECK (kind IN ('manual_reminder', 'ai_summary', 'ai_extract')),
    instructions varchar(4000) NOT NULL DEFAULT '',
    config jsonb NOT NULL DEFAULT '{}',
    enabled boolean NOT NULL DEFAULT true,
    schedule jsonb,
    next_run_at timestamptz,
    run_as_account_id uuid NOT NULL,
    deleted_at timestamptz,
    trash_batch uuid,
    created_by uuid,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX task_due ON task (next_run_at) WHERE next_run_at IS NOT NULL AND deleted_at IS NULL;

CREATE TABLE execution (
    id uuid PRIMARY KEY,
    workspace_id uuid REFERENCES workspace (id) ON DELETE CASCADE,
    project_id uuid,
    task_id uuid REFERENCES task (id) ON DELETE CASCADE,
    source_message_id uuid,
    requested_by uuid NOT NULL,
    kind varchar(32) NOT NULL,
    trigger varchar(16) NOT NULL CHECK (trigger IN ('manual', 'schedule', 'quick_action', 'system')),
    scheduled_for timestamptz,
    state varchar(16) NOT NULL CHECK (state IN ('queued', 'running', 'succeeded', 'failed', 'cancelled')),
    attempt integer NOT NULL DEFAULT 1,
    progress integer CHECK (progress BETWEEN 0 AND 100),
    input jsonb NOT NULL DEFAULT '{}',
    result jsonb,
    error jsonb,
    retry_of_execution_id uuid,
    lease_until timestamptz,
    event_floor bigint NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    started_at timestamptz,
    finished_at timestamptz,
    cancel_requested_at timestamptz,
    CHECK (workspace_id IS NOT NULL OR kind IN ('export', 'purge'))
);
CREATE UNIQUE INDEX execution_one_active_per_task ON execution (task_id)
    WHERE task_id IS NOT NULL AND state IN ('queued', 'running');
CREATE UNIQUE INDEX execution_occurrence ON execution (workspace_id, task_id, scheduled_for)
    WHERE scheduled_for IS NOT NULL;
CREATE INDEX execution_queue ON execution (state, created_at);

CREATE TABLE execution_event (
    id bigserial PRIMARY KEY,
    execution_id uuid NOT NULL REFERENCES execution (id) ON DELETE CASCADE,
    type varchar(16) NOT NULL CHECK (type IN ('state', 'delta', 'progress', 'completed', 'failed')),
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX execution_event_stream ON execution_event (execution_id, id);

CREATE TABLE proposal (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    project_id uuid NOT NULL,
    execution_id uuid NOT NULL,
    operation varchar(16) NOT NULL CHECK (operation IN ('create_note', 'update_note')),
    target_note_id uuid,
    base_version bigint,
    patch jsonb NOT NULL,
    sources jsonb NOT NULL DEFAULT '[]',
    rationale varchar(2000) NOT NULL DEFAULT '',
    confidence numeric(3, 2),
    state varchar(16) NOT NULL CHECK (state IN ('pending', 'accepted', 'rejected', 'stale', 'expired')),
    reject_reason varchar(500),
    reviewed_by uuid,
    reviewed_at timestamptz,
    result_note_id uuid,
    result_version bigint,
    undone_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    CHECK ((operation = 'update_note') = (target_note_id IS NOT NULL AND base_version IS NOT NULL))
);

CREATE TABLE file (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    account_id uuid NOT NULL,
    name varchar(255) NOT NULL,
    media_type varchar(100) NOT NULL,
    size_bytes bigint NOT NULL CHECK (size_bytes > 0),
    purpose varchar(16) NOT NULL CHECK (purpose IN ('attachment', 'voice', 'artifact', 'export')),
    state varchar(16) NOT NULL CHECK (state IN ('pending_upload', 'quarantined', 'scanning', 'clean', 'rejected',
        'expired')),
    sha256 varchar(64),
    scan_result_code varchar(40),
    upload_token_hash varchar(64),
    upload_expires_at timestamptz,
    expires_at timestamptz,
    deleted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE file_content (
    file_id uuid PRIMARY KEY REFERENCES file (id) ON DELETE CASCADE,
    content bytea NOT NULL
);

CREATE TABLE note_file (
    workspace_id uuid NOT NULL,
    note_id uuid NOT NULL REFERENCES note (id) ON DELETE CASCADE,
    file_id uuid NOT NULL REFERENCES file (id) ON DELETE CASCADE,
    PRIMARY KEY (workspace_id, note_id, file_id)
);

CREATE TABLE message_file (
    workspace_id uuid NOT NULL,
    message_id uuid NOT NULL REFERENCES message (id) ON DELETE CASCADE,
    file_id uuid NOT NULL REFERENCES file (id) ON DELETE CASCADE,
    PRIMARY KEY (workspace_id, message_id, file_id)
);

CREATE TABLE artifact (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    execution_id uuid NOT NULL REFERENCES execution (id) ON DELETE CASCADE,
    file_id uuid NOT NULL REFERENCES file (id) ON DELETE CASCADE,
    kind varchar(16) NOT NULL CHECK (kind IN ('pdf', 'presentation', 'diagram', 'export')),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (execution_id, kind)
);

CREATE TABLE transcription (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    account_id uuid NOT NULL,
    file_id uuid REFERENCES file (id) ON DELETE SET NULL,
    text text,
    status varchar(16) NOT NULL CHECK (status IN ('queued', 'running', 'completed', 'failed')),
    execution_id uuid NOT NULL,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE notification (
    id uuid PRIMARY KEY,
    workspace_id uuid REFERENCES workspace (id) ON DELETE CASCADE,
    account_id uuid NOT NULL,
    execution_id uuid,
    task_id uuid,
    kind varchar(32) NOT NULL,
    data jsonb NOT NULL DEFAULT '{}',
    read_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE consent (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    account_id uuid NOT NULL,
    purpose varchar(32) NOT NULL CHECK (purpose IN ('ai_processing', 'voice_processing')),
    policy_version varchar(32) NOT NULL,
    granted boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE audit_event (
    id uuid PRIMARY KEY,
    workspace_id uuid,
    actor_id uuid,
    action varchar(64) NOT NULL,
    resource_type varchar(32) NOT NULL,
    resource_id uuid,
    request_id varchar(64),
    outcome varchar(16) NOT NULL,
    metadata jsonb NOT NULL DEFAULT '{}',
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE idempotency_record (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL,
    route varchar(300) NOT NULL,
    key_hash varchar(64) NOT NULL,
    request_hash varchar(64) NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('in_progress', 'completed')),
    response_status integer,
    response_location varchar(500),
    response_content_type varchar(100),
    response_body bytea,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    UNIQUE (account_id, route, key_hash)
);

CREATE TABLE privacy_request (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL,
    workspace_id uuid,
    workspace_name varchar(120),
    kind varchar(32) NOT NULL CHECK (kind IN ('export', 'account_deletion', 'workspace_deletion')),
    state varchar(16) NOT NULL CHECK (state IN ('queued', 'running', 'succeeded', 'failed')),
    execution_id uuid,
    requested_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    error_code varchar(40),
    export_content bytea,
    download_expires_at timestamptz
);
CREATE UNIQUE INDEX privacy_request_one_active ON privacy_request
    (account_id, coalesce(workspace_id, '00000000-0000-0000-0000-000000000000'::uuid), kind)
    WHERE state IN ('queued', 'running');

CREATE TABLE quota_counter (
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    period date NOT NULL,
    resource varchar(16) NOT NULL CHECK (resource IN ('ai_tokens', 'voice_seconds')),
    used bigint NOT NULL DEFAULT 0 CHECK (used >= 0),
    reserved bigint NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    PRIMARY KEY (workspace_id, period, resource)
);
