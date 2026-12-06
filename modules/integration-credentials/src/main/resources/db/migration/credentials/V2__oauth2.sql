-- OAuth2 authorization code (integration-credentials). An app's client id and secret are sealed like a
-- credential's secrets; a pending consent flow is kept by the SHA-256 of its state, with its PKCE verifier sealed.
CREATE TABLE IF NOT EXISTS workflow_oauth2_app (
    name                     VARCHAR(100)  NOT NULL PRIMARY KEY,
    description              VARCHAR(1000),
    authorization_uri        VARCHAR(2000) NOT NULL,
    token_uri                VARCHAR(2000) NOT NULL,
    scopes                   VARCHAR(4000) NOT NULL,
    pkce                     BOOLEAN       NOT NULL,
    client_authentication    VARCHAR(20)   NOT NULL,
    authorization_parameters VARCHAR(4000) NOT NULL,
    hosts                    VARCHAR(4000) NOT NULL,
    key_id                   VARCHAR(32)   NOT NULL,
    wrapped_key              VARCHAR(200)  NOT NULL,
    ciphertext               TEXT          NOT NULL,
    created_at               TIMESTAMP     NOT NULL,
    created_by               VARCHAR(200),
    updated_at               TIMESTAMP     NOT NULL,
    updated_by               VARCHAR(200)
);

CREATE TABLE IF NOT EXISTS workflow_oauth2_authorization (
    state_hash      VARCHAR(64)   NOT NULL PRIMARY KEY,
    credential_name VARCHAR(100)  NOT NULL,
    app             VARCHAR(100)  NOT NULL,
    mode            VARCHAR(20)   NOT NULL,
    description     VARCHAR(1000),
    hosts           VARCHAR(4000) NOT NULL,
    scope           VARCHAR(2000),
    redirect_uri    VARCHAR(2000) NOT NULL,
    key_id          VARCHAR(32),
    wrapped_key     VARCHAR(200),
    ciphertext      TEXT,
    created_by      VARCHAR(200),
    created_at      TIMESTAMP     NOT NULL,
    expires_at      TIMESTAMP     NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_oauth2_authorization_expiry ON workflow_oauth2_authorization (expires_at);
