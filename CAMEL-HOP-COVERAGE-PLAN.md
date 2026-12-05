# Plan: covering Apache Camel, MuleSoft and Apache Hop use cases — from the outside of the core

> Status: **IMPLEMENTED (2026-12-04)** — P0–P5 in PRs #728, #730, #731, #732 and the P5 PR — branch `feat/camel-coverage`, one PR per phase (stacked like
> #710–#714). Supersedes the 2026-10-26 draft. Owner's constraints, same as
> `AUTOMATION-STUDIO-COVERAGE-PLAN.md`: **nothing may break** and **the core stays untouched** —
> `workflow-engine`, `shared`, the definition schema and the step types do not change. Everything is a
> new, opt-in module on extension points that already exist. Anything that would need a core change
> (credential store, `TRANSFORM`, a `CAMEL_CALL` step type) is listed in §7 and **not** done.

## 0. Resume here

Progress is tracked by the checkboxes in §5. To pick the work up:

1. `git fetch && git checkout <branch>` — branches: `feat/camel-coverage` (P0+P1), then one per phase,
   each stacked on the previous: `feat/camel-triggers` (P2), `feat/camel-formats` (P3), `feat/camel-rate` (P4),
   `feat/camel-docs` (P5). The first unchecked box in §5 is where to go on.
2. `JAVA_HOME` = JDK 21. Build: `mvn -B -ntp install -DskipTests -Djacoco.skip=true -pl modules/<module> -am`;
   test: `mvn -B -ntp verify -pl modules/<module>`.
3. Each phase is done when: module tests green, its e2e (if any) green, CHANGELOG *Unreleased* line,
   docs page, box ticked here, PR open. Merging is the owner's call unless he says otherwise.
4. Template modules to copy from: `worker-mail` (tasks from configuration), `trigger-files`
   (inbound events through `InboundEventService` + `SchedulerPass`).

## 1. Goal and stance

Cover the **orchestration layer** of these tools and **delegate the heavy lifting**; reimplement none.

- Every EC step is persisted (state, outbox, retries, compensation). That is the value, and a per-step
  cost Camel (in-memory, thousands of msgs/s) and Hop pipelines (millions of rows) do not pay. A
  `forEach` over 10M rows is 10M step executions in the database — never a shape to support.
- **Camel = connectors, EC = process.** Camel runs *inside* EC's workers and triggers, so its 300+
  components become EC tasks and starting sources at once.
- **MuleSoft (Salesforce's iPaaS)** = connectors + DataWeave + API management. The flows are covered by
  the same Camel modules; API management (portal, policies, monetisation) is a different product: out.
- **Hop workflows** = EC's home turf already. **Hop pipelines** = delegated (SQL / files workers exist;
  `worker-hop` only when someone brings Hop pipelines).

## 2. Where things stand

| Need | EventConductor | Status |
|---|---|---|
| Content-based router, splitter/aggregator, request-reply, idempotent consumer, DLQ | `CHOICE`, `forEach`, `FORK`/`JOIN`, `WAIT_FOR_MESSAGE`, `REPLY`, receipts, incidents | core, done |
| HTTP / Kafka / webhooks | `HTTP_CALL`, triggers, `webhook-gateway` | core, done |
| SQL jobs, file import/extract/transfer, file drops, email | `worker-sql`, `worker-files`, `trigger-files`, `worker-mail` | done (#710–#714) |
| **JMS, AMQP, MQTT, SFTP, SOAP, IMAP… outbound** | — | **P1 `worker-camel`** |
| **Same protocols inbound (start / feed processes)** | — | **P2 `trigger-camel`** |
| **XML / CSV payloads** | JSON only | **P3 formats in the Camel modules** |
| **Rate limit per destination** | — | **P4** |
| Hop pipelines, dbt, Spark | — | delegated; `worker-hop` on demand (§6) |

## 3. Design — `worker-camel` (P1, P3, P4)

Module `modules/worker-camel`, opt-in on the classpath. One task per configured endpoint:
`camel-<name>@1` on topic `camel`. Same shape as `worker-sql` / `worker-mail`: the step names the
endpoint; **the URI lives in the worker's configuration, never in a definition** (no injection, secrets
by Spring placeholders, `${SFTP_PASSWORD}`).

