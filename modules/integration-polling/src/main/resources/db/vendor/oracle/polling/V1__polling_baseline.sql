-- EventConductor polling schema for Oracle: the baseline at V1,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/polling reach at V1.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

-- Each statement is idempotent (ORA-00955 / ORA-01408 / ORA-02260 / ORA-02261 are ignored), so it adopts a
-- schema built by ddl-auto and runs on Oracle 19c, which has no IF NOT EXISTS.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE poll_trigger_seen (
    workflow_id VARCHAR2(255 CHAR) NOT NULL,
    trigger_id VARCHAR2(100 CHAR) NOT NULL,
    item_key VARCHAR2(64 CHAR) NOT NULL,
    first_seen_at TIMESTAMP(6) NOT NULL,
    last_seen_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_poll_trigger_seen PRIMARY KEY (workflow_id, trigger_id, item_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE poll_trigger_state (
    workflow_id VARCHAR2(255 CHAR) NOT NULL,
    trigger_id VARCHAR2(100 CHAR) NOT NULL,
    cursor_value VARCHAR2(4000 CHAR),
    initialized NUMBER(1) NOT NULL,
    next_run_at TIMESTAMP(6) NOT NULL,
    last_run_at TIMESTAMP(6),
    last_outcome VARCHAR2(20 CHAR),
    last_error VARCHAR2(2000 CHAR),
    last_found NUMBER(10),
    last_started NUMBER(10),
    consecutive_failures NUMBER(10) NOT NULL,
    run_id VARCHAR2(36 CHAR),
    lease_until TIMESTAMP(6),
    last_run_id VARCHAR2(36 CHAR),
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_poll_trigger_state PRIMARY KEY (workflow_id, trigger_id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_poll_trigger_seen_last ON poll_trigger_seen (last_seen_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_poll_trigger_state_run ON poll_trigger_state (run_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/
