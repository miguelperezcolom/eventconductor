-- Which dispatch of its step a task was opened for, echoed on its completion so the engine can tell a late answer
-- from the one it waits for. Existing rows keep NULL: taken as before.

ALTER TABLE form_execution_entity ADD COLUMN attempt INTEGER;
