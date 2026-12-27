-- See db/migration/polling/V2. ORA-01430 (column already exists) is ignored: a schema ddl-auto built may have them.

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE poll_trigger_state ADD (refused_cursor VARCHAR2(4000 CHAR))';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE poll_trigger_state ADD (refused_at TIMESTAMP(6))';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE poll_trigger_state ADD (refused_by VARCHAR2(64 CHAR))';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/
