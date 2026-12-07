-- The credential store (integration-credentials). Secrets are sealed: AES-256-GCM under a per-credential data
-- key, wrapped by the configured master key; nothing in these tables is a usable secret on its own.
CREATE TABLE IF NOT EXISTS workflow_credential (
    name            VARCHAR(100)  NOT NULL PRIMARY KEY,
    type            VARCHAR(40)   NOT NULL,
    description     VARCHAR(1000),
    hosts           VARCHAR(4000) NOT NULL,
    settings        VARCHAR(4000) NOT NULL,
    status          VARCHAR(20)   NOT NULL,
    status_reason   VARCHAR(1000),
    key_id          VARCHAR(32)   NOT NULL,
    wrapped_key     VARCHAR(200)  NOT NULL,
    ciphertext      TEXT          NOT NULL,
    created_at      TIMESTAMP     NOT NULL,
    created_by      VARCHAR(200),
    updated_at      TIMESTAMP     NOT NULL,
    updated_by      VARCHAR(200),
    last_used_at    TIMESTAMP
);

CREATE TABLE IF NOT EXISTS workflow_credential_audit (
    id              VARCHAR(36)   NOT NULL PRIMARY KEY,
    credential_name VARCHAR(100)  NOT NULL,
    action          VARCHAR(40)   NOT NULL,
    actor           VARCHAR(200),
    at              TIMESTAMP     NOT NULL,
    detail          VARCHAR(2000)
);

CREATE INDEX IF NOT EXISTS idx_credential_audit_name ON workflow_credential_audit (credential_name, at);
