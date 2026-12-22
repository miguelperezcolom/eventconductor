-- Messages kept for WAIT_FOR_MESSAGE steps with a `buffer`: one that arrives before any step is waiting for it
-- is stored here when a deployed step waiting for its name declares a buffer, and the first such step to start
-- waiting under its name and correlation key takes it (the row is deleted). subscription_key is a SHA-256 of the
-- name and key, so the lookup is one short indexed column on every database whatever the length of the key.
-- Rows nobody took are purged once past expires_at.
--
-- Plain portable DDL with IF NOT EXISTS: it also runs over a schema ddl-auto created from BufferedMessageEntity.
CREATE TABLE IF NOT EXISTS buffered_message (
    id               VARCHAR(64)   NOT NULL PRIMARY KEY,
    subscription_key VARCHAR(64)   NOT NULL,
    message_name     VARCHAR(255)  NOT NULL,
    correlation_key  VARCHAR(1024),
    payload          TEXT,
    received_at      TIMESTAMP     NOT NULL,
    expires_at       TIMESTAMP     NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_buffered_message_key_received ON buffered_message (subscription_key, received_at);
CREATE INDEX IF NOT EXISTS idx_buffered_message_expires_at ON buffered_message (expires_at);
CREATE INDEX IF NOT EXISTS idx_buffered_message_name_received ON buffered_message (message_name, received_at);
