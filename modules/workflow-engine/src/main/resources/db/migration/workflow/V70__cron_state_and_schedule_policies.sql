-- Cron starts survive a restart or a move to another pod: per schedule (its tracking key, kept as a SHA-256 so
-- the primary key is short on every database), the occurrence fired last — a ZonedDateTime in ISO text, the zone
-- being the schedule's — and the business key of the process started last (for `overlap: skip`). Written by the
-- node holding the cron lock, at the end of each scan.
--
-- cron_schedule gets the catch-up and overlap settings of an entry from a cron.yaml or the UI/API: misfire
-- (fireOnce | fireAll | skip), misfire_grace (ISO-8601 duration) and overlap_policy (allow | skip); null means
-- the default.
--
-- Plain portable DDL with IF NOT EXISTS: it also runs over a schema ddl-auto created from the entities.
CREATE TABLE IF NOT EXISTS cron_state (
    state_key         VARCHAR(64)   NOT NULL PRIMARY KEY,
    tracking_key      VARCHAR(1024) NOT NULL,
    last_fire         VARCHAR(64)   NOT NULL,
    last_business_key VARCHAR(1024),
    updated_at        TIMESTAMP     NOT NULL
);

ALTER TABLE cron_schedule ADD COLUMN IF NOT EXISTS misfire VARCHAR(16);
ALTER TABLE cron_schedule ADD COLUMN IF NOT EXISTS misfire_grace VARCHAR(32);
ALTER TABLE cron_schedule ADD COLUMN IF NOT EXISTS overlap_policy VARCHAR(16);
