-- EventConductor credentials schema for Oracle: the baseline at V2,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/credentials reach at V2.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

-- Each statement is idempotent (ORA-00955 / ORA-01408 / ORA-02260 / ORA-02261 are ignored), so it adopts a
-- schema built by ddl-auto and runs on Oracle 19c, which has no IF NOT EXISTS.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE workflow_credential (
    name VARCHAR2(100 CHAR) NOT NULL,
    type VARCHAR2(40 CHAR) NOT NULL,
    description VARCHAR2(1000 CHAR),
    hosts VARCHAR2(4000 CHAR) NOT NULL,
    settings VARCHAR2(4000 CHAR) NOT NULL,
    status VARCHAR2(20 CHAR) NOT NULL,
    status_reason VARCHAR2(1000 CHAR),
    key_id VARCHAR2(32 CHAR) NOT NULL,
    wrapped_key VARCHAR2(200 CHAR) NOT NULL,
    ciphertext CLOB NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    created_by VARCHAR2(200 CHAR),
    updated_at TIMESTAMP(6) NOT NULL,
    updated_by VARCHAR2(200 CHAR),
    last_used_at TIMESTAMP(6),
    CONSTRAINT pk_workflow_credential PRIMARY KEY (name)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE workflow_credential_audit (
    id VARCHAR2(36 CHAR) NOT NULL,
    credential_name VARCHAR2(100 CHAR) NOT NULL,
    action VARCHAR2(40 CHAR) NOT NULL,
    actor VARCHAR2(200 CHAR),
    at TIMESTAMP(6) NOT NULL,
    detail VARCHAR2(2000 CHAR),
    CONSTRAINT pk_workflow_credential_audit PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE workflow_oauth2_app (
    name VARCHAR2(100 CHAR) NOT NULL,
    description VARCHAR2(1000 CHAR),
    authorization_uri VARCHAR2(2000 CHAR) NOT NULL,
    token_uri VARCHAR2(2000 CHAR) NOT NULL,
    scopes VARCHAR2(4000 CHAR) NOT NULL,
    pkce NUMBER(1) NOT NULL,
    client_authentication VARCHAR2(20 CHAR) NOT NULL,
    authorization_parameters VARCHAR2(4000 CHAR) NOT NULL,
    hosts VARCHAR2(4000 CHAR) NOT NULL,
    key_id VARCHAR2(32 CHAR) NOT NULL,
    wrapped_key VARCHAR2(200 CHAR) NOT NULL,
    ciphertext CLOB NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    created_by VARCHAR2(200 CHAR),
    updated_at TIMESTAMP(6) NOT NULL,
    updated_by VARCHAR2(200 CHAR),
    CONSTRAINT pk_workflow_oauth2_app PRIMARY KEY (name)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE workflow_oauth2_authorization (
    state_hash VARCHAR2(64 CHAR) NOT NULL,
    credential_name VARCHAR2(100 CHAR) NOT NULL,
    app VARCHAR2(100 CHAR) NOT NULL,
    "MODE" VARCHAR2(20 CHAR) NOT NULL,
    description VARCHAR2(1000 CHAR),
    hosts VARCHAR2(4000 CHAR) NOT NULL,
    scope VARCHAR2(2000 CHAR),
    redirect_uri VARCHAR2(2000 CHAR) NOT NULL,
    key_id VARCHAR2(32 CHAR),
    wrapped_key VARCHAR2(200 CHAR),
    ciphertext CLOB,
    created_by VARCHAR2(200 CHAR),
    created_at TIMESTAMP(6) NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_workflow_oauth2_authorization PRIMARY KEY (state_hash)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_credential_audit_name ON workflow_credential_audit (credential_name, at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_oauth2_authorization_expiry ON workflow_oauth2_authorization (expires_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/
