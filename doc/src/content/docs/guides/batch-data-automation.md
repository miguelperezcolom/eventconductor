---
title: Batch Data Automation (coming from Automation Studio)
description: SQL queries, file imports and extracts, file drops and emails as tasks — Salesforce Automation Studio's activities on EventConductor, with retries, branching and compensation on top.
---

Salesforce Marketing Cloud's **Automation Studio** runs batch data work: *"when the partner's file lands on
the SFTP, import it, build a segment with SQL, check it is not empty, extract it to a file and email it"*.
EventConductor covers the same activities with four **opt-in modules** — add the jar, configure the jobs,
and they are tasks an ordinary `ACTION` step runs. The engine itself does not change.

| Automation Studio | EventConductor | Module |
|---|---|---|
| Schedule starting source | `schedules` (cron) | engine |
| File Drop starting source | `eventconductor.file.arrived` event + a `triggers:` entry | `trigger-files` |
| SQL Query activity | task `sql-<job>@1` | `worker-sql` |
| Verification activity | `verify` on a job, or a branch on its row count | `worker-sql`, `worker-files` |
| Import File / Data Extract / File Transfer | tasks `files-<job>@1` (`import`, `extract`, `transfer`) | `worker-files` |
| Send Email | task `mail-<template>@1` | `worker-mail` |
| Wait | `TIMER` | engine |
| Script activity | any [worker](/guides/workers/) | engine |
| Steps in serial, activities in parallel | steps, `FORK` / `JOIN`, `forEach` | engine |

What you get on top of Automation Studio: a failed activity **retries** with backoff or opens an
**incident** an operator can retry; a verification can **branch** instead of only stopping; definitions are
**files in git**, reviewed and versioned; running instances can be [migrated](/guides/migrating-running-processes/).

## The shape: jobs live in configuration, steps name them

The SQL, the paths and the recipients live in the **deployment's configuration**, never in a definition —
a definition imported from git can only *name* a job. A job's parameters are read from the process
variables by name and always **bound**, never interpolated into SQL or paths.

Each job is a task, so — like any task a definition names — it has a `.task.yaml` **contract** in
`classpath:/tasks/` (or imported, with JPA persistence). The engine refuses a definition that names an
unknown task, and the IDE plugins complete and validate it.

```yaml
# tasks/sql-build-big-orders.task.yaml
id: sql-build-big-orders
version: 1
topic: sql-jobs
input:
  minAmount: { type: number, required: true }
output:
  bigOrders: { type: integer }
```

The modules register their tasks with whichever worker transport is on the classpath: in the engine's own
pod (embedded), or in a separate worker deployment in Kafka mode — the same as `http-call@1`.

## A complete example

A partner drops `orders-*.csv` files. Each one is imported into `partner_orders`, archived, and the orders
of 100 or more are selected into `big_orders`; when there are any, they are exported to a CSV and emailed
to sales.

### Configuration

```yaml
spring:
  mail:
    host: smtp.acme.com

workflow:
  sql:
    datasources:                       # none → the application's DataSource, as "default"
      dwh: { url: jdbc:postgresql://dwh/marketing, username: etl, password: "${DWH_PASSWORD}" }
    jobs:
      build-big-orders:
        datasource: dwh
        sql: |
          insert into big_orders
          select id, customer, amount from partner_orders where amount >= :minAmount
        parameters: [ "minAmount:number" ]
        target: { table: big_orders, mode: overwrite }   # emptied first, same transaction
        rowCountVariable: bigOrders

  files:
    locations:
      inbox:   { path: /data/partner/inbox }
      archive: { path: /data/partner/archive }
      exports: { path: /data/exports }
    drops:
      partner-orders: { path: /data/partner/inbox, pattern: "*.csv", every: PT30S, location: inbox }
    jobs:
      load-partner-orders:
        kind: import
        datasource: dwh
        location: inbox                # the file name comes from the variable fileName
        table: partner_orders
        mode: overwrite
        rowCountVariable: loaded
      archive-partner-orders:
        kind: transfer
        location: inbox
        to: archive
      export-big-orders:
        kind: extract
        datasource: dwh
        location: exports
        sql: select id, customer, amount from big_orders order by amount desc
        fileName: "big-orders-${fileName}"
        outputFileVariable: exportFile
        rowCountVariable: exported

  mail:
    from: automations@acme.com
    allowed-domains: [ acme.com ]
    templates:
      big-orders-ready:
        to: sales@acme.com
        subject: "${bigOrders} big orders in ${fileName}"
        body: "Attached: the big orders of today's partner file."
        attach: { location: exports, fileVariable: exportFile }
```

### Definition

```yaml
id: partner-orders
name: Partner orders, nightly segment
triggers:
  - id: partner-file
    destination: files
    type: eventconductor.file.arrived
    filter: "data.drop == 'partner-orders'"
    businessKey: "partner-${data.name}"
    variables:
      fileName: "${data.name}"
      minAmount: "100"
steps:
  - { id: start,   type: START,  name: A partner file arrived }
  - { id: load,    type: ACTION, name: Import the orders,      task: files-load-partner-orders@1,    preconditionStepId: start }
  - { id: archive, type: ACTION, name: Archive the file,       task: files-archive-partner-orders@1, preconditionStepId: load }
  - { id: segment, type: ACTION, name: Select the big orders,  task: sql-build-big-orders@1,         preconditionStepId: archive, retries: 2 }
  - { id: export,  type: ACTION, name: Export the big orders,  task: files-export-big-orders@1,      preconditionStepId: segment,
      preconditionExpression: "bigOrders > 0" }
  - { id: notify,  type: ACTION, name: Email the export,       task: mail-big-orders-ready@1,        preconditionStepId: export, retries: 3 }
  - { id: end,     type: END,    name: Done,                   preconditionStepId: notify }
```

