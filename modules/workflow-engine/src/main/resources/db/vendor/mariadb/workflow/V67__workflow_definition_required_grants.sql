-- MariaDB twin of db/migration/workflow/V67: a definition's requiredScopes / requiredRoles.
ALTER TABLE workflow_definition_entity ADD COLUMN IF NOT EXISTS required_scopes_json LONGTEXT;
ALTER TABLE workflow_definition_entity ADD COLUMN IF NOT EXISTS required_roles_json LONGTEXT;
