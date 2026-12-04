# Plan: covering Salesforce Automation Studio use cases — from the outside of the core

> Status: **IMPLEMENTED (2026-12-01)** — P0–P5 in PRs #710–#714 (stacked). Owner's constraints: **nothing may break** and **the core stays
> untouched** — `workflow-engine`, `shared`, the definition schema and the step types do not change.
> Everything here is a new, opt-in module that plugs into extension points that already exist; with the
> module off the classpath the system is byte-for-byte what it was. One PR per phase.
> Related: `CAMEL-HOP-COVERAGE-PLAN.md` (P5 `worker-sql`, file triggers), `INTEGRATIONS-PLAN.md`
> (credentials, `TRANSFORM`) — the parts of those that need core changes are **not** in this plan.

## 1. Goal

Automation Studio (Salesforce Marketing Cloud) automates **batch data work**: *"every night at 02:00, or
when a file lands on the SFTP, import it, run a few SQL queries to build a segment, check the segment is
not empty, extract it to a file and send an email"*. Its activities:

| Automation Studio | EventConductor today | Gap |
|---|---|---|
| Schedule starting source | `schedules` (cron) | — |
| File Drop starting source | — | **`trigger-files`** (§3.3) |
| Steps (serial) / activities in a step (parallel) | steps, `FORK`/`JOIN`, `forEach` | — |
| Wait activity | `TIMER` | — |
| Script activity (SSJS) | any worker (embedded, Kafka, HTTP, Python) | — |
| API calls | `HTTP_CALL` | — |
| **SQL Query activity** | — | **`worker-sql`** (§3.1) |
| **Verification activity** (stop if a count is off) | `CHOICE` on a variable a worker set | `verify` on SQL jobs (§3.1) |
| **Import / Data Extract / File Transfer** | — | **`worker-files`** (§3.2) |
| Send Email | — | **`worker-mail`** (§3.4) |
| Run history, error notifications | process list, incidents, retries, batch ops | — |
| Filter / Refresh Group / Data Extensions | — | out: marketing-cloud specific |

What EC already does better: branching (Verification can only stop), compensation, retries per step,
incidents, versioning and migration of running instances, human tasks, definitions as reviewable files.

## 2. Extension points used (none added)

- **Workers** — `TaskRegistration` beans (module `worker-api`), collected by whatever transport is on
  the classpath: `worker-embedded` in the engine's pod, `worker-kafka` in a worker deployment. This is how
  `worker-http` and `worker-llm` ship. A step runs one with the existing `ACTION` step:
  `task: sql-build-segment@1` (+ `topic:` when not the default).
- **Inbound events** — `InboundEventService.receive(InboundEvent)`, the single ingest that
  `inbound-events-kafka`, REST and MCP already use. Definitions react with the existing `triggers:`
  (destination + type + filter + variables), receipts give exactly-once per `(source, id)`.

Because `ACTION` has no per-step input block (and adding one would touch the core), **each job is
declared on the worker side**, by name, in configuration; the step names the job, the job reads its
parameters from the process variables by name. This is also the safer shape: no SQL, path or host lives
in a definition imported from git — the same rule `HTTP_CALL` follows with `connection` and `${secret:}`.

## 3. Design

### 3.1 `worker-sql` — SQL Query and Verification activities

Module `modules/worker-sql`. One task per configured job: `sql-<job>@1` on topic `sql-jobs`.

```yaml
workflow:
  sql:
    datasources:                 # named; none configured → the application's DataSource as "default"
      crm: { url: jdbc:postgresql://db/crm, username: etl, password: "${CRM_DB_PASSWORD}" }
    jobs:
      build-segment:
        datasource: crm
        sql: |                   # or  file: classpath:sql/build-segment.sql
          insert into segment_vip (customer_id, email)
          select id, email from customers
          where last_purchase >= :since and country = :country
        target: { table: segment_vip, mode: overwrite }   # overwrite → delete from target first, same tx
        parameters: [since, country]                      # bound as :since / :country from process variables
        rowCountVariable: vipCount                        # the step's output
        verify: { minRows: 1 }                            # Verification activity
      count-pending:
        sql: select count(*) as pending, max(created_at) as newest from orders where status = 'NEW'
        result: first                                     # none | first | rows (rows capped by maxRows)
```

