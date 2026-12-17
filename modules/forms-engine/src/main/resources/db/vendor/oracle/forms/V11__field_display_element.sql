-- See db/migration/forms/V11: a form entry can be a display element, stored as one JSON object.
-- ORA-01430 (column already exists) is ignored: a schema ddl-auto built may have it already.

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE field_entity ADD (display_element CLOB)';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/
