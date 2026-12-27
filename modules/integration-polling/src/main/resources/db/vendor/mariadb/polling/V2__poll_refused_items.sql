-- See db/migration/polling/V2. The character set is named so that it does not depend on the database's default.
ALTER TABLE poll_trigger_state ADD COLUMN IF NOT EXISTS refused_cursor TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
ALTER TABLE poll_trigger_state ADD COLUMN IF NOT EXISTS refused_at DATETIME(6);
ALTER TABLE poll_trigger_state ADD COLUMN IF NOT EXISTS refused_by VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
