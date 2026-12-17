-- Oracle twin of db/migration/workflow/V67: a definition's requiredScopes / requiredRoles, as JSON arrays.
-- Oracle 19c has no ADD COLUMN IF NOT EXISTS: a column already there (a schema ddl-auto built) is skipped.
BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE workflow_definition_entity ADD (required_scopes_json CLOB)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE != -1430 THEN RAISE; END IF;
END;
/
BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE workflow_definition_entity ADD (required_roles_json CLOB)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE != -1430 THEN RAISE; END IF;
END;
/