```yaml
workflow:
  camel:
    endpoints:
      partner-upload:
        uri: "sftp://files.partner.com/inbox?username=acme&password=${PARTNER_SFTP_PASSWORD}"
        body: invoiceCsv                 # the process variable sent as the body (absent → all variables as JSON)
        headers: { CamelFileName: "invoice-${invoiceId}.csv" }   # templates over process variables
        format: text                     # json (default) | xml | csv | text  (P3)
      price-check:
        uri: "jms:queue:prices?requestTimeout=5000"
        exchange: in-out                 # wait for the reply; in-only (default) fires and forgets
        result: price                    # the variable the reply body lands in
        format: json
        rate: 20/s                       # P4: at most this many sends per second, excess waits
```

```yaml
- id: upload
  type: ACTION
  task: camel-partner-upload@1
  topic: camel
```

- **Camel inside the worker:** one `DefaultCamelContext` per application (no `camel-spring-boot`, so no
  coupling to its Boot line). Components come from the classpath: the application adds `camel-sftp`,
  `camel-jms`… `RouteBuilder` beans of the application are added to the context, so `uri: direct:x`
  runs an application-defined route (Camel's "named route").
- **Failures:** unknown variable, bad payload → `TaskFailure` non-retryable; a Camel/transport
  exception → retryable (the step's `retries`). `in-out` without reply within the timeout → retryable.
- **Output:** `camelMessageId`, and for `in-out` the reply in `result`.
- Startup fails on a bad endpoint name, a URI whose scheme has no component on the classpath, or a
  `format` whose data format is missing.

## 4. Design — `trigger-camel` (P2)

Module `modules/trigger-camel`: each `workflow.camel.triggers.<name>` is a Camel route
`from(uri)` → `InboundEvent` → `InboundEventService.receive` — the single ingest Kafka, REST, MCP and
file drops already use. Definitions react with the existing `triggers:` block; receipts give exactly-once
per `(source = camel://<name>, id)`.

```yaml
workflow:
  camel:
    triggers:
      partner-orders:
        from: "jms:queue:orders"
        destination: orders            # the triggers' destination in the definitions
        type: partner.order.received   # event type (default eventconductor.camel.message)
        id-header: JMSMessageID        # default: Camel's message id
        format: xml                    # body → JSON data before matching (P3)
```

- The message is acknowledged only after `receive` returns (synchronous processor): a failure leaves
  it to Camel's consumer (JMS redelivery, file not moved).
- Default id: Camel's message id, but for the file components (file/ftp/sftp) — whose message id is
  random per poll — `<name>:<length>:<modified>`, as `trigger-files` does (found while testing P2).
- Runs where the engine runs (like `trigger-files`). In a multi-pod deployment a polling consumer
  (file/SFTP/IMAP) runs in every pod; receipts drop the duplicates. A single-active lease is §7.

## 5. Phases (one PR each, stacked on `feat/camel-coverage`)

- [x] **P0 — this plan** (`feat/camel-coverage`).
- [x] **P1 — `worker-camel` outbound**: endpoints → tasks, in-only / in-out, body/headers templates,
      RouteBuilder beans, failure mapping; unit tests on `direct:`/`seda:`/`mock:`; e2e through the
      engine (`workflow-e2e`).
- [x] **P2 — `trigger-camel`**: routes → `InboundEventService`, id/type/destination, ack after
      receive; tests with `seda:` and `file:`; e2e: a message starts a process.
- [x] **P3 — formats**: `json | xml | csv | text` in both modules (`CamelPayloads`, Jackson XML/CSV, XXE off),
      startup check.
- [x] **P4 — rate limit** per endpoint (even spacing in the worker, excess waits up to `timeout`, then fails retryable; per worker instance).
- [x] **P5 — docs**: guide "Coming from Apache Camel or MuleSoft" (EIP → EC mapping, endpoints,
      triggers, what stays out), example, `CHANGELOG`, this plan marked done.

## 6. Hop / data side

Done by #710–#714: `worker-sql` (SQL Query / Verification), `worker-files` (import / extract / transfer
by reference), `trigger-files` (file arrived). Remaining, **on demand only**: `worker-hop` (runs
`hop-run` on an existing pipeline), dbt / Spark job submit with heartbeat and cancellation.

## 7. Out of this plan (need the core or a decision)

1. Credential store, OAuth2 → `INTEGRATIONS-PLAN.md` (core). Until then: Spring placeholders.
2. `TRANSFORM` step / DataWeave-like mapping in definitions (core). Until then: a worker or `direct:` route.
3. `CAMEL_CALL` step type as sugar (schema change): not needed, `ACTION` + `camel-x@1` covers it.
4. Single-active lease for polling triggers in multi-pod deployments.
5. Wire tap, OpenLineage.
