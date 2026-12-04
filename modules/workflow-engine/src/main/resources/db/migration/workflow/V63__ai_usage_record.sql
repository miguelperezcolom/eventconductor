-- AI usage ledger (2.4x): what each step attempt spent on which model — tokens, and cost when the reporter
-- stated it or the engine's price table (workflow.ai.pricing) could price it. One row per
-- (step execution, dispatch attempt, reported entry); the id <stepExecutionId>:<attempt>:<index> makes a
-- redelivered reply idempotent. Written from the reserved __usage reply variable (LLM_CALL always reports it).
--
-- Plain portable DDL with IF NOT EXISTS, as V39 onwards: it also runs over a schema ddl-auto created from the
-- entities. Rolling-upgrade safe: a new table only; an older engine never reads it.
CREATE TABLE IF NOT EXISTS ai_usage_record (
    id                     VARCHAR(255) NOT NULL PRIMARY KEY,
    process_id             VARCHAR(255),
    workflow_definition_id VARCHAR(255),
    step_execution_id      VARCHAR(255),
    step_id                VARCHAR(255),
    step_type              VARCHAR(255),
    attempt                INTEGER      NOT NULL DEFAULT 0,
    outcome                VARCHAR(255),
    provider               VARCHAR(255),
    model                  VARCHAR(255),
    input_tokens           BIGINT,
    output_tokens          BIGINT,
    total_tokens           BIGINT,
    cached_input_tokens    BIGINT,
    cost                   NUMERIC(19, 8),
    currency               VARCHAR(255),
    cost_source            VARCHAR(255),
    recorded_at            TIMESTAMP
);

-- The process page and the purge read a process's rows; the cost report scans a definition over a period.
CREATE INDEX IF NOT EXISTS idx_ai_usage_process ON ai_usage_record (process_id);
CREATE INDEX IF NOT EXISTS idx_ai_usage_definition_time ON ai_usage_record (workflow_definition_id, recorded_at);
