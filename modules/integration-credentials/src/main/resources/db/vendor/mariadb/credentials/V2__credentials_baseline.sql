-- EventConductor credentials schema for MariaDB: the baseline at V2,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/credentials reach at V2.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

CREATE TABLE IF NOT EXISTS workflow_credential (
    name VARCHAR(100) NOT NULL,
    type VARCHAR(40) NOT NULL,
    description VARCHAR(1000),
    hosts TEXT NOT NULL,
    settings TEXT NOT NULL,
    status VARCHAR(20) NOT NULL,
    status_reason VARCHAR(1000),
    key_id VARCHAR(32) NOT NULL,
    wrapped_key VARCHAR(200) NOT NULL,
    ciphertext LONGTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    created_by VARCHAR(200),
    updated_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(200),
    last_used_at DATETIME(6),
    PRIMARY KEY (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS workflow_credential_audit (
    id VARCHAR(36) NOT NULL,
    credential_name VARCHAR(100) NOT NULL,
    action VARCHAR(40) NOT NULL,
    actor VARCHAR(200),
    at DATETIME(6) NOT NULL,
    detail TEXT,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS workflow_oauth2_app (
    name VARCHAR(100) NOT NULL,
    description VARCHAR(1000),
    authorization_uri TEXT NOT NULL,
    token_uri TEXT NOT NULL,
    scopes TEXT NOT NULL,
    pkce BOOLEAN NOT NULL,
    client_authentication VARCHAR(20) NOT NULL,
    authorization_parameters TEXT NOT NULL,
    hosts TEXT NOT NULL,
    key_id VARCHAR(32) NOT NULL,
    wrapped_key VARCHAR(200) NOT NULL,
    ciphertext LONGTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    created_by VARCHAR(200),
    updated_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(200),
    PRIMARY KEY (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS workflow_oauth2_authorization (
    state_hash VARCHAR(64) NOT NULL,
    credential_name VARCHAR(100) NOT NULL,
    app VARCHAR(100) NOT NULL,
    `mode` VARCHAR(20) NOT NULL,
    description VARCHAR(1000),
    hosts TEXT NOT NULL,
    scope TEXT,
    redirect_uri TEXT NOT NULL,
    key_id VARCHAR(32),
    wrapped_key VARCHAR(200),
    ciphertext LONGTEXT,
    created_by VARCHAR(200),
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    PRIMARY KEY (state_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX IF NOT EXISTS idx_credential_audit_name ON workflow_credential_audit (credential_name, at);

CREATE INDEX IF NOT EXISTS idx_oauth2_authorization_expiry ON workflow_oauth2_authorization (expires_at);
