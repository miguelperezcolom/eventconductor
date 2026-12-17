-- Free text that was capped at 255 characters, widened to TEXT (as V24 did for the others).
--
-- workflow_definition_entity.description: a definition's description, as long as its author wrote it. The
-- column was VARCHAR(255) from the V1 baseline and the mapping declared no length, so a definition with a
-- longer description could not be stored, and an import failed on it (found deploying a real definition).
-- process_entity.rollback_reason: written by the engine, but it quotes a step id the author chose.
--
-- Widening a varchar to TEXT is metadata-only in PostgreSQL: no rewrite, no long lock.

ALTER TABLE workflow_definition_entity ALTER COLUMN description     TYPE TEXT;
ALTER TABLE process_entity             ALTER COLUMN rollback_reason TYPE TEXT;
