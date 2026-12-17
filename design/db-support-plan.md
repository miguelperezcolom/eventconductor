# Database support: MariaDB, Oracle, MongoDB

Owner request (2026-12-17): make MariaDB and Oracle real, tested targets, and add MongoDB as a store.
One PR per database.

## Starting point

- The engines' schema is Flyway migrations written for PostgreSQL (H2 runs them in PostgreSQL mode):
  workflow V65, forms V10, rules V1, credentials V2, polling V1, process-index V5 — 53 tables, ~80 indexes.
- MariaDB and Oracle were "supported at JPA and locking level": lock dialects and portable queries existed,
  but no migrations ran there (`ddl-auto` + indexes by hand) and nothing ran in CI against them.
- All schemas are applied through one chokepoint, `ManagedSchema`, and the persistence code already has
  per-database seams (`DbLockDialect`, upsert fallbacks in the read stores).

## Design

- **Per-database migration sets.** `ManagedSchema` reads the database from the connection and applies
  `db/migration/<engine>` (PostgreSQL, H2, unknown) or `db/vendor/<db>/<engine>`. PostgreSQL histories are
  untouched. Each new database starts from a **baseline at the version PostgreSQL had reached**, generated
  from PostgreSQL's real schema (`scripts/db/translate-schema.py` over `pg_dump --schema-only`), idempotent
  so it adopts a `ddl-auto` schema. Every later migration is written for each database by hand.
- **Guards.** `scripts/db/check-vendor-migrations.sh` (CI): every set reaches the same version.
  `SchemaParity*Test`: the sets build the same tables, columns, nullability and indexes on real databases.
- **Tests on the real thing.** The existing persistence contracts (abstract `*Contract` classes) get a
  subclass per database, and the JPA end-to-end suite runs per database (`-Pdb-tests -De2e.database=…`,
  `VendorDatabaseInitializer`: a fresh database per context, migrations applied, Hibernate `validate`).
- **MySQL** is refused (no `CREATE INDEX IF NOT EXISTS`, untested), with a message saying what to do.

## PR A — MariaDB (done in this PR)

Findings fixed: concurrent `SKIP LOCKED` claims deadlock under MariaDB's default REPEATABLE READ (READ
COMMITTED required, warned at startup, set in the standalone apps); the process index's text filter used `||`
(OR in MariaDB) and its page `NULLS LAST`.

## PR B — Oracle

Same shape: `db/vendor/oracle`, each statement wrapped to ignore "already exists" so it runs on 19c (no
`IF NOT EXISTS`) and adopts `ddl-auto` schemas; `CLOB` for `TEXT`; reserved/illegal identifiers
(`_order`, `mode`, `values`) quoted consistently with what Hibernate emits; empty string = NULL; no `LIMIT`.
Testcontainers `gvenzl/oracle-free`.

## PR C — MongoDB

A `workflow.persistence=mongo` adapter (Spring Data MongoDB) implementing the repository ports, held to the
same contracts as JPA, with transactions (replica set) where a write must be atomic and the indexes the
queries need. Stores that cannot sensibly live in MongoDB are documented as such, not faked.
