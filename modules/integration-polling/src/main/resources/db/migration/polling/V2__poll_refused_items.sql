-- The items a poll's trigger refused (a template that fails, a value over the engine's limits): the cursor the first
-- of them was read from, when, and by which version of the trigger. Once the trigger changes, the poll reads from
-- there again. All null while nothing has been refused.
ALTER TABLE poll_trigger_state ADD COLUMN IF NOT EXISTS refused_cursor VARCHAR(4000);
ALTER TABLE poll_trigger_state ADD COLUMN IF NOT EXISTS refused_at TIMESTAMP;
ALTER TABLE poll_trigger_state ADD COLUMN IF NOT EXISTS refused_by VARCHAR(64);