When the segment is empty, `export` and `notify` are skipped and the process still completes — the
Verification activity as a branch. To **stop** instead, put `verify: { minRows: 1 }` on the SQL job: the
transaction rolls back and the step fails with `VERIFICATION_FAILED`, without spending its retries.

This example runs as a test in the repository: `AutomationStudioChainE2eTest`.

## SQL jobs (`worker-sql`)

Task `sql-<job>@1`, topic `sql-jobs` (`workflow.sql.topic`).

| Key | Meaning |
|---|---|
| `datasource` | A name under `workflow.sql.datasources`; absent means the application's DataSource. |
| `sql` / `file` | The statements (one or more, a `;` at the end of a line separates them), or a resource holding them. All run in **one transaction**. |
| `parameters` | Process variables bound as `:name`. `name:type` converts first: `string` (default), `integer`, `number`, `boolean`, `date`, `timestamp`. |
| `target` | `{ table, mode: overwrite \| append }` — `overwrite` empties the table first, in the same transaction. |
| `result` | `none` (default), `first` (the first row's columns become variables) or `rows` (a JSON array in `resultVariable`, at most `maxRows`, default 100). |
| `rowCountVariable` | Receives the rows affected (or returned) by the last statement. |
| `verify` | `{ minRows, maxRows }` — outside them, roll back and fail with `VERIFICATION_FAILED`. |
| `queryTimeout` | Per statement, default `PT30M`. |

Bulk data stays in tables: `rows` is for small lookups, and a result larger than `maxRows` fails the step.

## File jobs (`worker-files`)

Task `files-<job>@1`, topic `file-jobs`. Files live in named **locations**; a file name always comes from a
process variable and must be a **bare name** — no separators, no `..`, nothing hidden — so a name taken from
an event or a caller can never reach outside its location. Datasources are `worker-sql`'s.

- **`import`** — a CSV (RFC 4180; `.gz` read through gunzip) into `table`, in one transaction. Each value is
  converted to its column's type, read from the table; an empty field is NULL. `header: true` (default)
  maps the first line to columns, with `columns: { "Order Id": id }` for headers that differ; without a
  header, `columns` lists them in order. Rows that do not fit are skipped up to `maxErrors` (default 0);
  one more fails the import with `BAD_ROWS` and nothing is imported. `minRows` / `maxRows` verify.
- **`extract`** — `sql` (with `parameters`) streamed into `fileName` (`${var}` placeholders) in `location`,
  optionally `gzip`. Written to a hidden part file and moved into place, so a reader — or a file drop —
  never sees half a file; a failed or rejected extract leaves nothing.
- **`transfer`** — `move` (default) or `copy` from `location` to `to`. A file of the same name at the
  destination fails with `FILE_EXISTS` unless `replace: true`. A redelivered move whose file is already at
  the destination succeeds, and so does a `copy` whose destination file already has the same content as the
  source; with different content it still fails with `FILE_EXISTS`.

## File drops (`trigger-files`)

Runs where the engine runs. Each drop under `workflow.files.drops` is looked at every `every`; a file is
taken once it has not changed for `settle` (default `PT5S`), oldest first, at most `maxPerPoll`. It reaches
the engine as an event on `destination` (default `files`):

| Attribute | Value |
|---|---|
| `type` | `eventconductor.file.arrived` |
| `source` | `file-drop://<drop>` |
| `id` | `<name>:<size>:<modified millis>` — the same file seen again is a duplicate; a replaced file is new |
| `data` | `{ drop, name, path, size, modifiedAt, location }` |

With `claim: none` (default) the file stays in place and the definition moves it (a `transfer` job), as in
Automation Studio. Receipts are kept for `workflow.events.receipts.retention` (7 days): a file left in the
drop longer than that starts again. With `claim: move` the file is renamed into `claimed/` before the event
is sent — with several engine pods on a shared volume only one wins — and put back if the engine refuses it.

## Email (`worker-mail`)

Task `mail-<template>@1`, topic `mail`, over Spring Boot's mail sender (`spring.mail.*`). `to`, `cc`, `bcc`,
`replyTo`, `subject` and `body` take `${var}` placeholders; with `html: true` the values are HTML-escaped.
`allowed-domains` keeps every recipient — including one from a variable — inside your domains; header
values may not contain line breaks; `attach` adds a file from a `worker-files` location (at most
`maxBytes`, 10 MB by default). An SMTP outage is retried per the step's `retries`; an authentication or
message rejection fails at once with `MAIL_REJECTED`.

## Failures

Every module reports a failure retrying cannot fix as **non-retryable** — the step fails at once and the
process takes its failure path (compensation, an incident) instead of spending its retries:

`MISSING_PARAMETER`, `BAD_PARAMETER`, `VERIFICATION_FAILED`, `TOO_MANY_ROWS`, `BAD_ROWS`, `BAD_FILE`,
`BAD_FILE_NAME`, `FILE_NOT_FOUND`, `FILE_EXISTS`, `BAD_RECIPIENT`, `BAD_MESSAGE`, `ATTACHMENT_TOO_LARGE`,
`MAIL_REJECTED`.

A database error, an unmounted location (`LOCATION_UNAVAILABLE`) or an SMTP outage is retryable. A
misconfigured job — an unknown datasource or location, a bad table name, a missing SQL file — stops the
application at startup rather than failing the first process that runs it. Each module records a timer per
job and outcome: `eventconductor.sql.jobs`, `eventconductor.file.jobs`.

## Not covered

Marketing Cloud specifics (Data Extensions, Filter and Refresh Group activities) are out of scope. SFTP and
S3 locations are planned as separate modules; until then, mount them as directories.
