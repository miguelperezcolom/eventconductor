-- Who a process runs for (design/security-context.md): the initiator captured from the caller when the
-- process was created (type, subject, roles, scopes, the claims workflow.security.context.claims allows) as
-- JSON. An identity, never a token. Null for processes created before it was kept.
ALTER TABLE process_entity ADD COLUMN IF NOT EXISTS initiator_json TEXT;

-- Who did a step when it was a person (user:<subject>, a human task), for audit.
ALTER TABLE step_execution_entity ADD COLUMN IF NOT EXISTS actor VARCHAR(255);
