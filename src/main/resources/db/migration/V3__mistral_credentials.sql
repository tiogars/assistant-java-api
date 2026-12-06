CREATE TABLE mistral_credential (
    account_id uuid PRIMARY KEY REFERENCES account(id) ON DELETE CASCADE,
    encrypted_key bytea,
    encryption_key_id varchar(64),
    model varchar(120) NOT NULL DEFAULT 'mistral-small-latest',
    version bigint NOT NULL DEFAULT 1,
    updated_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((encrypted_key IS NULL) = (encryption_key_id IS NULL))
);
