-- See db/migration/workflow/V66: free text that was capped at 255 characters, widened to CLOB.
--
-- Oracle will not MODIFY a VARCHAR2 into a CLOB (ORA-22858), so each column is copied into a new CLOB
-- column that then takes its name. A column that is a CLOB already (a schema ddl-auto built) is left alone.

DECLARE
  PROCEDURE widen(p_table VARCHAR2, p_column VARCHAR2) IS
    l_type user_tab_columns.data_type%TYPE;
  BEGIN
    SELECT data_type INTO l_type FROM user_tab_columns
     WHERE table_name = UPPER(p_table) AND column_name = UPPER(p_column);
    IF l_type = 'CLOB' THEN
      RETURN;
    END IF;
    EXECUTE IMMEDIATE 'ALTER TABLE ' || p_table || ' ADD (' || p_column || '_wide CLOB)';
    EXECUTE IMMEDIATE 'UPDATE ' || p_table || ' SET ' || p_column || '_wide = ' || p_column;
    EXECUTE IMMEDIATE 'ALTER TABLE ' || p_table || ' DROP COLUMN ' || p_column;
    EXECUTE IMMEDIATE 'ALTER TABLE ' || p_table || ' RENAME COLUMN ' || p_column || '_wide TO ' || p_column;
  END;
BEGIN
  widen('workflow_definition_entity', 'description');
  widen('process_entity', 'rollback_reason');
END;
/
