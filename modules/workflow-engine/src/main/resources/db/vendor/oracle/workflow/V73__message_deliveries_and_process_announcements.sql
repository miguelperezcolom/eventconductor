-- See db/migration/workflow/V73. ORA-00955 (name already used), ORA-01408 (column list already indexed) and
-- ORA-01430 (column already exists) are ignored: a schema ddl-auto built may have them.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE message_delivery (
    delivery_key VARCHAR2(64 CHAR) NOT NULL,
    taken_by CLOB,
    taken_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_message_delivery PRIMARY KEY (delivery_key)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'CREATE INDEX idx_message_delivery_taken_at ON message_delivery (taken_at)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/

BEGIN
  EXECUTE IMMEDIATE 'ALTER TABLE process_entity ADD (announced_at TIMESTAMP(6))';
EXCEPTION
  WHEN OTHERS THEN
    IF SQLCODE != -1430 THEN
      RAISE;
    END IF;
END;
/
