CREATE TABLE account_change_counters (
    account_id uuid PRIMARY KEY,
    last_version bigint NOT NULL DEFAULT 0 CHECK (last_version >= 0)
);

CREATE TABLE change_events (
    account_id uuid NOT NULL REFERENCES account_change_counters(account_id),
    version bigint NOT NULL CHECK (version > 0),
    changes json NOT NULL CHECK (json_typeof(changes) = 'array' AND json_array_length(changes) > 0),
    PRIMARY KEY (account_id, version)
);

CREATE TABLE tasks (
    account_id uuid NOT NULL REFERENCES account_change_counters(account_id),
    task_id uuid NOT NULL,
    title_json text NOT NULL CHECK (json_typeof(title_json::json) = 'string'),
    description_json text CHECK (description_json IS NULL OR json_typeof(description_json::json) = 'string'),
    due_date date,
    priority text NOT NULL CHECK (priority IN ('LOW', 'MEDIUM', 'HIGH')),
    recurrence text NOT NULL CHECK (recurrence IN ('NONE', 'DAILY', 'WEEKLY', 'MONTHLY')),
    done boolean NOT NULL,
    created_at text NOT NULL,
    updated_at timestamptz NOT NULL,
    deleted_at timestamptz,
    version bigint NOT NULL CHECK (version > 0),
    parent_id uuid,
    PRIMARY KEY (account_id, task_id),
    UNIQUE (account_id, parent_id),
    FOREIGN KEY (account_id, parent_id) REFERENCES tasks(account_id, task_id),
    FOREIGN KEY (account_id, version) REFERENCES change_events(account_id, version) DEFERRABLE INITIALLY DEFERRED,
    CHECK (parent_id IS NULL OR parent_id <> task_id),
    CHECK (deleted_at IS NULL OR deleted_at = updated_at)
);
CREATE INDEX tasks_live_account_id_idx ON tasks(account_id, task_id) WHERE deleted_at IS NULL;

CREATE TABLE operation_receipts (
    account_id uuid NOT NULL REFERENCES account_change_counters(account_id),
    operation_id uuid NOT NULL,
    method text NOT NULL CHECK (method IN ('POST', 'PUT', 'DELETE')),
    target_id uuid NOT NULL,
    fingerprint bytea NOT NULL CHECK (octet_length(fingerprint) = 33),
    status integer NOT NULL CHECK (status IN (200, 201)),
    body bytea NOT NULL,
    event_version bigint,
    PRIMARY KEY (account_id, operation_id),
    FOREIGN KEY (account_id, event_version) REFERENCES change_events(account_id, version) DEFERRABLE INITIALLY DEFERRED
);
