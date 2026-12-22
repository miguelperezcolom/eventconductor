-- See db/migration/workflow/V69: messages kept for WAIT_FOR_MESSAGE steps with a `buffer`.
CREATE TABLE IF NOT EXISTS buffered_message (
    id VARCHAR(64) NOT NULL,
    subscription_key VARCHAR(64) NOT NULL,
    message_name VARCHAR(255) NOT NULL,
    correlation_key TEXT,
    payload LONGTEXT,
    received_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX IF NOT EXISTS idx_buffered_message_key_received ON buffered_message (subscription_key, received_at);
CREATE INDEX IF NOT EXISTS idx_buffered_message_expires_at ON buffered_message (expires_at);
CREATE INDEX IF NOT EXISTS idx_buffered_message_name_received ON buffered_message (message_name, received_at);
