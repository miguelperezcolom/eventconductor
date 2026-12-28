-- When the answers an open task holds were submitted, while that submission is not finished (being sent to the
-- process, or its node stopped before closing the task).
-- Null at any other time, and on existing rows. An earlier version neither reads nor writes it.

ALTER TABLE form_execution_entity ADD COLUMN submitted_at TIMESTAMP;
