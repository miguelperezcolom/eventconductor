-- EventConductor forms schema for Oracle: the baseline at V10,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/forms reach at V10.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

-- Each statement is idempotent (ORA-00955 / ORA-01408 / ORA-02260 / ORA-02261 are ignored), so it adopts a
-- schema built by ddl-auto and runs on Oracle 19c, which has no IF NOT EXISTS.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE field_entity (
    form_id VARCHAR2(255 CHAR) NOT NULL,
    id VARCHAR2(255 CHAR) NOT NULL,
    label VARCHAR2(255 CHAR),
    data_type VARCHAR2(64 CHAR),
    stereotype VARCHAR2(64 CHAR),
    required NUMBER(1) DEFAULT 0 NOT NULL,
    description CLOB,
    field_order NUMBER(10) DEFAULT 0 NOT NULL,
    options CLOB,
    options_source CLOB,
    output_only NUMBER(1) DEFAULT 0 NOT NULL,
    CONSTRAINT pk_field_entity PRIMARY KEY (form_id, id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE form_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    name VARCHAR2(255 CHAR),
    description CLOB,
    required_scopes CLOB,
    required_roles CLOB,
    CONSTRAINT pk_form_entity PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE form_execution_candidate_group (
    form_execution_id VARCHAR2(255 CHAR) NOT NULL,
    candidate VARCHAR2(255 CHAR) NOT NULL,
    CONSTRAINT pk_form_execution_candidate_group PRIMARY KEY (form_execution_id, candidate)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE form_execution_candidate_user (
    form_execution_id VARCHAR2(255 CHAR) NOT NULL,
    candidate VARCHAR2(255 CHAR) NOT NULL,
    CONSTRAINT pk_form_execution_candidate_user PRIMARY KEY (form_execution_id, candidate)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE form_execution_entity (
    id VARCHAR2(255 CHAR) NOT NULL,
    form_id VARCHAR2(255 CHAR),
    process_id VARCHAR2(255 CHAR),
    step_id VARCHAR2(255 CHAR),
    step_execution_id VARCHAR2(255 CHAR),
    variables CLOB,
    "values" CLOB,
    status VARCHAR2(64 CHAR),
    user_id VARCHAR2(255 CHAR),
    user_group VARCHAR2(255 CHAR),
    priority NUMBER(10),
    due_date TIMESTAMP(6),
    follow_up_date TIMESTAMP(6),
    business_key VARCHAR2(255 CHAR),
    created_at TIMESTAMP(6),
    escalation_level NUMBER(10),
    escalated_at TIMESTAMP(6),
    restricted NUMBER(1),
    namespace VARCHAR2(63 CHAR),
    CONSTRAINT pk_form_execution_entity PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_business_key ON form_execution_entity (business_key)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_candidate_group ON form_execution_candidate_group (candidate)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_candidate_user ON form_execution_candidate_user (candidate)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_namespace ON form_execution_entity (namespace)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_process ON form_execution_entity (process_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_status_due ON form_execution_entity (status, due_date)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_status_priority ON form_execution_entity (status, priority)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_status_user ON form_execution_entity (status, user_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_form_exec_step_execution ON form_execution_entity (step_execution_id)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/
