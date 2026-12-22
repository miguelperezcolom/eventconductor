-- See db/migration/workflow/V69: messages kept for WAIT_FOR_MESSAGE steps with a `buffer`. ORA-00955 (name
-- already used) and ORA-01408 (column list already indexed) are ignored: a schema ddl-auto built may have them.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE buffered_message (
    id VARCHAR2(64 CHAR) NOT NULL,
    subscription_key VARCHAR2(64 CHAR) NOT NULL,
    message_name VARCHAR2(255 CHAR) NOT NULL,
    correlation_key VARCHAR2(1024 CHAR),
    payload CLOB,
    received_at TIMESTAMP(6) NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_buffered_message PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_buffered_message_key_received ON buffered_message (subscription_key, received_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_buffered_message_expires_at ON buffered_message (expires_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_buffered_message_name_received ON buffered_message (message_name, received_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/
