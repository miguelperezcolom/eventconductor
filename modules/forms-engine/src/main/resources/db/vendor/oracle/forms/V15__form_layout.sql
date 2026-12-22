-- See db/migration/forms/V15: how a form looks, as JSON. Existing rows keep NULL.
-- ORA-01430 (column already exists) is ignored: a schema ddl-auto built may have it already.

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE form_entity ADD (layout CLOB)';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/
