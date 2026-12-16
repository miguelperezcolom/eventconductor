-- Namespaces: a definition may declare one; its processes carry it, to be listed, filtered and (with
-- workflow.security.namespaces.enabled) seen only by callers granted it. Null means none: global.
ALTER TABLE workflow_definition_entity ADD COLUMN IF NOT EXISTS namespace VARCHAR(63);
