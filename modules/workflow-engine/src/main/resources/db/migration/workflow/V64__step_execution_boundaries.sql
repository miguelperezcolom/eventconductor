-- Scope boundaries (BPMN-like boundary events on PROCESS steps):
--   failure_code     — the business error code a step execution failed with (a TaskFailure code, HTTP_ERROR,
--                      a named HTTP error, or the code a child process's failure carried up to its PROCESS
--                      step); what an error boundary matches;
--   boundary_outcome — on a scope cut short by a boundary, interrupted:<boundary id>; on the step that waited
--                      for a timer/message/event boundary, fired or void.
-- Null for every row written before.
--
-- Plain portable DDL with IF NOT EXISTS, as V47: it also runs over a schema ddl-auto created from the
-- entity (StepExecutionEntity).

ALTER TABLE step_execution_entity ADD COLUMN IF NOT EXISTS failure_code VARCHAR(255);
ALTER TABLE step_execution_entity ADD COLUMN IF NOT EXISTS boundary_outcome VARCHAR(255);
