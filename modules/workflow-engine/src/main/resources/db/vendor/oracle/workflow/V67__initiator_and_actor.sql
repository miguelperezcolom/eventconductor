-- See db/migration/workflow/V67: who a process runs for (the initiator, as JSON — an identity, never a token)
-- and who did a step when it was a person. ORA-01430 (column already exists) is ignored: a schema ddl-auto
-- built may have them already.

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE process_entity ADD (initiator_json CLOB)';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE step_execution_entity ADD (actor VARCHAR2(255 CHAR))';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/
