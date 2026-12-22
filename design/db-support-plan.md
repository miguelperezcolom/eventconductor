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

## PR B — Oracle (done)

Same shape: `db/vendor/oracle`, each statement wrapped to ignore "already exists" so it runs on 19c (no
`IF NOT EXISTS`) and adopts `ddl-auto` schemas; `CLOB` for `TEXT`; reserved/illegal identifiers
(`_order`, `mode`, `values`) quoted consistently with what Hibernate emits; empty string = NULL; no `LIMIT`.
Testcontainers `gvenzl/oracle-free`.

## PR C — MongoDB: option 2, done

The owner asked for MongoDB storage; option 2 below (embedded-only, memory mode's feature set made durable)
is what shipped, `workflow.persistence=mongo`:

- **Memory mode's semantics, durable.** The Mongo stores (`infra/out/mongo`) mirror the memory ones: the
  same synchronous dispatch through `DeferredEvents`, so the memory-mode end-to-end suite is their contract —
  CI runs all of it on MongoDB (`-De2e.persistence=mongo`, job *Embedded suite on MongoDB*), plus store tests
  in workflow-engine on Testcontainers.
- **No multi-document transactions** (so no replica set): each event a save raises is inserted into
  `ec_outbox` before it is handled and deleted after, which makes delivery at-least-once across crashes
  without a transaction; `MongoOutboxRelay` redelivers rows past their grace period (findAndModify claims).
- **Identity within a node.** The engine's synchronous dispatch relies on memory mode's shared instances (a
  handler run inside a save changes the object the saver holds). `MongoIdentityMap` gives every reader the
  same instance while the document's `rev` is unchanged, weakly held; another node's write is read afresh.
- **Coordination.** Unique indexes (business-key holder, idempotency keys) and lease documents
  (`MongoMutex`: per-process lock, serialization locks, flow-control keys, the cron scan with its last fire
  times persisted).
- **Follow-up (same release):** API-deployed definitions and task contracts (`ec_workflow_definition`,
  `ec_task_contract`, the latest version of each restored over the classpath's), the HTTP task queue
  (`ec_http_task`, CAS on `rev`, `HttpTaskQueueContract`), polling state (`ec_poll_state`), credentials and
  OAuth2 (`ec_credential*`, `ec_oauth2_*`), forms (`forms.persistence=mongo`, `TaskInboxQueryContract` on
  Mongo) and rules (`rules.persistence=mongo`). The excluder keeps Mongo's auto-configuration when any of
  those properties is `mongo`.
- **Left out, on purpose, documented:** the distributed mode — every command commits state, outbox, receipt
  and idempotency record in one JPA transaction, the drain and partition locks use `SKIP LOCKED`, and the
  consumer's offsets follow it; on Mongo that is replica-set transactions threaded through every use case,
  for no gain over the four relational databases supported. Also a definition's version history and analytics
  rollups (analytics are computed from the stores, as in memory mode).

The original sizing, for the record:

A `workflow.persistence=mongo` adapter is not "the ports over another driver". What `jpa` gives today, and what
a Mongo store would have to give for the same promises:

- **The outbox.** Every save writes the process row and its domain events in one transaction, and a relay
  (`OutboxDrain`: `FOR UPDATE SKIP LOCKED` claims, per-key ordering, retention) delivers them. Memory mode
  dispatches events in-process instead, which is fine for memory and wrong for a durable store: a crash between
  the save and the dispatch leaves a process that never moves. So Mongo needs its own outbox (multi-document
  transactions, hence a replica set) and a relay built on `findOneAndUpdate` claims.
- **The size.** The `jpa` side is 57 conditional beans, about 7,400 lines (8,900 in workflow-engine's
  persistence package alone): processes, steps and their 26 hand-written queries, definitions and versions,
  locks and waiters, rate limits and flow control, HTTP task queue, batch operations, search attributes,
  analytics, purge, timers/cron/lease-reaper schedulers that read the tables directly, the admin UI's child
  views, plus forms, rules, credentials, polling and the process index. Memory mode is about 2,500 lines
  because it gives up durability, multi-node claims and the read models.
- **The parity tax.** Every later feature that touches persistence would need a third implementation
  (JPA, memory, Mongo) and a third run of its contracts.

Options, smallest first:

1. **Documented non-goal.** Relational only (PostgreSQL, MariaDB, Oracle, H2). No cost.
2. **Embedded-only Mongo**, the memory mode's feature set made durable: processes, steps, definitions,
   task contracts, logs, locks, timers, with a Mongo outbox for at-least-once delivery. No kafka/distributed
   mode, no analytics read model or HTTP worker queue across nodes. A few thousand lines and its own contract
   suite.
3. **Full parity** with `jpa`, distributed mode included: in effect a second persistence layer to keep in step.

The original plan, if the owner picks 2 or 3: Spring Data MongoDB adapters for the repository ports, held to
the same contracts as JPA (Testcontainers mongo), transactions where a write must be atomic, the indexes
the queries need; stores that cannot sensibly live in MongoDB documented as such, not faked.
