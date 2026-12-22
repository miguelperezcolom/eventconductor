-- EventConductor forms schema for MariaDB: the baseline at V10,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/forms reach at V10.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

CREATE TABLE IF NOT EXISTS field_entity (
    form_id VARCHAR(255) NOT NULL,
    id VARCHAR(255) NOT NULL,
    label VARCHAR(255),
    data_type VARCHAR(64),
    stereotype VARCHAR(64),
    required BOOLEAN DEFAULT 0 NOT NULL,
    description LONGTEXT,
    field_order INT DEFAULT 0 NOT NULL,
    options LONGTEXT,
    options_source LONGTEXT,
    output_only BOOLEAN DEFAULT 0 NOT NULL,
    PRIMARY KEY (form_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS form_entity (
    id VARCHAR(255) NOT NULL,
    name VARCHAR(255),
    description LONGTEXT,
    required_scopes LONGTEXT,
    required_roles LONGTEXT,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS form_execution_candidate_group (
    form_execution_id VARCHAR(255) NOT NULL,
    candidate VARCHAR(255) NOT NULL,
    PRIMARY KEY (form_execution_id, candidate)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS form_execution_candidate_user (
    form_execution_id VARCHAR(255) NOT NULL,
    candidate VARCHAR(255) NOT NULL,
    PRIMARY KEY (form_execution_id, candidate)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS form_execution_entity (
    id VARCHAR(255) NOT NULL,
    form_id VARCHAR(255),
    process_id VARCHAR(255),
    step_id VARCHAR(255),
    step_execution_id VARCHAR(255),
    variables LONGTEXT,
    `values` LONGTEXT,
    status VARCHAR(64),
    user_id VARCHAR(255),
    user_group VARCHAR(255),
    priority INT,
    due_date DATETIME(6),
    follow_up_date DATETIME(6),
    business_key VARCHAR(255),
    created_at DATETIME(6),
    escalation_level INT,
    escalated_at DATETIME(6),
    restricted BOOLEAN,
    namespace VARCHAR(63),
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX IF NOT EXISTS idx_form_exec_business_key ON form_execution_entity (business_key);

CREATE INDEX IF NOT EXISTS idx_form_exec_candidate_group ON form_execution_candidate_group (candidate);

CREATE INDEX IF NOT EXISTS idx_form_exec_candidate_user ON form_execution_candidate_user (candidate);

CREATE INDEX IF NOT EXISTS idx_form_exec_namespace ON form_execution_entity (namespace);

CREATE INDEX IF NOT EXISTS idx_form_exec_process ON form_execution_entity (process_id);

CREATE INDEX IF NOT EXISTS idx_form_exec_status_due ON form_execution_entity (status, due_date);

CREATE INDEX IF NOT EXISTS idx_form_exec_status_priority ON form_execution_entity (status, priority);

CREATE INDEX IF NOT EXISTS idx_form_exec_status_user ON form_execution_entity (status, user_id);

CREATE INDEX IF NOT EXISTS idx_form_exec_step_execution ON form_execution_entity (step_execution_id);
