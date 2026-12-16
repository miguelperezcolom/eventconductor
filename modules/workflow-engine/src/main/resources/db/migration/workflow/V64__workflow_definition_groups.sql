-- Step groups (2.52): steps that fail, are compensated and route on as one, with an optional timeout of
-- their own. Stored as the definition writes them, a JSON array; NULL for a definition that declares none,
-- which is every definition until now.

ALTER TABLE workflow_definition_entity ADD COLUMN IF NOT EXISTS groups_json TEXT;
