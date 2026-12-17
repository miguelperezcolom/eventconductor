-- Who a process runs for (design/security-context.md): the initiator captured from the caller when the
-- process was created, as JSON. An identity, never a token. Null for processes created before it was kept.
ALTER TABLE process_entity ADD COLUMN IF NOT EXISTS initiator_json LONGTEXT;

-- Who did a step when it was a person (user:<subject>, a human task), for audit.
ALTER TABLE step_execution_entity ADD COLUMN IF NOT EXISTS actor VARCHAR(255);
