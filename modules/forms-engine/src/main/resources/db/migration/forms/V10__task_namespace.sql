-- Namespaces (2.52): the namespace of the process a task belongs to, so the inbox lists by it and, with
-- workflow.security.namespaces.enabled, shows a task only to the callers granted it. Existing rows keep NULL:
-- no namespace, visible as before.

ALTER TABLE form_execution_entity ADD COLUMN namespace VARCHAR(63);
CREATE INDEX IF NOT EXISTS idx_form_exec_namespace ON form_execution_entity (namespace);
