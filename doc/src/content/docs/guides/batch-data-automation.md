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
| `parameters` | Process variables bound as `:name`. `name:type` converts first: `string` (default), `integer`, `number`, `boolean`, `date`, `timestamp` (`2026-07-01T10:00:00Z`, or without the offset for a column that has none), `time`, `binary` (base64). |
| `target` | `{ table, mode: overwrite \| append }` — `overwrite` empties the table first, in the same transaction, one job at a time (see below). |
| `result` | `none` (default), `first` (the first row's columns become variables) or `rows` (a JSON array in `resultVariable`, at most `maxRows`, default 100). |
| `rowCountVariable` | Receives the rows affected (or returned) by the last statement. |
| `verify` | `{ minRows, maxRows }` — outside them, roll back and fail with `VERIFICATION_FAILED`. |
| `queryTimeout` | Per statement, default `PT30M`. |

Bulk data stays in tables: `rows` is for small lookups, and a result larger than `maxRows` fails the step
without reading the rest.

### What each column becomes

| Column | In the process |
|---|---|
| A time with its zone (`timestamptz`, `TIMESTAMP WITH TIME ZONE`) | ISO with its offset, `2026-07-01T10:00Z`. Bind it again as `name:timestamp`. |
| A time without one (`timestamp`, `DATETIME`; also MariaDB's `TIMESTAMP`, in the session's zone) | ISO without offset, `2026-07-01T10:00`. Bind it again as `name:timestamp`. |
| A time of day (`time`) | `09:30`, with its fractions. Bind it again as `name:time`. A MariaDB `TIME` past 24 hours or negative is its text: bind it as a string. |
| Binary (`bytea`, `BLOB`, `RAW`) | Base64. Bind it again as `name:binary`. |
| `json`, `jsonb` | Its JSON, as text. Bind it again with a cast: `cast(:doc as jsonb)`. |
| An array | A list. |
| `CLOB`, XML, and the database's own types (an interval, an `inet`) | Their text. |

The values are read before the job commits. A column that cannot be read, such as a cursor, fails the step
with `UNSUPPORTED_TYPE` and nothing is committed: convert it in the SQL.

A binary value may take up to 1,048,576 characters as base64 (768 KB of content), and the whole result
8,388,608. Over that the step fails with `RESULT_TOO_LARGE` and nothing is committed: leave the document out
of the query, or `extract` it to a file. In a distributed deployment the engine also refuses a text, or a
`rows` array, of more than 1,048,576 characters. The step then fails with `WORKER_REPLY_REJECTED`, when the
job has already committed. The limits are `eventconductor.input.max-value-length` and `max-total-length`,
system properties of the worker and of the engine. PostgreSQL and MariaDB send each value whole, so the
worker needs memory for the largest one even when it is refused.

### Two overwrites of one table

Two `overwrite` jobs for the same table, SQL jobs or imports, run one after the other: the second waits until
the first commits or rolls back, so the table ends with one copy. This includes a task delivered again while
its first run is still at work. The database user needs no more than to delete from the table.

The wait ends when the task is cancelled. It lasts at most the job's `queryTimeout`, or 30 minutes for an
import; then the step fails with `OVERWRITE_TIMEOUT`, which its `retries` cover. If the worker stops
meanwhile, the task is delivered again. In all three cases nothing has been written.

| Database | Who waits |
|---|---|
| PostgreSQL 10 or later, MariaDB, MySQL, SQL Server | Only other `overwrite` jobs. On PostgreSQL in `REPEATABLE READ`, everyone who writes to the table. |
| Oracle | Everyone who writes to the table, until the job ends. |
| Any other, H2 included | Only `overwrite` jobs in the same worker process. Do not run them for one table on several workers at once. |

On a Galera cluster, or behind a proxy that spreads the connections over several MariaDB or MySQL servers,
the wait only covers the jobs that reach the same server. Name the table the same way in every job: on
MariaDB and MySQL, a view and its table are two names.

## File jobs (`worker-files`)

Task `files-<job>@1`, topic `file-jobs`. Files live in named **locations**; a file name always comes from a
process variable and must be a **bare name** — no separators, no `..`, nothing hidden — so a name taken from
an event or a caller can never reach outside its location, nor can a symbolic link in it. Datasources are `worker-sql`'s.

- **`import`** — a CSV (RFC 4180; `.gz` read through gunzip) into `table`, in one transaction. Each value is
  converted to its column's type, read from the table; an empty field is NULL. `header: true` (default)
  maps the first line to columns, with `columns: { "Order Id": id }` for headers that differ; without a
  header, `columns` lists them in order. Rows that do not fit are skipped up to `maxErrors` (default 0);
  one more fails the import with `BAD_ROWS` and nothing is imported. `minRows` / `maxRows` verify.
  The file is read in `charset` (default `UTF-8`); a byte order mark, as Excel writes, says the encoding
  instead and is not imported. Bytes that are not text in that encoding fail the import with `BAD_FILE` and
  the line. A time for a column with a zone may carry its offset (`2026-07-01T10:00:00Z`).
- **`extract`** — `sql` (with `parameters`) streamed into `fileName` (`${var}` placeholders) in `location`,
  optionally `gzip`. Written to a hidden part file and moved into place, so a reader — or a file drop —
  never sees half a file; a failed or rejected extract leaves nothing. The query runs in a transaction,
  committed once the file is in place. Values are written as a SQL job reads them (binary as base64, a time
  with its zone with its offset). A character that `charset` does not have fails the extract with `BAD_FILE`,
  the row and the column.
- **`transfer`** — `move` (default) or `copy` from `location` to `to`. A file of the same name at the
  destination fails with `FILE_EXISTS` unless `replace: true`. A redelivered move whose file is already at
  the destination succeeds, and so does a `copy` whose destination file already has the same content as the
  source. A `move` that finds the same content there removes the source and succeeds. With different content
  both still fail with `FILE_EXISTS`.

## File drops (`trigger-files`)

Runs where the engine runs, from when the application is ready and its definitions are imported. Each drop under `workflow.files.drops` is looked at every `every`; a file is
taken once it has not changed for `settle` (default `PT5S`), oldest first, at most `maxPerPoll` new ones per
look — files the engine already took and that stay in the drop do not count. It reaches
the engine as an event on `destination` (default `files`):

| Attribute | Value |
|---|---|
| `type` | `eventconductor.file.arrived` |
| `source` | `file-drop://<drop>` |
| `id` | `<name>:<size>:<modified millis>` — the same file seen again is a duplicate; a replaced file is new |
| `data` | `{ drop, name, originalName, path, size, modifiedAt, location }` — `name` is its name where it is now and `path` that place; `originalName` is the name it arrived with |

With `claim: none` (default) the file stays in place and the definition moves it (a `transfer` job), as in
Automation Studio. Receipts are kept for `workflow.events.receipts.retention` (7 days): a file left in the
drop longer than that starts again. With `claim: move` the file is renamed into `claimed/` before the event
is sent — with several engine pods on a shared volume only one wins — and put back if the engine refuses it
or its trigger is paused.

- **A claimed file is never replaced.** When one of the same name is still in `claimed/`, the next one gets a name
  of its own there, `orders-20261201095900000.csv` (when it was last modified, UTC). That is
  its `data.name`, the one to give a `worker-files` location on `claimed/`; `data.originalName` and the event's
  `subject` are still `orders.csv`. A `filter` for one exact name goes by `data.originalName`. For the same reason a
  file is not put back over a newer one of its name: it stays in `claimed/` and is handed over from there.
- **A node that dies between the move and the event loses nothing.** While a file is being handed over there is a
  hidden `.….claim` note beside it; any node hands over a file whose note is more than a minute old. If its process
  had started, that is a duplicate. Do not delete those notes.
- **A file the engine refuses** — a template that fails, a key over 255 characters — is an `ERROR` in *Received
  events* and does not hold back the others. It is tried again after `every`, then twice that, and so on up to ten
  minutes, so it starts by itself once the trigger is corrected.

## Email (`worker-mail`)

Task `mail-<template>@1`, topic `mail`, over Spring Boot's mail sender (`spring.mail.*`). `to`, `cc`, `bcc`,
`replyTo`, `subject` and `body` take `${var}` placeholders; with `html: true` the values are HTML-escaped.
`allowed-domains` keeps every recipient — including one from a variable — inside your domains; header
values may not contain line breaks; `attach` adds a file from a `worker-files` location (at most
`maxBytes`, 10 MB by default). An SMTP outage is retried per the step's `retries`; an authentication or
message rejection fails at once with `MAIL_REJECTED`, and so does a sender or a recipient the server refuses with
a permanent error (5xx).

A server that does not answer fails the attempt too: `mail.smtp.connectiontimeout` is 10 seconds and
`mail.smtp.timeout` and `mail.smtp.writetimeout` are 60 (and the same for `smtps`) unless you set them under
`spring.mail.properties`. They are set on the application's mail sender, so they apply to whatever else sends with
it. Give a server that takes longer than a minute to accept a message a longer `mail.smtp.timeout`: a retry after
a timeout may send the message twice.

## Failures

Every module reports a failure retrying cannot fix as **non-retryable** — the step fails at once and the
process takes its failure path (compensation, an incident) instead of spending its retries:

`MISSING_PARAMETER`, `BAD_PARAMETER`, `VERIFICATION_FAILED`, `TOO_MANY_ROWS`, `UNSUPPORTED_TYPE`, `RESULT_TOO_LARGE`, `BAD_ROWS`, `BAD_FILE`,
`BAD_FILE_NAME`, `FILE_NOT_FOUND`, `FILE_EXISTS`, `BAD_RECIPIENT`, `BAD_MESSAGE`, `ATTACHMENT_TOO_LARGE`,
`MAIL_REJECTED`.

A database error, an `overwrite` that waited too long (`OVERWRITE_TIMEOUT`), an unmounted location (`LOCATION_UNAVAILABLE`) or an SMTP outage is retryable. A
misconfigured job — an unknown datasource or location, a bad table name, a missing SQL file — stops the
application at startup rather than failing the first process that runs it. Each module records a timer per
job and outcome: `eventconductor.sql.jobs`, `eventconductor.file.jobs`.

## Not covered

Marketing Cloud specifics (Data Extensions, Filter and Refresh Group activities) are out of scope. SFTP and
S3 locations are planned as separate modules; until then, mount them as directories.
