-- See db/migration/workflow/V66: free text that was capped at 255 characters, widened.

ALTER TABLE workflow_definition_entity MODIFY COLUMN description LONGTEXT NULL;
ALTER TABLE process_entity MODIFY COLUMN rollback_reason LONGTEXT NULL;
