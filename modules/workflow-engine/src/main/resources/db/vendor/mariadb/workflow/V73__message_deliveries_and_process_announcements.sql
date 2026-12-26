-- See db/migration/workflow/V73. The character set is named so that it does not depend on the database's default (see V71).
CREATE TABLE IF NOT EXISTS message_delivery (
    delivery_key VARCHAR(64) NOT NULL,
    taken_by LONGTEXT,
    taken_at DATETIME(6) NOT NULL,
    PRIMARY KEY (delivery_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX IF NOT EXISTS idx_message_delivery_taken_at ON message_delivery (taken_at);

ALTER TABLE process_entity ADD COLUMN IF NOT EXISTS announced_at DATETIME(6);
