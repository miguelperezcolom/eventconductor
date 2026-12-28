-- See db/migration/forms/V16: when the answers an open task holds were submitted, while that submission is not finished (being sent to the
-- process, or its node stopped before closing the task).
-- ORA-01430 (column already exists) is ignored: a schema ddl-auto built may have it already.

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE form_execution_entity ADD (submitted_at TIMESTAMP(6))';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/
