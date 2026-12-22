-- See db/migration/workflow/V70: cron state per schedule, and the catch-up and overlap settings of a schedule.
-- ORA-00955 (name already used) and ORA-01430 (column already exists) are ignored: a schema ddl-auto built may
-- have them already.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE cron_state (
    state_key VARCHAR2(64 CHAR) NOT NULL,
    tracking_key VARCHAR2(1024 CHAR) NOT NULL,
    last_fire VARCHAR2(64 CHAR) NOT NULL,
    last_business_key VARCHAR2(1024 CHAR),
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_cron_state PRIMARY KEY (state_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE cron_schedule ADD (misfire VARCHAR2(16 CHAR))';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE != -1430 THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE cron_schedule ADD (misfire_grace VARCHAR2(32 CHAR))';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE != -1430 THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE cron_schedule ADD (overlap_policy VARCHAR2(16 CHAR))';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE != -1430 THEN RAISE; END IF;
END;
/
