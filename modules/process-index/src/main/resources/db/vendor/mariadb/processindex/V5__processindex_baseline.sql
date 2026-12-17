-- EventConductor processindex schema for MariaDB: the baseline at V5,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/processindex reach at V5.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

CREATE TABLE IF NOT EXISTS message_subscription (
    step_execution_id VARCHAR(255) NOT NULL,
    message_name VARCHAR(255) NOT NULL,
    correlation_key VARCHAR(255) NOT NULL,
    shard_id VARCHAR(255),
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (step_execution_id)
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

CREATE TABLE IF NOT EXISTS process_placement (
    business_key VARCHAR(255) NOT NULL,
    shard_id VARCHAR(255) NOT NULL,
    claimed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (business_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX IF NOT EXISTS idx_message_subscription_name_key ON message_subscription (message_name, correlation_key);

CREATE INDEX IF NOT EXISTS idx_pisa_date ON process_index_search_attribute (attr_name, date_value);

CREATE INDEX IF NOT EXISTS idx_pisa_keyword ON process_index_search_attribute (attr_name, keyword_value);

CREATE INDEX IF NOT EXISTS idx_pisa_number ON process_index_search_attribute (attr_name, number_value);

CREATE INDEX IF NOT EXISTS idx_process_index_business_key ON process_index (business_key);

CREATE INDEX IF NOT EXISTS idx_process_index_def_status ON process_index (workflow_definition_id, status);

CREATE INDEX IF NOT EXISTS idx_process_index_status ON process_index (status);
