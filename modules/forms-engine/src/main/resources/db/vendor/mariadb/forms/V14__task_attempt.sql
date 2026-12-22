-- MariaDB twin of db/migration/forms/V14__task_attempt.sql: which dispatch of its step a task was opened for.
-- Existing rows keep NULL.

ALTER TABLE form_execution_entity ADD COLUMN attempt INTEGER;
