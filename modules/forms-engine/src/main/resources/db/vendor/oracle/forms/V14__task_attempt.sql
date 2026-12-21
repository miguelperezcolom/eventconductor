-- See db/migration/forms/V14: which dispatch of its step a task was opened for. Existing rows keep NULL.
-- ORA-01430 (column already exists) is ignored: a schema ddl-auto built may have it already.

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE form_execution_entity ADD (attempt NUMBER(10,0))';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/
