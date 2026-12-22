-- EventConductor polling schema for MariaDB: the baseline at V1,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/polling reach at V1.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

CREATE TABLE IF NOT EXISTS poll_trigger_seen (
    workflow_id VARCHAR(255) NOT NULL,
    trigger_id VARCHAR(100) NOT NULL,
    item_key VARCHAR(64) NOT NULL,
    first_seen_at DATETIME(6) NOT NULL,
    last_seen_at DATETIME(6) NOT NULL,
    PRIMARY KEY (workflow_id, trigger_id, item_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS poll_trigger_state (
    workflow_id VARCHAR(255) NOT NULL,
    trigger_id VARCHAR(100) NOT NULL,
    cursor_value TEXT,
    initialized BOOLEAN NOT NULL,
    next_run_at DATETIME(6) NOT NULL,
    last_run_at DATETIME(6),
    last_outcome VARCHAR(20),
    last_error TEXT,
    last_found INT,
    last_started INT,
    consecutive_failures INT NOT NULL,
    run_id VARCHAR(36),
    lease_until DATETIME(6),
    last_run_id VARCHAR(36),
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (workflow_id, trigger_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX IF NOT EXISTS idx_poll_trigger_seen_last ON poll_trigger_seen (last_seen_at);

CREATE INDEX IF NOT EXISTS idx_poll_trigger_state_run ON poll_trigger_state (run_id);
