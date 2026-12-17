-- EventConductor workflow schema for MariaDB: the baseline at V65,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/workflow reach at V65.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

CREATE TABLE IF NOT EXISTS ai_usage_record (
    id VARCHAR(255) NOT NULL,
    process_id VARCHAR(255),
    workflow_definition_id VARCHAR(255),
    step_execution_id VARCHAR(255),
    step_id VARCHAR(255),
    step_type VARCHAR(255),
    attempt INT DEFAULT 0 NOT NULL,
    outcome VARCHAR(255),
    provider VARCHAR(255),
    model VARCHAR(255),
    input_tokens BIGINT,
    output_tokens BIGINT,
    total_tokens BIGINT,
    cached_input_tokens BIGINT,
    cost DECIMAL(19,8),
    currency VARCHAR(255),
    cost_source VARCHAR(255),
    recorded_at DATETIME(6),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS analytics_counted_process (
    process_id VARCHAR(255) NOT NULL,
    workflow_definition_id VARCHAR(255),
    created_day DATE,
    finished_day DATE,
    status VARCHAR(64),
    duration_nanos BIGINT,
    PRIMARY KEY (process_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS analytics_counted_step (
    step_execution_id VARCHAR(255) NOT NULL,
    workflow_definition_id VARCHAR(255),
    step_id VARCHAR(255),
    created_day DATE,
    status VARCHAR(64),
    step_order BIGINT DEFAULT 0 NOT NULL,
    duration_nanos BIGINT,
    PRIMARY KEY (step_execution_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS analytics_projection_state (
    id INT NOT NULL,
    created_cursor_ts DATETIME(6),
    created_cursor_id VARCHAR(255),
    pfinished_cursor_ts DATETIME(6),
    pfinished_cursor_id VARCHAR(255),
    sfinished_cursor_ts DATETIME(6),
    sfinished_cursor_id VARCHAR(255),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS batch_operation (
    id VARCHAR(64) NOT NULL,
    op_type VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL,
    filter_json LONGTEXT,
    parameters_json LONGTEXT,
    matched BIGINT DEFAULT 0 NOT NULL,
    succeeded BIGINT DEFAULT 0 NOT NULL,
    failed BIGINT DEFAULT 0 NOT NULL,
    skipped BIGINT DEFAULT 0 NOT NULL,
    skipped_by_reason_json LONGTEXT,
    cursor_id VARCHAR(255),
    errors_json LONGTEXT,
    created_by VARCHAR(255),
    caller_json LONGTEXT,
    created_at DATETIME(6),
    started_at DATETIME(6),
    finished_at DATETIME(6),
    updated_at DATETIME(6),
    failure VARCHAR(1000),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS cron_schedule (
    id VARCHAR(64) NOT NULL,
    source_key TEXT NOT NULL,
    entry_index INT NOT NULL,
    workflow_id VARCHAR(255) NOT NULL,
    cron_expression VARCHAR(255) NOT NULL,
    zone_id VARCHAR(64),
    variables_json LONGTEXT,
    schedule_id VARCHAR(160),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS cron_schedule_pause (
    schedule_id VARCHAR(160) NOT NULL,
    paused_at DATETIME(6) NOT NULL,
    paused_by VARCHAR(255),
    PRIMARY KEY (schedule_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS deferred_dispatch (
    step_execution_id VARCHAR(255) NOT NULL,
    process_id VARCHAR(255) NOT NULL,
    topic VARCHAR(255) NOT NULL,
    priority INT DEFAULT 50 NOT NULL,
    deferred_at DATETIME(6) NOT NULL,
    PRIMARY KEY (step_execution_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS ec_task_contract (
    ref VARCHAR(512) NOT NULL,
    contract_id VARCHAR(255) NOT NULL,
    version INT NOT NULL,
    contract_group VARCHAR(255),
    topic VARCHAR(255),
    contract_json LONGTEXT,
    PRIMARY KEY (ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS event_trigger (
    id VARCHAR(64) NOT NULL,
    source_key TEXT NOT NULL,
    entry_index INT NOT NULL,
    workflow_id VARCHAR(255) NOT NULL,
    trigger_id VARCHAR(160),
    destination VARCHAR(255) NOT NULL,
    event_type VARCHAR(512) NOT NULL,
    filter_expression LONGTEXT,
    business_key LONGTEXT,
    variables_json LONGTEXT,
    start_policy_json LONGTEXT,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS event_trigger_pause (
    trigger_key VARCHAR(420) NOT NULL,
    paused_at DATETIME(6) NOT NULL,
    paused_by VARCHAR(255),
    PRIMARY KEY (trigger_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS flow_control_key (
    id VARCHAR(64) NOT NULL,
    scope VARCHAR(512) NOT NULL,
    flow_key TEXT,
    window_start DATETIME(6),
    window_count INT DEFAULT 0 NOT NULL,
    last_process_id VARCHAR(255),
    last_business_key VARCHAR(255),
    last_started_at DATETIME(6),
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS flow_control_pending (
    id VARCHAR(64) NOT NULL,
    key_id VARCHAR(64) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    workflow_id VARCHAR(255) NOT NULL,
    request_json LONGTEXT NOT NULL,
    due_at DATETIME(6) NOT NULL,
    enqueued_at DATETIME(6) NOT NULL,
    absorbed INT DEFAULT 1 NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS http_task (
    id VARCHAR(255) NOT NULL,
    process_id VARCHAR(255),
    workflow_definition_id VARCHAR(255),
    step_id VARCHAR(255),
    task_id VARCHAR(255),
    topic VARCHAR(255) NOT NULL,
    variables_json LONGTEXT,
    attempt INT,
    created_at DATETIME(6) NOT NULL,
    lease_until DATETIME(6),
    worker_id VARCHAR(255),
    lease_token VARCHAR(64),
    deliveries INT DEFAULT 0 NOT NULL,
    cancelled BOOLEAN DEFAULT 0 NOT NULL,
    priority INT DEFAULT 50 NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS imported_definition_source (
    id VARCHAR(64) NOT NULL,
    namespace VARCHAR(64) NOT NULL,
    source_key TEXT NOT NULL,
    ids_json LONGTEXT,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS inbound_event_receipt (
    receipt_key VARCHAR(64) NOT NULL,
    receiver TEXT NOT NULL,
    receiver_kind VARCHAR(16) NOT NULL,
    destination VARCHAR(255),
    event_type VARCHAR(512),
    event_source TEXT,
    event_id VARCHAR(512),
    outcome VARCHAR(16) NOT NULL,
    workflow_id VARCHAR(255),
    trigger_id VARCHAR(160),
    business_key TEXT,
    message_name VARCHAR(255),
    correlation_key TEXT,
    detail TEXT,
    received_at DATETIME(6) NOT NULL,
    flow_key VARCHAR(255),
    PRIMARY KEY (receipt_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS log_message_entity (
    id VARCHAR(255) NOT NULL,
    `timestamp` DATETIME(6),
    process_id VARCHAR(255),
    step_execution_id VARCHAR(255),
    message_type VARCHAR(64),
    message LONGTEXT,
    worker_id VARCHAR(255),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS outbox_message_entity (
    id VARCHAR(255) NOT NULL,
    `timestamp` DATETIME(6),
    status VARCHAR(64),
    message_type VARCHAR(512),
    payload LONGTEXT,
    trace_parent VARCHAR(64),
    partition_key VARCHAR(255),
    claimed_by VARCHAR(64),
    claim_until DATETIME(6),
    trace_state VARCHAR(512),
    baggage TEXT,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_created_daily (
    k VARCHAR(512) NOT NULL,
    workflow_definition_id VARCHAR(255),
    created_day DATE,
    cnt BIGINT DEFAULT 0 NOT NULL,
    PRIMARY KEY (k)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_duration_daily (
    k VARCHAR(512) NOT NULL,
    workflow_definition_id VARCHAR(255),
    created_day DATE,
    samples BIGINT DEFAULT 0 NOT NULL,
    total_nanos BIGINT DEFAULT 0 NOT NULL,
    histogram LONGTEXT,
    PRIMARY KEY (k)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_entity (
    id VARCHAR(255) NOT NULL,
    business_key VARCHAR(255),
    name VARCHAR(255),
    variables LONGTEXT,
    status VARCHAR(64),
    completion_percentage INT DEFAULT 0 NOT NULL,
    log LONGTEXT,
    workflow_definition_id VARCHAR(255),
    workflow_definition_version INT DEFAULT 0 NOT NULL,
    workflow_definition_json LONGTEXT,
    created DATETIME(6),
    started DATETIME(6),
    finished DATETIME(6),
    parent_step_execution_id VARCHAR(255),
    paused_at DATETIME(6),
    version INT,
    reply_step_id VARCHAR(255),
    reply_json LONGTEXT,
    reply_outcome VARCHAR(40),
    reply_compensation VARCHAR(40),
    reply_error LONGTEXT,
    replied_at DATETIME(6),
    continued_from_process_id VARCHAR(255),
    continued_as_process_id VARCHAR(255),
    released_business_key VARCHAR(255),
    initiating_actor VARCHAR(255),
    test_run BOOLEAN DEFAULT 0 NOT NULL,
    test_run_request_digest VARCHAR(64),
    rollback_reason VARCHAR(255),
    inherited_business_key VARCHAR(255),
    structured_variables TEXT,
    PRIMARY KEY (id),
    CONSTRAINT process_entity_business_key_key UNIQUE (business_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_finished_daily (
    k VARCHAR(512) NOT NULL,
    workflow_definition_id VARCHAR(255),
    created_day DATE,
    finished_day DATE,
    cnt BIGINT DEFAULT 0 NOT NULL,
    PRIMARY KEY (k)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_index (
    process_id VARCHAR(255) NOT NULL,
    business_key VARCHAR(255),
    workflow_definition_id VARCHAR(255),
    workflow_definition_version INT DEFAULT 0 NOT NULL,
    status VARCHAR(255),
    completion_percentage INT DEFAULT 0 NOT NULL,
    created DATETIME(6),
    started DATETIME(6),
    finished DATETIME(6),
    updated_at DATETIME(6),
    shard_id VARCHAR(255),
    name LONGTEXT,
    PRIMARY KEY (process_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_index_search_attribute (
    process_id VARCHAR(255) NOT NULL,
    attr_name VARCHAR(64) NOT NULL,
    attr_type VARCHAR(16) NOT NULL,
    keyword_value VARCHAR(255),
    number_value DOUBLE,
    date_value DATETIME(6),
    PRIMARY KEY (process_id, attr_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_lock (
    id VARCHAR(520) NOT NULL,
    lock_name VARCHAR(255) NOT NULL,
    lock_key VARCHAR(255) NOT NULL,
    holder_process_id VARCHAR(255),
    holder_step_execution_id VARCHAR(255),
    acquired_at DATETIME(6),
    lease_deadline_at DATETIME(6),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_lock_waiter (
    id VARCHAR(255) NOT NULL,
    lock_name VARCHAR(255) NOT NULL,
    lock_key VARCHAR(255) NOT NULL,
    process_id VARCHAR(255) NOT NULL,
    step_execution_id VARCHAR(255),
    enqueued_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_search_attribute (
    process_id VARCHAR(255) NOT NULL,
    attr_name VARCHAR(64) NOT NULL,
    attr_type VARCHAR(16) NOT NULL,
    keyword_value VARCHAR(255),
    number_value DOUBLE,
    date_value DATETIME(6),
    PRIMARY KEY (process_id, attr_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_status_daily (
    k VARCHAR(512) NOT NULL,
    workflow_definition_id VARCHAR(255),
    created_day DATE,
    status VARCHAR(64),
    cnt BIGINT DEFAULT 0 NOT NULL,
    any_name VARCHAR(255),
    PRIMARY KEY (k)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_trace_context (
    process_id VARCHAR(255) NOT NULL,
    trace_parent VARCHAR(64) NOT NULL,
    trace_state VARCHAR(512),
    baggage TEXT,
    PRIMARY KEY (process_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS process_update (
    id VARCHAR(255) NOT NULL,
    process_id VARCHAR(255) NOT NULL,
    workflow_definition_id VARCHAR(255),
    update_name VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    request_hash VARCHAR(64),
    payload LONGTEXT,
    status VARCHAR(32) NOT NULL,
    result LONGTEXT,
    error LONGTEXT,
    requested_by VARCHAR(255),
    with_start BOOLEAN DEFAULT 0 NOT NULL,
    requested_at DATETIME(6),
    completed_at DATETIME(6),
    expires_at DATETIME(6),
    PRIMARY KEY (id),
    CONSTRAINT uk_process_update_key UNIQUE (process_id, idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS rate_limit_window (
    topic VARCHAR(255) NOT NULL,
    window_start DATETIME(6) NOT NULL,
    used INT DEFAULT 0 NOT NULL,
    PRIMARY KEY (topic)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS resource_entity (
    id VARCHAR(255) NOT NULL,
    `timestamp` DATETIME(6),
    process_id VARCHAR(255),
    step_execution_id VARCHAR(255),
    type VARCHAR(64),
    name VARCHAR(255),
    url LONGTEXT,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS step_duration_daily (
    k VARCHAR(768) NOT NULL,
    workflow_definition_id VARCHAR(255),
    step_id VARCHAR(255),
    created_day DATE,
    samples BIGINT DEFAULT 0 NOT NULL,
    total_nanos BIGINT DEFAULT 0 NOT NULL,
    histogram LONGTEXT,
    PRIMARY KEY (k)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS step_entity (
    id VARCHAR(255) NOT NULL,
    workflow_definition_id VARCHAR(255),
    type VARCHAR(64),
    precondition LONGTEXT,
    name VARCHAR(255),
    description LONGTEXT,
    variables LONGTEXT,
    compensable BOOLEAN DEFAULT 0 NOT NULL,
    timeout BIGINT DEFAULT 0 NOT NULL,
    retries INT DEFAULT 0 NOT NULL,
    compensation_step_id VARCHAR(255),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS step_execution_entity (
    id VARCHAR(255) NOT NULL,
    process_id VARCHAR(255),
    workflow_definition_id VARCHAR(255),
    step_id VARCHAR(255),
    step_json LONGTEXT,
    variables LONGTEXT,
    status VARCHAR(64),
    worker_id VARCHAR(255),
    _order BIGINT DEFAULT 0 NOT NULL,
    started_at DATETIME(6),
    attempt_count INT DEFAULT 0 NOT NULL,
    finished_at DATETIME(6),
    deadline_at DATETIME(6),
    awaiting_message_name VARCHAR(255),
    awaiting_correlation_key VARCHAR(255),
    version INT,
    step_type VARCHAR(255),
    injected_by_step_execution_id VARCHAR(255),
    lock_name VARCHAR(255),
    lock_key VARCHAR(255),
    dispatch_count INT,
    iteration INT,
    superseded BOOLEAN,
    loop_decision VARCHAR(16),
    parent_execution_id VARCHAR(255),
    item_index INT,
    scope_json LONGTEXT,
    output_json LONGTEXT,
    invocation_id VARCHAR(255),
    agent_request LONGTEXT,
    agent_hold_reason VARCHAR(255),
    last_agent_state_sequence BIGINT,
    failure_non_retryable BOOLEAN DEFAULT 0 NOT NULL,
    item_label LONGTEXT,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS step_status_daily (
    k VARCHAR(768) NOT NULL,
    workflow_definition_id VARCHAR(255),
    step_id VARCHAR(255),
    created_day DATE,
    status VARCHAR(64),
    cnt BIGINT DEFAULT 0 NOT NULL,
    first_order BIGINT DEFAULT 0 NOT NULL,
    PRIMARY KEY (k)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS sync_invocation (
    id VARCHAR(255) NOT NULL,
    workflow_definition_id VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    request_hash VARCHAR(255),
    process_id VARCHAR(255) NOT NULL,
    deadline_at DATETIME(6),
    created_at DATETIME(6),
    expires_at DATETIME(6),
    caller_trace_parent VARCHAR(64),
    PRIMARY KEY (id),
    CONSTRAINT uk_sync_invocation_key UNIQUE (workflow_definition_id, idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS workflow_definition_entity (
    id VARCHAR(255) NOT NULL,
    name VARCHAR(255),
    version INT NOT NULL,
    description VARCHAR(255),
    steps_json LONGTEXT,
    limit_concurrent_executions BOOLEAN DEFAULT 0 NOT NULL,
    max_concurrent_executions INT DEFAULT 0 NOT NULL,
    enqueue_on_limit BOOLEAN DEFAULT 0 NOT NULL,
    cron_expression VARCHAR(255),
    default_max_step_executions INT DEFAULT 0 NOT NULL,
    paused BOOLEAN DEFAULT 0 NOT NULL,
    declared_status VARCHAR(32),
    runtime_status VARCHAR(32),
    max_steps INT DEFAULT 0 NOT NULL,
    layout_json LONGTEXT,
    process_lock_json LONGTEXT,
    sync_invocation_json LONGTEXT,
    schedules_json LONGTEXT,
    triggers_json LONGTEXT,
    tags_json LONGTEXT,
    retention_json LONGTEXT,
    search_attributes_json LONGTEXT,
    sensitive_variables_json LONGTEXT,
    updates_json LONGTEXT,
    start_policy_json LONGTEXT,
    business_key_policy VARCHAR(40),
    groups_json LONGTEXT,
    namespace VARCHAR(63),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS workflow_definition_version (
    id VARCHAR(255) NOT NULL,
    definition_id VARCHAR(255) NOT NULL,
    version INT NOT NULL,
    name VARCHAR(255),
    snapshot_json LONGTEXT,
    content_hash VARCHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX IF NOT EXISTS idx_ai_usage_definition_time ON ai_usage_record (workflow_definition_id, recorded_at);

CREATE INDEX IF NOT EXISTS idx_ai_usage_process ON ai_usage_record (process_id);

CREATE INDEX IF NOT EXISTS idx_batch_operation_created ON batch_operation (created_at);

CREATE INDEX IF NOT EXISTS idx_batch_operation_status_created ON batch_operation (status, created_at);

CREATE INDEX IF NOT EXISTS idx_cron_schedule_schedule_id ON cron_schedule (schedule_id);

CREATE INDEX IF NOT EXISTS idx_cron_schedule_workflow ON cron_schedule (workflow_id);

CREATE INDEX IF NOT EXISTS idx_deferred_dispatch_topic ON deferred_dispatch (topic, priority, deferred_at);

CREATE INDEX IF NOT EXISTS idx_event_trigger_workflow_id ON event_trigger (workflow_id);

CREATE INDEX IF NOT EXISTS idx_flow_control_pending_due ON flow_control_pending (due_at);

CREATE INDEX IF NOT EXISTS idx_flow_control_pending_key ON flow_control_pending (key_id, kind);

CREATE INDEX IF NOT EXISTS idx_http_task_lease_until ON http_task (lease_until);

CREATE INDEX IF NOT EXISTS idx_http_task_topic_created ON http_task (topic, created_at);

CREATE INDEX IF NOT EXISTS idx_http_task_topic_priority ON http_task (topic, priority, created_at);

CREATE INDEX IF NOT EXISTS idx_inbound_event_receipt_flow_key_received ON inbound_event_receipt (flow_key, received_at);

CREATE INDEX IF NOT EXISTS idx_inbound_event_receipt_received_at ON inbound_event_receipt (received_at);

CREATE INDEX IF NOT EXISTS idx_inbound_event_receipt_workflow_received ON inbound_event_receipt (workflow_id, received_at);

CREATE INDEX IF NOT EXISTS idx_log_process ON log_message_entity (process_id);

CREATE INDEX IF NOT EXISTS idx_outbox_claim_until ON outbox_message_entity (status, claim_until);

CREATE INDEX IF NOT EXISTS idx_outbox_key_status_ts ON outbox_message_entity (partition_key, status, `timestamp`);

CREATE INDEX IF NOT EXISTS idx_outbox_status_ts ON outbox_message_entity (status, `timestamp`);

CREATE INDEX IF NOT EXISTS idx_pisa_date ON process_index_search_attribute (attr_name, date_value);

CREATE INDEX IF NOT EXISTS idx_pisa_keyword ON process_index_search_attribute (attr_name, keyword_value);

CREATE INDEX IF NOT EXISTS idx_pisa_number ON process_index_search_attribute (attr_name, number_value);

CREATE INDEX IF NOT EXISTS idx_process_created ON process_entity (created DESC);

CREATE INDEX IF NOT EXISTS idx_process_created_daily_day ON process_created_daily (created_day);

CREATE INDEX IF NOT EXISTS idx_process_duration_daily_created ON process_duration_daily (created_day);

CREATE INDEX IF NOT EXISTS idx_process_finished_daily_created ON process_finished_daily (created_day);

CREATE INDEX IF NOT EXISTS idx_process_index_business_key ON process_index (business_key);

CREATE INDEX IF NOT EXISTS idx_process_index_def_status ON process_index (workflow_definition_id, status);

CREATE INDEX IF NOT EXISTS idx_process_index_status ON process_index (status);

CREATE INDEX IF NOT EXISTS idx_process_lock_holder ON process_lock (holder_process_id);

CREATE INDEX IF NOT EXISTS idx_process_lock_lease ON process_lock (lease_deadline_at);

CREATE INDEX IF NOT EXISTS idx_process_lock_waiter_process ON process_lock_waiter (process_id);

CREATE INDEX IF NOT EXISTS idx_process_lock_waiter_queue ON process_lock_waiter (lock_name, lock_key, enqueued_at);

CREATE INDEX IF NOT EXISTS idx_process_parent_step ON process_entity (parent_step_execution_id);

CREATE INDEX IF NOT EXISTS idx_process_released_business_key ON process_entity (released_business_key);

CREATE INDEX IF NOT EXISTS idx_process_retention ON process_entity (workflow_definition_id, status, finished);

CREATE INDEX IF NOT EXISTS idx_process_status ON process_entity (status);

CREATE INDEX IF NOT EXISTS idx_process_status_created ON process_entity (status, created DESC);

CREATE INDEX IF NOT EXISTS idx_process_status_daily_created ON process_status_daily (created_day);

CREATE INDEX IF NOT EXISTS idx_process_update_expires ON process_update (expires_at);

CREATE INDEX IF NOT EXISTS idx_process_update_process ON process_update (process_id);

CREATE INDEX IF NOT EXISTS idx_process_wf_def_version ON process_entity (workflow_definition_id, workflow_definition_version);

CREATE INDEX IF NOT EXISTS idx_psa_date ON process_search_attribute (attr_name, date_value);

CREATE INDEX IF NOT EXISTS idx_psa_keyword ON process_search_attribute (attr_name, keyword_value);

CREATE INDEX IF NOT EXISTS idx_psa_number ON process_search_attribute (attr_name, number_value);

CREATE INDEX IF NOT EXISTS idx_resource_process ON resource_entity (process_id);

CREATE INDEX IF NOT EXISTS idx_step_duration_daily_created ON step_duration_daily (created_day);

CREATE INDEX IF NOT EXISTS idx_step_exec_analytics ON step_execution_entity (workflow_definition_id, step_id, status, _order);

CREATE INDEX IF NOT EXISTS idx_step_exec_awaiting_message ON step_execution_entity (awaiting_message_name, awaiting_correlation_key);

CREATE INDEX IF NOT EXISTS idx_step_exec_deadline ON step_execution_entity (deadline_at);

CREATE INDEX IF NOT EXISTS idx_step_exec_lock ON step_execution_entity (lock_name, lock_key, status);

CREATE INDEX IF NOT EXISTS idx_step_exec_process_status ON step_execution_entity (process_id, status);

CREATE INDEX IF NOT EXISTS idx_step_exec_started_at ON step_execution_entity (started_at DESC);

CREATE INDEX IF NOT EXISTS idx_step_exec_status ON step_execution_entity (status);

CREATE INDEX IF NOT EXISTS idx_step_status_daily_created ON step_status_daily (created_day);

CREATE INDEX IF NOT EXISTS idx_sync_invocation_expires ON sync_invocation (expires_at);

CREATE INDEX IF NOT EXISTS idx_sync_invocation_process ON sync_invocation (process_id);

CREATE INDEX IF NOT EXISTS idx_task_contract_id ON ec_task_contract (contract_id, version);

CREATE INDEX IF NOT EXISTS idx_wf_def_version_def ON workflow_definition_version (definition_id, version);
