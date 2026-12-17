-- A definition's requiredScopes / requiredRoles (flow authorization). Before this the row had no column for them,
-- so every save dropped them and, on JPA, a restricted definition was open to anyone. Null on a row written before
-- this migration: the repository then reads them from the definition's latest recorded version.
ALTER TABLE workflow_definition_entity ADD COLUMN IF NOT EXISTS required_scopes_json TEXT;
ALTER TABLE workflow_definition_entity ADD COLUMN IF NOT EXISTS required_roles_json TEXT;
