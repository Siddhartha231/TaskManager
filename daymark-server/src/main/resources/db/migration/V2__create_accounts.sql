CREATE TABLE accounts (
    account_id uuid PRIMARY KEY,
    github_user_id bigint UNIQUE CHECK (github_user_id > 0),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Drain legacy writers before rollout. This lock prevents an in-flight V1 writer
-- from inserting a counter between the backfill and the foreign key creation.
LOCK TABLE account_change_counters IN ACCESS EXCLUSIVE MODE;
INSERT INTO accounts (account_id) SELECT account_id FROM account_change_counters;
ALTER TABLE account_change_counters
    ADD CONSTRAINT account_change_counters_account_fk FOREIGN KEY (account_id) REFERENCES accounts(account_id);
