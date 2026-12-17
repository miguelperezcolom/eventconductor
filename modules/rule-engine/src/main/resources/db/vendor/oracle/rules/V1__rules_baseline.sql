-- EventConductor rules schema for Oracle: the baseline at V1,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/rules reach at V1.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

-- Each statement is idempotent (ORA-00955 / ORA-01408 / ORA-02260 / ORA-02261 are ignored), so it adopts a
-- schema built by ddl-auto and runs on Oracle 19c, which has no IF NOT EXISTS.

BEGIN
  EXECUTE IMMEDIATE 'CREATE TABLE ec_rule (
    id VARCHAR2(255 CHAR) NOT NULL,
    name VARCHAR2(255 CHAR),
    type VARCHAR2(64 CHAR),
    version NUMBER(10) DEFAULT 0 NOT NULL,
    rule_json CLOB,
    CONSTRAINT pk_ec_rule PRIMARY KEY (id)
)';
EXCEPTION WHEN OTHERS THEN
  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;
END;
/
