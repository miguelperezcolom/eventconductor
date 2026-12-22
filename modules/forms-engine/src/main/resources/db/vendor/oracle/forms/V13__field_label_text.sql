-- See db/migration/forms/V13: a field's label, widened to CLOB. Oracle will not MODIFY a VARCHAR2 into a
-- CLOB (ORA-22858): copied into a new column that takes its name; left alone if it is a CLOB already.

DECLARE
  l_type user_tab_columns.data_type%TYPE;
BEGIN
  SELECT data_type INTO l_type FROM user_tab_columns WHERE table_name = 'FIELD_ENTITY' AND column_name = 'LABEL';
  IF l_type != 'CLOB' THEN
    EXECUTE IMMEDIATE 'ALTER TABLE field_entity ADD (label_wide CLOB)';
    EXECUTE IMMEDIATE 'UPDATE field_entity SET label_wide = label';
    EXECUTE IMMEDIATE 'ALTER TABLE field_entity DROP COLUMN label';
    EXECUTE IMMEDIATE 'ALTER TABLE field_entity RENAME COLUMN label_wide TO label';
  END IF;
END;
/