```yaml
- id: segment
  type: ACTION
  task: sql-build-segment@1
  topic: sql-jobs
  preconditionStepId: start
```

- **Contract**: like any task a definition names, each job has a `.ectask` contract — `id: sql-<job>`,
  `version: 1`, `topic: sql-jobs`, `input` = its parameters, `output` = its row count / result columns —
  in `classpath:/tasks/` (memory) or imported (jpa). The engine refuses a definition naming an unknown
  task, so a typo is caught at import; the IDE plugins and the Maven plugin complete and validate it.
  *(Later, outside the core: a goal that writes the contract from the job's configuration.)*
- **Statements**: one or more, separated by `;` on their own line, run in **one transaction**;
  `target.mode: overwrite` prepends `delete from <table>` in that transaction (`append` adds nothing).
  Upsert is written in SQL by the author (`insert … on conflict …`): dialect-specific, no abstraction.
- **Parameters**: named (`:name`) through `NamedParameterJdbcTemplate`, always bound, never
  interpolated. A parameter missing from the process variables fails the step, non-retryable.
- **Output**: `rowCountVariable` (rows affected by the last statement, or rows returned) and, for
  `result: first|rows`, the columns as variables / a JSON array in `resultVariable` (default `rows`),
  capped by `maxRows` (default 100) — **data by reference**: bulk data stays in tables, not variables.
- **verify**: `minRows` / `maxRows` on the row count. Failing it rolls back the transaction and fails the
  step **non-retryable** with `VERIFICATION_FAILED: …` — an incident the operator sees, or a path the
  definition takes (the step's existing failure handling). Unlike Automation Studio, the definition can
  branch on `vipCount` with `CHOICE` instead.
- **Timeout**: `queryTimeout` per job (default PT30M) on the JDBC statement; `context.isCancelled()`
  checked between statements.
- **Metrics**: `eventconductor.sql.jobs{job,outcome}` timer.
- `workflow.sql.enabled=false` disables it. JDBC drivers are the deployment's choice (not shipped).

### 3.2 `worker-files` — Import, Data Extract, File Transfer

Module `modules/worker-files`, tasks `files-<job>@1` on topic `file-jobs`. Locations are **named roots**
in configuration (`workflow.files.locations.inbox: { path: /data/inbox }`); a job's file name comes from a
process variable and is resolved **inside** its root (no `..`, no absolute paths — path traversal refused).

- `kind: import` — CSV (header row, delimiter, charset) → a table via batched inserts, in chunks,
  `target.mode: overwrite|append`, `rowCountVariable`, `verify` as in §3.1. Bad rows: fail (default) or
  skip up to `maxErrors`.
- `kind: extract` — a query → CSV file in a location (`fileName` template over the variables, e.g.
  `segment-${runDate}.csv`), optional gzip.
- `kind: transfer` — move/copy/archive a file between locations (e.g. `inbox` → `archive`).
- The storage is a small SPI (`FileLocation`): local filesystem first; SFTP and S3 as later adapters
  in their own modules (optional dependencies), not in this phase.

### 3.3 `trigger-files` — File Drop starting source

Module `modules/trigger-files`, runs where the engine runs (it needs `InboundEventService`).

```yaml
workflow:
  files:
    drops:
      partner-orders: { path: /data/inbox/partner, pattern: "*.csv", every: PT30S, destination: files }
```

- Each drop is looked at every `every`; a file is taken once it has not changed for `settle` (still being
  written otherwise). Hidden files never match `pattern`.
- `claim: none` (default) leaves the file in place — the definition archives it (a `worker-files`
  transfer), as in Automation Studio; `claim: move` renames it into `<path>/claimed/` first, so with
  several engine pods on a shared volume only one wins, and puts it back if the engine refuses it.
- Emits `InboundEvent(destination=files, source=file-drop://<drop>, id=<name>:<size>:<mtime>,
  type=eventconductor.file.arrived, data={drop, name, path, size, modifiedAt, location?})`; receipts make a
  re-emission harmless, and a replaced file (new size/mtime) is a new event. Caveat of `claim: none`:
  receipts are forgotten after `workflow.events.receipts.retention` (7 days), so a file left in the drop
  longer than that starts again — archive it, or use `claim: move`.
- The definition uses an ordinary trigger — nothing new in the core:

```yaml
triggers:
  - id: partner-file
    destination: files
    type: eventconductor.file.arrived
    filter: "data.drop == 'partner-orders'"
    variables: { fileName: "${data.name}" }
```

- Requires `workflow.events.destinations.files` to be declared like any destination (no topic needed in
  embedded mode). Disabled unless drops are configured.

### 3.4 `worker-mail` — Send Email

Module `modules/worker-mail`. One task per configured template, `mail-<template>@1` on topic `mail`
(same pattern as §3.1), sent with Spring Boot's `JavaMailSender` (`spring.mail.*`).

```yaml
workflow:
  mail:
    from: automations@acme.com
    allowed-domains: [acme.com]          # a recipient from a variable can never be an outsider
    templates:
      segment-ready:
        to: "marketing@acme.com, ${owner}"
        subject: "Segment ready: ${vipCount} customers"
        body: "The segment for ${country} has ${vipCount} customers. File attached."
        attach: { location: exports, fileVariable: fileName }   # a worker-files location
```

- `${var}` placeholders over the process variables in addresses, subject and body; in an `html: true`
  body the values are escaped. A missing variable fails non-retryable.
- No line breaks in header values (header injection), `maxRecipients`, attachments bounded by `maxBytes`
  and resolved as bare names inside their location.
- An SMTP outage is retryable (the step's `retries`); an authentication or message rejection is not.
- A template configured without an SMTP server fails the startup.

### 3.5 Docs and example

Guide *"Coming from Automation Studio"* (activity → EC mapping, the table in §1) and an example app:
file drop → import → SQL segment with verify → `CHOICE` on the count → extract → email.

## 4. Tests

Each module: unit tests with H2 / a temp directory / GreenMail, plus one embedded end-to-end test
(`workflow-test` kit) where a definition runs the module's task through the real engine. No existing test
changes; the full build stays green.

## 5. Phases (one PR each)

- [x] **P0 — This plan.**
- [x] **P1 — `worker-sql`** (SQL Query + Verification). Module `modules/worker-sql`; unit tests on H2,
  `SqlJobE2eTest` in `workflow-e2e` (row count drives a branch; a failed verification is final).
- [x] **P2 — `worker-files`** (import CSV, extract CSV, transfer) on local storage. Module
  `modules/worker-files`, reusing worker-sql's datasources (`NamedDataSources`) and typed parameters
  (`SqlParameter`); `FileJobE2eTest` (import then archive; bad rows are final, nothing imported).
- [x] **P3 — `trigger-files`** (File Drop). Module `modules/trigger-files`: a `SchedulerPass` (the test
  kit drives it with its clock); a file is taken once unchanged for `settle`; `claim: none` (receipts
  dedupe, the definition archives it) or `move` (into `claimed/`, one pod wins, put back if the engine
  refuses it). `FileDropE2eTest`.
- [x] **P4 — `worker-mail`.** Module `modules/worker-mail`: one task per template (`mail-<name>@1`),
  Spring Boot's `JavaMailSender`, `allowed-domains`, header-injection guard, HTML values escaped,
  attachments from `worker-files` locations; an SMTP outage is retryable, a rejection is not.
- [x] **P5 — Docs + example.** Guide `doc/.../guides/batch-data-automation.md`; its example runs as
  `AutomationStudioChainE2eTest` (file drop → import → archive → SQL → branch → extract → email).
- [ ] *Later, own modules:* SFTP / S3 `FileLocation` adapters.

## 6. Out of scope (would need the core)

Credential store and OAuth2 (`INTEGRATIONS-PLAN` P2–P3), `TRANSFORM`, per-step `input` blocks on
`ACTION`, `${dataInterval}` on schedules and backfill. Until then: secrets come from configuration /
environment, as `HTTP_CALL`'s do; batch dates are computed in the job's SQL or passed as variables.
