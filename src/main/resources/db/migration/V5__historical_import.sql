CREATE TABLE historical_import (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL,
    source_version bigint NOT NULL,
    source_hash varchar(64) NOT NULL,
    targets jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz
);
CREATE UNIQUE INDEX historical_import_once ON historical_import ((true)) WHERE completed_at IS NOT NULL;

CREATE TABLE historical_mapping (
    import_id uuid NOT NULL REFERENCES historical_import(id),
    kind varchar(32) NOT NULL,
    legacy_id text NOT NULL,
    workspace_id uuid NOT NULL,
    resource_id uuid NOT NULL,
    PRIMARY KEY (import_id, kind, legacy_id)
);

-- Prepared discussions are deliberately not conversations/messages: never feed the chat.
CREATE TABLE historical_preparation (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace(id) ON DELETE CASCADE,
    project_id uuid NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    payload jsonb NOT NULL
);

CREATE FUNCTION public.protect_imported_assistant_state() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- Same transaction lock as the importer, including writers started before confirmation.
    PERFORM pg_advisory_xact_lock(735602141);
    IF EXISTS (SELECT 1 FROM assistant.historical_import WHERE completed_at IS NOT NULL) THEN
        RAISE EXCEPTION 'Historical Assistant state is read only after import' USING ERRCODE = '55000';
    END IF;
    RETURN NULL;
END;
$$;

-- The legacy JPA table may not have been provisioned on a fresh installation yet.
DO $$
BEGIN
    IF to_regclass('public.assistant_state') IS NOT NULL THEN
        CREATE TRIGGER assistant_state_import_guard BEFORE INSERT OR UPDATE OR DELETE
            ON public.assistant_state FOR EACH STATEMENT
            EXECUTE FUNCTION public.protect_imported_assistant_state();
    END IF;
END;
$$;
