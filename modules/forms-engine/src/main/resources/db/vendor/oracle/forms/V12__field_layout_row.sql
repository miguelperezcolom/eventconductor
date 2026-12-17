-- See db/migration/forms/V12: entries with the same row are shown side by side. Existing rows keep NULL.
-- ORA-01430 (column already exists) is ignored: a schema ddl-auto built may have it already.

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE field_entity ADD (layout_row VARCHAR2(255 CHAR))';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/
