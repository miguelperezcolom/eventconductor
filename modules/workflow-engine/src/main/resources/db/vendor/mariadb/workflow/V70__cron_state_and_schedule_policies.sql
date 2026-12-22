-- See db/migration/workflow/V70: cron state per schedule, and the catch-up and overlap settings of a schedule.
CREATE TABLE IF NOT EXISTS cron_state (
    state_key VARCHAR(64) NOT NULL,
    tracking_key TEXT NOT NULL,
    last_fire VARCHAR(64) NOT NULL,
    last_business_key TEXT,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (state_key)
);

ALTER TABLE cron_schedule ADD COLUMN IF NOT EXISTS misfire VARCHAR(16);
ALTER TABLE cron_schedule ADD COLUMN IF NOT EXISTS misfire_grace VARCHAR(32);
ALTER TABLE cron_schedule ADD COLUMN IF NOT EXISTS overlap_policy VARCHAR(16);
