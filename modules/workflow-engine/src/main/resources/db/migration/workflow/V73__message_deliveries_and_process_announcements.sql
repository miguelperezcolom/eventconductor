-- The messages a waiting step took, by how they were delivered: a poll batch delivered again after its pod died, or
-- an outbox row sent twice, must not complete the next wait for the same name and key. delivery_key is a SHA-256 of
-- the name, the key and the delivery's id; taken_by, the step executions it was for. Purged past workflow.messages.delivery-retention.
--
-- Plain portable DDL with IF NOT EXISTS: it also runs over a schema ddl-auto created from the entities.
CREATE TABLE IF NOT EXISTS message_delivery (
    delivery_key VARCHAR(64) NOT NULL PRIMARY KEY,
    taken_by     TEXT,
    taken_at     TIMESTAMP   NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_message_delivery_taken_at ON message_delivery (taken_at);

-- When the read model was last told of the process (ProcessStatusChanged.occurredAt). The next time is always later,
-- whatever the clock of the pod that says it. Null until then, and for the processes of older engines.
ALTER TABLE process_entity ADD COLUMN IF NOT EXISTS announced_at TIMESTAMP;
