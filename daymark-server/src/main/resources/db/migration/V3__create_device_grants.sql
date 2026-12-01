ALTER TABLE accounts
    ADD COLUMN github_login text;

CREATE TABLE device_grants (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES accounts(account_id),
    family_id uuid NOT NULL,
    token_digest bytea NOT NULL UNIQUE CHECK (octet_length(token_digest) = 32),
    created_at timestamptz NOT NULL,
    last_used_at timestamptz NOT NULL,
    replaced_by uuid NULL REFERENCES device_grants(id),
    replaced_at timestamptz NULL,
    revoked_at timestamptz NULL,
    CHECK (replaced_by IS NULL OR replaced_by <> id),
    CHECK ((replaced_by IS NULL) = (replaced_at IS NULL))
);

CREATE INDEX device_grants_family_id_idx ON device_grants(family_id);
CREATE INDEX device_grants_account_id_idx ON device_grants(account_id);
