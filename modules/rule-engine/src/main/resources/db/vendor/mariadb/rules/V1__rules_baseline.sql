-- EventConductor rules schema for MariaDB: the baseline at V1,
-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/rules reach at V1.
-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;
-- every later migration is written for each database by hand.

CREATE TABLE IF NOT EXISTS ec_rule (
    id VARCHAR(255) NOT NULL,
    name VARCHAR(255),
    type VARCHAR(64),
    version INT DEFAULT 0 NOT NULL,
    rule_json LONGTEXT,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
