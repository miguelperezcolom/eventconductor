-- EventConductor processindex schema for Oracle: the baseline at V5,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/processindex reach at V5.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

-- Each statement is idempotent (ORA-00955 / ORA-01408 / ORA-02260 / ORA-02261 are ignored), so it adopts a
-- schema built by ddl-auto and runs on Oracle 19c, which has no IF NOT EXISTS.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE message_subscription (
    step_execution_id VARCHAR2(255 CHAR) NOT NULL,
    message_name VARCHAR2(255 CHAR) NOT NULL,
    correlation_key VARCHAR2(255 CHAR) NOT NULL,
    shard_id VARCHAR2(255 CHAR),
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_message_subscription PRIMARY KEY (step_execution_id)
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
  EXECUTE IMMEDIATE 'CREATE TABLE process_placement (
    business_key VARCHAR2(255 CHAR) NOT NULL,
    shard_id VARCHAR2(255 CHAR) NOT NULL,
    claimed_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_process_placement PRIMARY KEY (business_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_message_subscription_name_key ON message_subscription (message_name, correlation_key)';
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
