-- Polling triggers (integration-polling): the state of each poll — its cursor, when it runs next, how it last
-- went, its consecutive failures and the lease of the run in flight — and the items each poll has seen.
CREATE TABLE IF NOT EXISTS poll_trigger_state (
    workflow_id          VARCHAR(255)  NOT NULL,
    trigger_id           VARCHAR(100)  NOT NULL,
    cursor_value         VARCHAR(4000),
    initialized          BOOLEAN       NOT NULL,
    next_run_at          TIMESTAMP     NOT NULL,
    last_run_at          TIMESTAMP,
    last_outcome         VARCHAR(20),
    last_error           VARCHAR(2000),
    last_found           INTEGER,
    last_started         INTEGER,
    consecutive_failures INTEGER       NOT NULL,
    run_id               VARCHAR(36),
    lease_until          TIMESTAMP,
    last_run_id          VARCHAR(36),
    updated_at           TIMESTAMP     NOT NULL,
    PRIMARY KEY (workflow_id, trigger_id)
);

CREATE INDEX IF NOT EXISTS idx_poll_trigger_state_run ON poll_trigger_state (run_id);

-- One row per item a poll has seen, by the SHA-256 of its id: an item seen is never started again while it keeps
-- appearing; one that stopped appearing is forgotten after workflow.poll.seen-retention.
CREATE TABLE IF NOT EXISTS poll_trigger_seen (
    workflow_id   VARCHAR(255) NOT NULL,
    trigger_id    VARCHAR(100) NOT NULL,
    item_key      VARCHAR(64)  NOT NULL,
    first_seen_at TIMESTAMP    NOT NULL,
    last_seen_at  TIMESTAMP    NOT NULL,
    PRIMARY KEY (workflow_id, trigger_id, item_key)
);

CREATE INDEX IF NOT EXISTS idx_poll_trigger_seen_last ON poll_trigger_seen (last_seen_at);
