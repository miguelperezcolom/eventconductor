-- EventConductor workflow schema for Oracle: the baseline at V65,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/workflow reach at V65.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

-- Each statement is idempotent (ORA-00955 / ORA-01408 / ORA-02260 / ORA-02261 are ignored), so it adopts a
-- schema built by ddl-auto and runs on Oracle 19c, which has no IF NOT EXISTS.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE ai_usage_record (
    id VARCHAR2(255 CHAR) NOT NULL,
    process_id VARCHAR2(255 CHAR),
    workflow_definition_id VARCHAR2(255 CHAR),
    step_execution_id VARCHAR2(255 CHAR),
    step_id VARCHAR2(255 CHAR),
    step_type VARCHAR2(255 CHAR),
    attempt NUMBER(10) DEFAULT 0 NOT NULL,
    outcome VARCHAR2(255 CHAR),
    provider VARCHAR2(255 CHAR),
    model VARCHAR2(255 CHAR),
    input_tokens NUMBER(19),
    output_tokens NUMBER(19),
    total_tokens NUMBER(19),
    cached_input_tokens NUMBER(19),
    cost NUMBER(19,8),
    currency VARCHAR2(255 CHAR),
    cost_source VARCHAR2(255 CHAR),
    recorded_at TIMESTAMP(6),
    CONSTRAINT pk_ai_usage_record PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE analytics_counted_process (
    process_id VARCHAR2(255 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    created_day DATE,
    finished_day DATE,
    status VARCHAR2(64 CHAR),
    duration_nanos NUMBER(19),
    CONSTRAINT pk_analytics_counted_process PRIMARY KEY (process_id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE analytics_counted_step (
    step_execution_id VARCHAR2(255 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    step_id VARCHAR2(255 CHAR),
    created_day DATE,
    status VARCHAR2(64 CHAR),
    step_order NUMBER(19) DEFAULT 0 NOT NULL,
    duration_nanos NUMBER(19),
    CONSTRAINT pk_analytics_counted_step PRIMARY KEY (step_execution_id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE analytics_projection_state (
    id NUMBER(10) NOT NULL,
    created_cursor_ts TIMESTAMP(6),
    created_cursor_id VARCHAR2(255 CHAR),
    pfinished_cursor_ts TIMESTAMP(6),
    pfinished_cursor_id VARCHAR2(255 CHAR),
    sfinished_cursor_ts TIMESTAMP(6),
    sfinished_cursor_id VARCHAR2(255 CHAR),
    CONSTRAINT pk_analytics_projection_state PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE batch_operation (
    id VARCHAR2(64 CHAR) NOT NULL,
    op_type VARCHAR2(32 CHAR) NOT NULL,
    status VARCHAR2(16 CHAR) NOT NULL,
    filter_json CLOB,
    parameters_json CLOB,
    matched NUMBER(19) DEFAULT 0 NOT NULL,
    succeeded NUMBER(19) DEFAULT 0 NOT NULL,
    failed NUMBER(19) DEFAULT 0 NOT NULL,
    skipped NUMBER(19) DEFAULT 0 NOT NULL,
    skipped_by_reason_json CLOB,
    cursor_id VARCHAR2(255 CHAR),
    errors_json CLOB,
    created_by VARCHAR2(255 CHAR),
    caller_json CLOB,
    created_at TIMESTAMP(6),
    started_at TIMESTAMP(6),
    finished_at TIMESTAMP(6),
    updated_at TIMESTAMP(6),
    failure VARCHAR2(1000 CHAR),
    CONSTRAINT pk_batch_operation PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE cron_schedule (
    id VARCHAR2(64 CHAR) NOT NULL,
    source_key VARCHAR2(1024 CHAR) NOT NULL,
    entry_index NUMBER(10) NOT NULL,
    workflow_id VARCHAR2(255 CHAR) NOT NULL,
    cron_expression VARCHAR2(255 CHAR) NOT NULL,
    zone_id VARCHAR2(64 CHAR),
    variables_json CLOB,
    schedule_id VARCHAR2(160 CHAR),
    CONSTRAINT pk_cron_schedule PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE cron_schedule_pause (
    schedule_id VARCHAR2(160 CHAR) NOT NULL,
    paused_at TIMESTAMP(6) NOT NULL,
    paused_by VARCHAR2(255 CHAR),
    CONSTRAINT pk_cron_schedule_pause PRIMARY KEY (schedule_id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE deferred_dispatch (
    step_execution_id VARCHAR2(255 CHAR) NOT NULL,
    process_id VARCHAR2(255 CHAR) NOT NULL,
    topic VARCHAR2(255 CHAR) NOT NULL,
    priority NUMBER(10) DEFAULT 50 NOT NULL,
    deferred_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_deferred_dispatch PRIMARY KEY (step_execution_id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE ec_task_contract (
    ref VARCHAR2(512 CHAR) NOT NULL,
    contract_id VARCHAR2(255 CHAR) NOT NULL,
    version NUMBER(10) NOT NULL,
    contract_group VARCHAR2(255 CHAR),
    topic VARCHAR2(255 CHAR),
    contract_json CLOB,
    CONSTRAINT pk_ec_task_contract PRIMARY KEY (ref)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE event_trigger (
    id VARCHAR2(64 CHAR) NOT NULL,
    source_key VARCHAR2(1024 CHAR) NOT NULL,
    entry_index NUMBER(10) NOT NULL,
    workflow_id VARCHAR2(255 CHAR) NOT NULL,
    trigger_id VARCHAR2(160 CHAR),
    destination VARCHAR2(255 CHAR) NOT NULL,
    event_type VARCHAR2(512 CHAR) NOT NULL,
    filter_expression CLOB,
    business_key CLOB,
    variables_json CLOB,
    start_policy_json CLOB,
    CONSTRAINT pk_event_trigger PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE event_trigger_pause (
    trigger_key VARCHAR2(420 CHAR) NOT NULL,
    paused_at TIMESTAMP(6) NOT NULL,
    paused_by VARCHAR2(255 CHAR),
    CONSTRAINT pk_event_trigger_pause PRIMARY KEY (trigger_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE flow_control_key (
    id VARCHAR2(64 CHAR) NOT NULL,
    scope VARCHAR2(512 CHAR) NOT NULL,
    flow_key VARCHAR2(1024 CHAR),
    window_start TIMESTAMP(6),
    window_count NUMBER(10) DEFAULT 0 NOT NULL,
    last_process_id VARCHAR2(255 CHAR),
    last_business_key VARCHAR2(255 CHAR),
    last_started_at TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_flow_control_key PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE flow_control_pending (
    id VARCHAR2(64 CHAR) NOT NULL,
    key_id VARCHAR2(64 CHAR) NOT NULL,
    kind VARCHAR2(16 CHAR) NOT NULL,
    workflow_id VARCHAR2(255 CHAR) NOT NULL,
    request_json CLOB NOT NULL,
    due_at TIMESTAMP(6) NOT NULL,
    enqueued_at TIMESTAMP(6) NOT NULL,
    absorbed NUMBER(10) DEFAULT 1 NOT NULL,
    CONSTRAINT pk_flow_control_pending PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE http_task (
    id VARCHAR2(255 CHAR) NOT NULL,
    process_id VARCHAR2(255 CHAR),
    workflow_definition_id VARCHAR2(255 CHAR),
    step_id VARCHAR2(255 CHAR),
    task_id VARCHAR2(255 CHAR),
    topic VARCHAR2(255 CHAR) NOT NULL,
    variables_json CLOB,
    attempt NUMBER(10),
    created_at TIMESTAMP(6) NOT NULL,
    lease_until TIMESTAMP(6),
    worker_id VARCHAR2(255 CHAR),
    lease_token VARCHAR2(64 CHAR),
    deliveries NUMBER(10) DEFAULT 0 NOT NULL,
    cancelled NUMBER(1) DEFAULT 0 NOT NULL,
    priority NUMBER(10) DEFAULT 50 NOT NULL,
    CONSTRAINT pk_http_task PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE imported_definition_source (
    id VARCHAR2(64 CHAR) NOT NULL,
    namespace VARCHAR2(64 CHAR) NOT NULL,
    source_key VARCHAR2(1024 CHAR) NOT NULL,
    ids_json CLOB,
    CONSTRAINT pk_imported_definition_source PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE inbound_event_receipt (
    receipt_key VARCHAR2(64 CHAR) NOT NULL,
    receiver VARCHAR2(1024 CHAR) NOT NULL,
    receiver_kind VARCHAR2(16 CHAR) NOT NULL,
    destination VARCHAR2(255 CHAR),
    event_type VARCHAR2(512 CHAR),
    event_source VARCHAR2(1024 CHAR),
    event_id VARCHAR2(512 CHAR),
    outcome VARCHAR2(16 CHAR) NOT NULL,
    workflow_id VARCHAR2(255 CHAR),
    trigger_id VARCHAR2(160 CHAR),
    business_key VARCHAR2(1024 CHAR),
    message_name VARCHAR2(255 CHAR),
    correlation_key VARCHAR2(1024 CHAR),
    detail VARCHAR2(2000 CHAR),
    received_at TIMESTAMP(6) NOT NULL,
    flow_key VARCHAR2(255 CHAR),
    CONSTRAINT pk_inbound_event_receipt PRIMARY KEY (receipt_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE log_message_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    timestamp TIMESTAMP(6),
    process_id VARCHAR2(255 CHAR),
    step_execution_id VARCHAR2(255 CHAR),
    message_type VARCHAR2(64 CHAR),
    message CLOB,
    worker_id VARCHAR2(255 CHAR),
    CONSTRAINT pk_log_message_entity PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE outbox_message_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    timestamp TIMESTAMP(6),
    status VARCHAR2(64 CHAR),
    message_type VARCHAR2(512 CHAR),
    payload CLOB,
    trace_parent VARCHAR2(64 CHAR),
    partition_key VARCHAR2(255 CHAR),
    claimed_by VARCHAR2(64 CHAR),
    claim_until TIMESTAMP(6),
    trace_state VARCHAR2(512 CHAR),
    baggage VARCHAR2(2048 CHAR),
    CONSTRAINT pk_outbox_message_entity PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_created_daily (
    k VARCHAR2(512 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    created_day DATE,
    cnt NUMBER(19) DEFAULT 0 NOT NULL,
    CONSTRAINT pk_process_created_daily PRIMARY KEY (k)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_duration_daily (
    k VARCHAR2(512 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    created_day DATE,
    samples NUMBER(19) DEFAULT 0 NOT NULL,
    total_nanos NUMBER(19) DEFAULT 0 NOT NULL,
    histogram CLOB,
    CONSTRAINT pk_process_duration_daily PRIMARY KEY (k)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    business_key VARCHAR2(255 CHAR),
    name VARCHAR2(255 CHAR),
    variables CLOB,
    status VARCHAR2(64 CHAR),
    completion_percentage NUMBER(10) DEFAULT 0 NOT NULL,
    log CLOB,
    workflow_definition_id VARCHAR2(255 CHAR),
    workflow_definition_version NUMBER(10) DEFAULT 0 NOT NULL,
    workflow_definition_json CLOB,
    created TIMESTAMP(6),
    started TIMESTAMP(6),
    finished TIMESTAMP(6),
    parent_step_execution_id VARCHAR2(255 CHAR),
    paused_at TIMESTAMP(6),
    version NUMBER(10),
    reply_step_id VARCHAR2(255 CHAR),
    reply_json CLOB,
    reply_outcome VARCHAR2(40 CHAR),
    reply_compensation VARCHAR2(40 CHAR),
    reply_error CLOB,
    replied_at TIMESTAMP(6),
    continued_from_process_id VARCHAR2(255 CHAR),
    continued_as_process_id VARCHAR2(255 CHAR),
    released_business_key VARCHAR2(255 CHAR),
    initiating_actor VARCHAR2(255 CHAR),
    test_run NUMBER(1) DEFAULT 0 NOT NULL,
    test_run_request_digest VARCHAR2(64 CHAR),
    rollback_reason VARCHAR2(255 CHAR),
    inherited_business_key VARCHAR2(255 CHAR),
    structured_variables VARCHAR2(1024 CHAR),
    CONSTRAINT pk_process_entity PRIMARY KEY (id),
    CONSTRAINT process_entity_business_key_key UNIQUE (business_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_finished_daily (
    k VARCHAR2(512 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    created_day DATE,
    finished_day DATE,
    cnt NUMBER(19) DEFAULT 0 NOT NULL,
    CONSTRAINT pk_process_finished_daily PRIMARY KEY (k)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_index (
    process_id VARCHAR2(255 CHAR) NOT NULL,
    business_key VARCHAR2(255 CHAR),
    workflow_definition_id VARCHAR2(255 CHAR),
    workflow_definition_version NUMBER(10) DEFAULT 0 NOT NULL,
    status VARCHAR2(255 CHAR),
    completion_percentage NUMBER(10) DEFAULT 0 NOT NULL,
    created TIMESTAMP(6),
    started TIMESTAMP(6),
    finished TIMESTAMP(6),
    updated_at TIMESTAMP(6),
    shard_id VARCHAR2(255 CHAR),
    name CLOB,
    CONSTRAINT pk_process_index PRIMARY KEY (process_id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_index_search_attribute (
    process_id VARCHAR2(255 CHAR) NOT NULL,
    attr_name VARCHAR2(64 CHAR) NOT NULL,
    attr_type VARCHAR2(16 CHAR) NOT NULL,
    keyword_value VARCHAR2(255 CHAR),
    number_value BINARY_DOUBLE,
    date_value TIMESTAMP(6),
    CONSTRAINT pk_process_index_search_attribute PRIMARY KEY (process_id, attr_name)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_lock (
    id VARCHAR2(520 CHAR) NOT NULL,
    lock_name VARCHAR2(255 CHAR) NOT NULL,
    lock_key VARCHAR2(255 CHAR) NOT NULL,
    holder_process_id VARCHAR2(255 CHAR),
    holder_step_execution_id VARCHAR2(255 CHAR),
    acquired_at TIMESTAMP(6),
    lease_deadline_at TIMESTAMP(6),
    CONSTRAINT pk_process_lock PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_lock_waiter (
    id VARCHAR2(255 CHAR) NOT NULL,
    lock_name VARCHAR2(255 CHAR) NOT NULL,
    lock_key VARCHAR2(255 CHAR) NOT NULL,
    process_id VARCHAR2(255 CHAR) NOT NULL,
    step_execution_id VARCHAR2(255 CHAR),
    enqueued_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_process_lock_waiter PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_search_attribute (
    process_id VARCHAR2(255 CHAR) NOT NULL,
    attr_name VARCHAR2(64 CHAR) NOT NULL,
    attr_type VARCHAR2(16 CHAR) NOT NULL,
    keyword_value VARCHAR2(255 CHAR),
    number_value BINARY_DOUBLE,
    date_value TIMESTAMP(6),
    CONSTRAINT pk_process_search_attribute PRIMARY KEY (process_id, attr_name)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_status_daily (
    k VARCHAR2(512 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    created_day DATE,
    status VARCHAR2(64 CHAR),
    cnt NUMBER(19) DEFAULT 0 NOT NULL,
    any_name VARCHAR2(255 CHAR),
    CONSTRAINT pk_process_status_daily PRIMARY KEY (k)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_trace_context (
    process_id VARCHAR2(255 CHAR) NOT NULL,
    trace_parent VARCHAR2(64 CHAR) NOT NULL,
    trace_state VARCHAR2(512 CHAR),
    baggage VARCHAR2(2048 CHAR),
    CONSTRAINT pk_process_trace_context PRIMARY KEY (process_id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE process_update (
    id VARCHAR2(255 CHAR) NOT NULL,
    process_id VARCHAR2(255 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    update_name VARCHAR2(255 CHAR) NOT NULL,
    idempotency_key VARCHAR2(255 CHAR) NOT NULL,
    request_hash VARCHAR2(64 CHAR),
    payload CLOB,
    status VARCHAR2(32 CHAR) NOT NULL,
    result CLOB,
    error CLOB,
    requested_by VARCHAR2(255 CHAR),
    with_start NUMBER(1) DEFAULT 0 NOT NULL,
    requested_at TIMESTAMP(6),
    completed_at TIMESTAMP(6),
    expires_at TIMESTAMP(6),
    CONSTRAINT pk_process_update PRIMARY KEY (id),
    CONSTRAINT uk_process_update_key UNIQUE (process_id, idempotency_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE rate_limit_window (
    topic VARCHAR2(255 CHAR) NOT NULL,
    window_start TIMESTAMP(6) NOT NULL,
    used NUMBER(10) DEFAULT 0 NOT NULL,
    CONSTRAINT pk_rate_limit_window PRIMARY KEY (topic)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE resource_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    timestamp TIMESTAMP(6),
    process_id VARCHAR2(255 CHAR),
    step_execution_id VARCHAR2(255 CHAR),
    type VARCHAR2(64 CHAR),
    name VARCHAR2(255 CHAR),
    url CLOB,
    CONSTRAINT pk_resource_entity PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE step_duration_daily (
    k VARCHAR2(768 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    step_id VARCHAR2(255 CHAR),
    created_day DATE,
    samples NUMBER(19) DEFAULT 0 NOT NULL,
    total_nanos NUMBER(19) DEFAULT 0 NOT NULL,
    histogram CLOB,
    CONSTRAINT pk_step_duration_daily PRIMARY KEY (k)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE step_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    type VARCHAR2(64 CHAR),
    precondition CLOB,
    name VARCHAR2(255 CHAR),
    description CLOB,
    variables CLOB,
    compensable NUMBER(1) DEFAULT 0 NOT NULL,
    timeout NUMBER(19) DEFAULT 0 NOT NULL,
    retries NUMBER(10) DEFAULT 0 NOT NULL,
    compensation_step_id VARCHAR2(255 CHAR),
    CONSTRAINT pk_step_entity PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE step_execution_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    process_id VARCHAR2(255 CHAR),
    workflow_definition_id VARCHAR2(255 CHAR),
    step_id VARCHAR2(255 CHAR),
    step_json CLOB,
    variables CLOB,
    status VARCHAR2(64 CHAR),
    worker_id VARCHAR2(255 CHAR),
    "_order" NUMBER(19) DEFAULT 0 NOT NULL,
    started_at TIMESTAMP(6),
    attempt_count NUMBER(10) DEFAULT 0 NOT NULL,
    finished_at TIMESTAMP(6),
    deadline_at TIMESTAMP(6),
    awaiting_message_name VARCHAR2(255 CHAR),
    awaiting_correlation_key VARCHAR2(255 CHAR),
    version NUMBER(10),
    step_type VARCHAR2(255 CHAR),
    injected_by_step_execution_id VARCHAR2(255 CHAR),
    lock_name VARCHAR2(255 CHAR),
    lock_key VARCHAR2(255 CHAR),
    dispatch_count NUMBER(10),
    iteration NUMBER(10),
    superseded NUMBER(1),
    loop_decision VARCHAR2(16 CHAR),
    parent_execution_id VARCHAR2(255 CHAR),
    item_index NUMBER(10),
    scope_json CLOB,
    output_json CLOB,
    invocation_id VARCHAR2(255 CHAR),
    agent_request CLOB,
    agent_hold_reason VARCHAR2(255 CHAR),
    last_agent_state_sequence NUMBER(19),
    failure_non_retryable NUMBER(1) DEFAULT 0 NOT NULL,
    item_label CLOB,
    CONSTRAINT pk_step_execution_entity PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE step_status_daily (
    k VARCHAR2(768 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR),
    step_id VARCHAR2(255 CHAR),
    created_day DATE,
    status VARCHAR2(64 CHAR),
    cnt NUMBER(19) DEFAULT 0 NOT NULL,
    first_order NUMBER(19) DEFAULT 0 NOT NULL,
    CONSTRAINT pk_step_status_daily PRIMARY KEY (k)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE sync_invocation (
    id VARCHAR2(255 CHAR) NOT NULL,
    workflow_definition_id VARCHAR2(255 CHAR) NOT NULL,
    idempotency_key VARCHAR2(255 CHAR) NOT NULL,
    request_hash VARCHAR2(255 CHAR),
    process_id VARCHAR2(255 CHAR) NOT NULL,
    deadline_at TIMESTAMP(6),
    created_at TIMESTAMP(6),
    expires_at TIMESTAMP(6),
    caller_trace_parent VARCHAR2(64 CHAR),
    CONSTRAINT pk_sync_invocation PRIMARY KEY (id),
    CONSTRAINT uk_sync_invocation_key UNIQUE (workflow_definition_id, idempotency_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE workflow_definition_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    name VARCHAR2(255 CHAR),
    version NUMBER(10) NOT NULL,
    description VARCHAR2(255 CHAR),
    steps_json CLOB,
    limit_concurrent_executions NUMBER(1) DEFAULT 0 NOT NULL,
    max_concurrent_executions NUMBER(10) DEFAULT 0 NOT NULL,
    enqueue_on_limit NUMBER(1) DEFAULT 0 NOT NULL,
    cron_expression VARCHAR2(255 CHAR),
    default_max_step_executions NUMBER(10) DEFAULT 0 NOT NULL,
    paused NUMBER(1) DEFAULT 0 NOT NULL,
    declared_status VARCHAR2(32 CHAR),
    runtime_status VARCHAR2(32 CHAR),
    max_steps NUMBER(10) DEFAULT 0 NOT NULL,
    layout_json CLOB,
    process_lock_json CLOB,
    sync_invocation_json CLOB,
    schedules_json CLOB,
    triggers_json CLOB,
    tags_json CLOB,
    retention_json CLOB,
    search_attributes_json CLOB,
    sensitive_variables_json CLOB,
    updates_json CLOB,
    start_policy_json CLOB,
    business_key_policy VARCHAR2(40 CHAR),
    groups_json CLOB,
    namespace VARCHAR2(63 CHAR),
    CONSTRAINT pk_workflow_definition_entity PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE workflow_definition_version (
    id VARCHAR2(255 CHAR) NOT NULL,
    definition_id VARCHAR2(255 CHAR) NOT NULL,
    version NUMBER(10) NOT NULL,
    name VARCHAR2(255 CHAR),
    snapshot_json CLOB,
    content_hash VARCHAR2(64 CHAR) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_workflow_definition_version PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_ai_usage_definition_time ON ai_usage_record (workflow_definition_id, recorded_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_ai_usage_process ON ai_usage_record (process_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_batch_operation_created ON batch_operation (created_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_batch_operation_status_created ON batch_operation (status, created_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_cron_schedule_schedule_id ON cron_schedule (schedule_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_cron_schedule_workflow ON cron_schedule (workflow_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_deferred_dispatch_topic ON deferred_dispatch (topic, priority, deferred_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_event_trigger_workflow_id ON event_trigger (workflow_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_flow_control_pending_due ON flow_control_pending (due_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_flow_control_pending_key ON flow_control_pending (key_id, kind)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_http_task_lease_until ON http_task (lease_until)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_http_task_topic_created ON http_task (topic, created_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_http_task_topic_priority ON http_task (topic, priority, created_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_inbound_event_receipt_flow_key_received ON inbound_event_receipt (flow_key, received_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_inbound_event_receipt_received_at ON inbound_event_receipt (received_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_inbound_event_receipt_workflow_received ON inbound_event_receipt (workflow_id, received_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_log_process ON log_message_entity (process_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_outbox_claim_until ON outbox_message_entity (status, claim_until)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_outbox_key_status_ts ON outbox_message_entity (partition_key, status, timestamp)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_outbox_status_ts ON outbox_message_entity (status, timestamp)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_pisa_date ON process_index_search_attribute (attr_name, date_value)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_pisa_keyword ON process_index_search_attribute (attr_name, keyword_value)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_pisa_number ON process_index_search_attribute (attr_name, number_value)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_created ON process_entity (created DESC)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_created_daily_day ON process_created_daily (created_day)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_duration_daily_created ON process_duration_daily (created_day)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_finished_daily_created ON process_finished_daily (created_day)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_index_business_key ON process_index (business_key)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_index_def_status ON process_index (workflow_definition_id, status)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_index_status ON process_index (status)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_lock_holder ON process_lock (holder_process_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_lock_lease ON process_lock (lease_deadline_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_lock_waiter_process ON process_lock_waiter (process_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_lock_waiter_queue ON process_lock_waiter (lock_name, lock_key, enqueued_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_parent_step ON process_entity (parent_step_execution_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_released_business_key ON process_entity (released_business_key)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_retention ON process_entity (workflow_definition_id, status, finished)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_status ON process_entity (status)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_status_created ON process_entity (status, created DESC)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_status_daily_created ON process_status_daily (created_day)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_update_expires ON process_update (expires_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_update_process ON process_update (process_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_process_wf_def_version ON process_entity (workflow_definition_id, workflow_definition_version)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_psa_date ON process_search_attribute (attr_name, date_value)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_psa_keyword ON process_search_attribute (attr_name, keyword_value)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_psa_number ON process_search_attribute (attr_name, number_value)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_resource_process ON resource_entity (process_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_duration_daily_created ON step_duration_daily (created_day)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_exec_analytics ON step_execution_entity (workflow_definition_id, step_id, status, "_order")';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_exec_awaiting_message ON step_execution_entity (awaiting_message_name, awaiting_correlation_key)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_exec_deadline ON step_execution_entity (deadline_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_exec_lock ON step_execution_entity (lock_name, lock_key, status)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_exec_process_status ON step_execution_entity (process_id, status)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_exec_started_at ON step_execution_entity (started_at DESC)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_exec_status ON step_execution_entity (status)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_step_status_daily_created ON step_status_daily (created_day)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_sync_invocation_expires ON sync_invocation (expires_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_sync_invocation_process ON sync_invocation (process_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_task_contract_id ON ec_task_contract (contract_id, version)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_wf_def_version_def ON workflow_definition_version (definition_id, version)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/
