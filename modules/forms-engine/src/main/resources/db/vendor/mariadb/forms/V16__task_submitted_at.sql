-- MariaDB twin of db/migration/forms/V16__task_submitted_at.sql: when the answers an open task holds were submitted, while that submission is not finished (being sent to the
-- process, or its node stopped before closing the task).

ALTER TABLE form_execution_entity ADD COLUMN submitted_at DATETIME(6);
