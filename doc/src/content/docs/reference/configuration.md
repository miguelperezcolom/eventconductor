---
title: Configuration Reference
description: Complete reference for all EventConductor configuration properties.
---

## Core properties

| Property | Values | Default | Description |
|---|---|---|---|
| `workflow.mode` | `kafka` \| `embedded` | `embedded` | Event dispatch mode |
| `workflow.test-runs.enabled` | boolean | `false` | Enable manual IDE test runs from embedded definitions at `POST /workflow/api/test-runs`. Calls real workers; use a test environment. Does not publish definitions or register triggers/schedules. Each run executes under a private definition id (`vscode-<id>-<runId>`), so it never mixes with a published definition's instances, analytics or migrations. Normal REST and flow authorization still apply |
| `workflow.try.enabled` | boolean | `false` | Enable *try a step* at `POST /workflow/api/try/step`: render one step of a definition the caller sends against sample variables, or execute an `HTTP_CALL`, `LLM_CALL`, `TRANSFORM` or `RULE` step through its handler, outside any process; and `POST /workflow/api/try/poll` for a polling trigger's call. Development and test engines only. See [Trying a Step](/guides/trying-a-step/) |
| `workflow.try.required-roles` | list | `${workflow.security.operations.required-roles}` | Roles a caller must hold to try a step. None configured refuses every try with 403; an `X-Api-Key` alone identifies no caller and is refused |
| `workflow.try.allow-unidentified` | boolean | `false` | Let callers with no identity try steps — for a local engine without login only (the `dev-app`) |
| `workflow.try.rate-limit-per-minute` | integer | `30` | Tries per caller per minute, per engine instance; `0` means no limit. Over it: 429 with `Retry-After` |
| `workflow.test-runs.allow-unidentified` | boolean | `false` | Let a caller with **no identity at all** start test runs, without `workflow.test-runs.required-roles`: for a local engine without login bound to `127.0.0.1` (the dev engine's `local` profile, which the IDE plugins start), never for an engine reachable on a network. An identified caller still needs the role. The engine logs a warning at startup when it is on |
| `workflow.test-runs.required-roles` | list | `${workflow.security.operations.required-roles}` | Roles a caller must hold to start a test run, enforced even when flow authorization is off. With no role configured here or in the fallback, every test run is refused with 403. An engine that authenticates only with `X-Api-Key` has no caller and therefore no roles, so it refuses every test run: configure an identity provider (for example JWT) whose callers carry the role. Metrics tag every test run with the single `workflowDefinitionId` value `vscode-test-run`, so runs never open series of their own |
| `workflow.deployment.enabled` | boolean | `false` | Enable the definitions deployment API: `PUT /workflow/api/definitions/{id}` (publish a definition from its YAML/JSON, validated and versioned as an import) and `DELETE` (archive a deployed one). Off: 404. See [Deploying Definitions over HTTP](/guides/deploying-definitions/) |
| `workflow.deployment.api-keys.<name>` | string | — | A deployment API key, sent as `X-Api-Key`; `<name>` is who deployed in the audit log. The key itself or `{sha256}<hex>` of it. Only deploys and archives: not the engine API key |
| `workflow.deployment.required-roles` | list | — | Roles an authenticated caller (HTTP Basic, OAuth2) must all hold to deploy. With neither roles nor scopes configured, only API keys can deploy |
| `workflow.deployment.required-scopes` | list | — | Scopes an OAuth2 caller must all hold to deploy, e.g. `eventconductor.deploy` |
| `workflow.deployment.allow-unidentified` | boolean | `false` | Let a caller with no identity deploy: only for the IDE's local engine on `127.0.0.1` (the dev engine's `local` profile), never one reachable on a network |
| `workflow.persistence` | `jpa` \| `memory` \| `mongo` | `memory` | Workflow state persistence mode (`mongo`: embedded mode only, see *MongoDB*) |
| `workflow.projection.enabled` | `true` \| `false` | `false` | Turn on the [process-index read model](/guides/process-index/): emit `ProcessStatusChanged` from `ProcessRepository.save` and run the projector that maintains the `process_index` table. Off = no prior-status read, no event, no projector bean; the write path is unchanged |
| `workflow.projection.mode` | `embedded` \| `remote` | `embedded` | Where the read model is maintained. `embedded`: in-process, in the engine's own database — unchanged. `remote`: the outbox relay diverts `ProcessStatusChanged` to the shared `process-index` topic, the in-process projector is not created, and a [standalone projector](/guides/process-index/#running-a-standalone-projector) maintains one fleet-wide index in a read database |
| `workflow.projection.datasource.url` / `.username` / `.password` / `.pool-size` | | — / — / — / `4` | The read database, in `remote` mode. Opened **read-only**: there the projector is the index's only writer |
| `forms.tasks.admin-roles` | role names | `task-admin` | The roles that make a caller a **task admin**: they see, claim and reassign every human task whoever it names (the form's `requiredRoles`/`requiredScopes` still apply). A caller's groups are their roles — the same `workflow.security.claims.roles` the engine reads (add an identity provider's `groups` claim there). See [Human tasks: assignment and escalation](/guides/human-tasks-assignment-and-escalation/) |
| `forms.persistence` | `jpa` \| `mongo` \| `memory` | `memory` | Forms state persistence mode. Read only by the forms engine — `workflow.persistence` does not cover it, so an app that embeds both engines has to set both. The standalone forms app overrides the default to `jpa` (`FORMS_PERSISTENCE`) |
| `workflow.time.zone` | IANA zone | JVM zone | The zone in which a date without one is read — an `untilVariable` holding `2026-08-01`, a moment (`until` / `deadline`) that names no `zone`. It is not the zone the engine stores its moments in: that is the JVM's, best left at UTC (see [The server's time zone](/guides/scheduling-and-deadlines/#the-servers-time-zone)) |
| `workflow.timeout-scan-interval-ms` | ms | `10000` | How often the scheduler looks for expired step timeouts and due `TIMER` steps. The lookup is an indexed query on the step's materialised deadline, so its cost tracks the work that is due — normally none — and not how many steps are waiting; lowering it tightens firing latency without a scan penalty |
| `workflow.retry.backoff-base-ms` | ms | `1000` | Auto-retry backoff for the first retry. A failed step with retries left is parked in `AWAITING_RETRY` and re-dispatched only after this delay, so a worker that fails fast is never hammered in a tight loop |
| `workflow.retry.backoff-multiplier` | double | `2.0` | Exponential growth factor applied per attempt: the *n*-th retry waits `base × multiplier^(n-1)`, capped at `backoff-max-ms`. `1.0` = fixed delay |
| `workflow.retry.backoff-max-ms` | ms | `60000` | Upper bound on the backoff delay, however many attempts have failed |
| `workflow.retry.backoff-jitter` | double (0–1) | `0.2` | Randomises each delay by ±this fraction, so a fleet of steps that failed together (a downstream outage) do not all retry on the same tick. `0.0` disables jitter |
| `workflow.cron-scan-interval-ms` | ms | `10000` | How often the scheduler checks the schedules (`cronExpression`, `schedules`, `cron.yaml`) of ACTIVE definitions |
| `workflow.schedulers.background` | boolean | `true` | Whether the engine's schedulers (deadline scan, cron starts, retention purges, lock-lease reaper, stalled reports, analytics rollup) run their own background loops. `false` leaves them to be driven pass by pass — what the [workflow test kit](/guides/testing-workflows/) does to skip time; not for production |
| `workflow.cron-enabled` | `true` \| `false` | `true` | Master switch for cron-scheduled process starts |
| `workflow.outbox-poll-interval-ms` | ms | `500` | How long a relay waits before looking again **when nothing woke it**. A pod raises a signal after committing an outbox row of its own, so this is the fallback for rows written by other pods — a crashed pod's undelivered work, mostly — and no longer the latency every step pays. Before the signal it set per-transition latency directly: 500 ms here meant ~500 ms per transition |
| `workflow.outbox.relay-enabled` | `true` \| `false` | `true` | Enables the outbox relay (set to `false` to disable event relaying entirely) |
| `workflow.consumer.process-parallelism` | int | `1` | How many of a poll batch's per-process groups a pod may commit at once. `1` (the default, the original behaviour) commits them one after another on the consumer thread, so a pod's own parallelism is its partition count; above 1 hands the batch's *independent* processes to a small pool, letting a pod work more processes than it owns partitions. Only ever parallel **across distinct processes** — a single process's events share a partition and stay in one ordered group drained by one thread — so ordering and single-writer are unchanged. Each concurrent process commits in its own transaction, and takes a second connection for a moment when it keeps a message for a step that is not waiting yet, so keep this **below** `DB_POOL_SIZE`: at the same value, all of them may wait for a connection that none of them gives back. A modest, situational lever (see [Performance](/guides/performance/)): it helps when a pod owns few partitions relative to the work per batch. Pass as a JVM `-D`; the dashed name does not survive env-var relaxed binding |
| `workflow.process-lock-timeout-seconds` | s | `10` | How long to wait for exclusive access to a process before giving up. Exclusivity is a row lock on the process, so this is a statement timeout on the wait, not a spin: the caller queues in the database and is woken in turn |
| `workflow.outbox.batch-size` | int | `100` | How many messages a relay claims per batch. In `kafka` mode the claim holds a row lock on each until the batch is published, so this also bounds how long one pod can keep another from those rows; raising it trades that for fewer round trips |
| `workflow.outbox.relay-concurrency` | int | `0` | How many partition keys the relay publishes at once. `0` is one per key in the batch — bounded by `batch-size`, which is the most a pass can claim. `1` sends inline on the relay thread; any other value is a ceiling. **Sends are on virtual threads**, so a key waiting for its ack costs nothing to have in flight; the number of keys in flight is what lets the Kafka producer build a batched request out of the pass instead of amortising one round trip across a handful of records. Within a key sends stay strictly sequential, so per-process ordering does not depend on this |
| `workflow.outbox.retention` | duration (`24h`, `7d`, `P7D`) | — (off) | How long a **sent** outbox row is kept before it is deleted. Unset means nothing is ever deleted, which is the historical behaviour: every transition of every process leaves its events in that table for good — order of 25 rows per process instance, so millions of processes leave hundreds of millions of rows that autovacuum keeps rewriting and every index scan pays for. `Pending` and `Error` rows are never touched at any setting: one is undelivered work, the other is a parked message waiting for a human |
| `workflow.outbox.purge-batch-size` | int | `1000` | Rows deleted per statement. Bounded so the delete never holds a lock long enough to matter to the relays sharing that database |
| `workflow.outbox.purge-interval` | ISO-8601 duration | `PT1M` | How often a purge pass runs |
| `workflow.outbox.purge-max-batches-per-pass` | int | `20` | Batches one pass may delete. Caps how much a pod that has been down while the table grew can do in one go, so catching up happens over several passes instead of one sweep competing with the engine |
| `workflow.metrics.gauge-ttl` | duration | `PT30S` | How long the counting gauges (`eventconductor.process.running`, `eventconductor.outbox.pending`, `eventconductor.outbox.waiting.for.key` and its age) may reuse their last value. They answer with a `count(*)` against the engine's own database, and counting running processes walks one index entry per running process — the very number being reported — so without this the cost of observing the system grows with the system, once per pod per scrape. `PT0S` restores a query on every scrape |
| `workflow.message-api.api-key` | string | — | API key required in the `X-Api-Key` header of the engine's REST API (`/workflow/api/**`: processes, messages, events, triggers, schedules, sync invocations). See [HTTP security](#http-security) for what happens when it is blank |
| `workflow.message-api.allow-anonymous` | boolean | `false` | Accept requests without credentials when no `api-key` is set and no Spring Security filter chain protects the application — for the REST API (since 2.27.0), for the admin UI, MCP and rule-read endpoints (since 2.28.0; see [HTTP security](#http-security)), and for unsigned git-import webhooks with no `webhook-secret` (since 2.28.0). Turn it on only for an isolated or development deployment |
| `workflow.rest.max-body-bytes` | bytes | `16777216` (16 MiB) | Request bodies larger than this are cut off unread on `/workflow/api/*` and the git webhooks (`/workflow/webhooks/*`, `/forms/webhooks/*`, `/rules/webhooks/*` — also in the standalone forms and rules apps). Far above the engine's own input limits on purpose: those answer with a message naming the field; this only stops a body too large to read |
| `workflow.security.flow-authorization.enabled` | boolean | `false` | Enforce definitions' `requiredScopes` / `requiredRoles` against the caller (fail closed: a caller nobody identified holds nothing). Also checked when someone creates or edits a schedule or event trigger, or runs a schedule now, and when a caller reads or commands one of the definition's processes — on the [processes REST API](/reference/processes-rest-api/#security), through the MCP tools, a synchronous invocation, an update, an incident or a batch |
| `workflow.security.namespaces.enabled` | boolean | `false` | Namespace isolation: a caller sees only the global definitions and those in the namespaces a role or scope `namespace:<name>` grants it (`namespace:*` for all), with their processes and human tasks; anything else is missing from listings and refused when read or operated on, at every door (processes, synchronous invocations, updates, schedules, triggers, incidents, batches, analytics, MCP tools); a message completes only waits in a namespace its sender is granted. Read by the forms engine too. Off, `namespace` is a filter only. See [Namespaces](/guides/namespaces/) |
| `workflow.security.operations.required-roles` | csv | — | Roles a caller must all hold for the [manual operations](/guides/operating-running-processes/#authorization) (set variables, complete a step, retry from a step, retry an incident) at every door, whether or not flow authorization is on. Empty: they are gated like the other commands |
| `workflow.incidents.scan-limit` | int | `10000` | [Incidents](/guides/operating-running-processes/#incidents): how many failed steps the grouping reads (most recent first). A group retry is a batch operation — paced by `workflow.batch-operations.*` (`workflow.incidents.retry.max-steps` and `.sync-limit` are no longer read) |
| `workflow.incidents.gauge-interval-ms` | ms | `60000` | How often the processes stopped on an incident are counted for the `eventconductor.incidents.open` gauge (one grouped count per pass); `0` turns it off |
| `workflow.api.openapi.enabled` | boolean | `false` | With springdoc on the classpath, serve the OpenAPI description of `/workflow/api/**` as the `eventconductor` group (`/v3/api-docs/eventconductor`). See [Processes REST API — OpenAPI](/reference/processes-rest-api/#openapi) |
| `workflow.security.cross-site-guard.enabled` | boolean | `false` (`true` when `workflow.message-api.allow-anonymous=true`) | Refuse state-changing requests to the engine's own API (`/workflow/api/**`, `/workflow/internal/**`, `/forms/api/**`, `/rules/api/**`) that a browser sends on behalf of another site (`Sec-Fetch-Site`, else `Origin`). For an application that embeds the engine, authenticates browsers itself (session cookie, HTTP Basic) and turns CSRF tokens off for those paths. Machine clients send neither header and are not affected. See [Security defaults](/guides/security-defaults/#requests-a-browser-sends-for-another-site) |
| `workflow.security.cross-site-guard.trusted-origins` | csv | — | Origins (`https://ops.example.com`) whose pages may still call the engine's API from a browser. `mateu.cors.allowed-origins` is trusted too |
| `eventconductor.security.trusted-origins` (env `SECURITY_TRUSTED_ORIGINS`) | csv | — | The standalone apps: origins whose pages may call their API from a browser; requests a browser sends for any other site are refused (403). `mateu.cors.allowed-origins` is trusted too. Helm: `<component>.security.trustedOrigins` |
| `workflow.security.trust-forwarded-token` | boolean | `false` | Read the caller's identity from a bearer token this application did **not** verify. Only behind something that did (a gateway, a mesh) — on its own it believes whatever the caller typed. The application's own Spring Security authentication is always preferred. It also decides who is signed in on the forms task pages (claim, release, complete) |
| `workflow.security.claims.subject` / `.scopes` / `.roles` | csv | `preferred_username,sub` / `scope,scp` / `realm_access.roles,roles` | The token claims a forwarded token's caller id, scopes and roles are read from (first match wins; dotted names reach into nested objects) |
| `workflow.security.context.claims` | csv | — (none) | The caller's claims kept on a process's initiator, beyond its subject, roles and scopes, and sent to its workers (`TaskContext.initiator()`). The others are dropped when the caller is identified. Top-level string, number and boolean claims of a token or OIDC login. See [Security defaults](/guides/security-defaults/#who-a-process-runs-for-the-initiator) |
| `workflow.security.jwt.issuer-uri` | url | — | The identity provider whose bearer tokens the engine verifies itself on `/workflow/api/**` and MCP: keys from its OpenID configuration, `iss` must match. An invalid token is 401. See [Security defaults](/guides/security-defaults/#http-the-engine-verifies-the-bearer-token-itself) |
| `workflow.security.jwt.jwk-set-uri` | url | — | The provider's keys directly, instead of discovering them from `issuer-uri` |
| `workflow.security.jwt.audiences` | csv | — (any) | The audiences a token must name one of |
| `workflow.security.jwt.clock-skew` | duration | `60s` | Leeway on `exp` and `nbf` |
| `workflow.security.signing.enabled` | boolean | `false` | Sign every message this application sends the engine's command topics (`ec-auth` header). See [Security defaults](/guides/security-defaults/#kafka-producer-signed-messages) |
| `workflow.security.signing.issuer` | string | `spring.application.name` | The producer name this application signs as (its registration on the engine) |
| `workflow.security.signing.audience` | string | `eventconductor` | The engine's inbound audience |
| `workflow.security.signing.ttl` | duration | `10m` | How long an envelope is valid: the longest a message may wait in its topic — and the time a captured record could be replayed to another engine replica, so no longer than needed |
| `workflow.security.signing.keys.<kid>` | PEM | — (a key generated at start) | PKCS#8 private keys (EC P-256 → ES256, RSA → RS256); the first signs, all are published at `/workflow/.well-known/jwks.json`. Every engine pod needs the same keys |
| `workflow.security.signing.assert-users` | boolean | `false` (the engine: always) | Assert a creation request's caller as the end user (`ec_user`): only for an application that authenticated the caller itself and that the engine trusts to assert users |
| `workflow.security.inbound.mode` | `off`/`warn`/`enforce` | `off` | The envelope check on every command topic (`upstream`, `upstream-<shard>`, `messages`). `enforce` parks what fails on the dead-letter topic with the reason |
| `workflow.security.inbound.topics.<topic>.mode` | `off`/`warn`/`enforce` | the global mode | A topic's own mode |
| `workflow.security.inbound.audience` | string | `eventconductor` | The `aud` an envelope must carry |
| `workflow.security.inbound.producers.<name>.jwks-uri` | url | — | Where producer `<name>` publishes its keys |
| `workflow.security.inbound.producers.<name>.public-keys.<kid>` | PEM | — | Or its public keys directly (SubjectPublicKeyInfo) |
| `workflow.security.inbound.producers.<name>.trusted-to-assert-users` | boolean | `false` | Whether its envelopes may name the end user (`ec_user`); otherwise its messages run as `service` `producer:<name>` and an asserted user is refused |
| `workflow.security.inbound.user-token-grace` | duration | `15m` | How long past its expiry an end user's token carried in a message is accepted |
| `workflow.security.inbound.clock-skew` | duration | `30s` | Leeway on an envelope's `exp`. An envelope's `jti` is remembered until `exp` plus this, **in the memory of the engine process that verified it** (up to 100 000 of them): replicas do not share it and a restart forgets it, so "once" holds per process — see [Security defaults](/guides/security-defaults/#kafka-producer-signed-messages) |
| `workflow.security.task-assertions.enabled` | boolean | `true` | Sign every task the engine dispatches (`assertion`), on every transport, for its worker to verify. See [Workers › Is this task real?](/guides/workers/#is-this-task-real) |
| `workflow.security.task-assertions.ttl` | duration | `24h` | How long a task's assertion is valid: the longest a task may wait for its worker (HTTP and gRPC tasks are signed again at the lease) |
| `eventconductor.worker.task-assertions.mode` | `off`/`warn`/`enforce` | `off` | Worker side: check every task's assertion before the handler runs; `enforce` fails a task that does not verify with `[non-retryable] TASK_ASSERTION_INVALID` |
| `eventconductor.worker.task-assertions.jwks-uri` | url | the remote worker's engine; the engine's own keys when embedded | The engine's keys (`<engine>/workflow/.well-known/jwks.json`) |
| `eventconductor.worker.task-assertions.issuer` | string | — (any) | The engine name an assertion must carry |
| `eventconductor.worker.task-assertions.audiences` | csv | — (any) | The topics this worker accepts assertions for |
| `workflow.security.initiator-tokens.enabled` | boolean | `false` | Send a user initiator's signed statement (`initiatorToken`) with every task, for workers that exchange tokens directly. See [Security defaults](/guides/security-defaults/#tokens-on-behalf-of-the-initiator-token-exchange) |
| `workflow.security.initiator-tokens.audience` | string | — | Its `aud`: the identity provider that exchanges it (Keycloak: the realm's issuer URL) |
| `workflow.security.initiator-tokens.ttl` | duration | `15m` | How long it is valid (HTTP and gRPC tasks get a fresh one at the lease) |
| `workflow.security.token-exchange.token-uri` | url | — | The engine's own RFC 8693 exchange, for workers in `engine` mode and those embedded in it |
| `workflow.security.token-exchange.client-id`, `.client-secret` | string | — | The engine's client at the identity provider (the actor) |
| `workflow.security.token-exchange.allowed-audiences` | csv | — (none) | The audiences the engine may obtain tokens for |
| `eventconductor.worker.token-exchange.mode` | `none`/`direct`/`engine` | `none` | How `TaskContext.tokenFor` (and `HTTP_CALL` `on-behalf-of`) gets tokens |
| `eventconductor.worker.token-exchange.token-uri`, `.client-id`, `.client-secret` | | — | `direct`: the identity provider's token endpoint and this worker's client |
| `eventconductor.worker.token-exchange.engine-url`, `.api-key` | | a remote worker's own | `engine`: where to ask |
| `workflow.stalled-step-after-ms` / `workflow.stalled-step-scan-interval-ms` | ms | `900000` / `60000` | How long a live ACTION/RULE step with no deadline may wait before `eventconductor.steps.stalled` counts it, and how often that is checked |
| `workflow.stalled-process-after-ms` / `workflow.stalled-process-scan-interval-ms` | ms | `1800000` / `300000` | How long a RUNNING process with no step left to run may sit before it is logged (WARN, with up to 20 ids) and counted by `eventconductor.processes.stalled`, and how often that is checked |
| `workflow.analytics.rollup` | boolean | `false` | `jpa` persistence: keep the analytics read model (daily rollup tables) current in the background instead of computing reports from the raw tables. Each finished process and step is counted once, even across retries and restarts |
| `workflow.analytics.rollup-interval-ms` | ms | `15000` | How often the rollup folds new facts |
| `workflow.analytics.rollup-batch-size` | int | `1000` | Rows read per batch |
| `workflow.analytics.rollup-max-batches-per-cycle` | int | `200` | Batches per stream per cycle — bounds a first-run backfill, which then catches up over several cycles |
| `workflow.analytics.rollup-ceiling-seconds` | s | `2` | Rows newer than this are left for the next cycle, so a commit in flight at the boundary is not missed |
| `workflow.analytics.rollup-lookback-seconds` | s | `120` | How far behind its cursor each cycle looks again for finishes never counted — committed after the cursor passed them (a long transaction, a pod whose clock is behind). Folded once: the counted-facts ledger keeps out what is already in. Must outlast the longest transaction that finishes a process plus a cycle; `0` turns it off |
| `workflow.embedded.worker-threads` | int | `0` | Embedded mode only. `0` runs the worker on the thread that dispatched the task — which under `jpa` persistence is the single outbox relay thread, the one advancing **every** process in the JVM, so a worker that blocks stops all of them. Above zero the task is handed to a pool of that many threads and the dispatching thread is freed. See the note below before turning it on |
| `workflow.embedded.worker-queue-capacity` | int | `1000` | How many tasks may wait for a worker thread. A full queue rejects, and the rejection is retryable: the outbox holds the message and offers it again |
| `workflow.embedded.worker-shutdown-grace-ms` | ms | `10000` | How long a stopping engine waits for the embedded tasks in progress before it abandons them (they are then run again by the next node). With `worker-threads=0` they run on the engine's own background threads, which share this time among them; with a pool, the pool has the same time after that. Nothing in progress, no wait. Keep the sum under your platform's own limit (30 s by default in Kubernetes) |
| `workflow.dynamic.max-steps-per-process` | int | `500` | Runaway guard for [dynamic workflows](/guides/dynamic-workflows/): the most step executions any one process may ever hold, runtime injections included. An injection that would push a process past this cap is rejected and its `DYNAMIC` step fails. A definition's own `maxSteps` overrides this when it declares one (`> 0`); this is the fallback for every definition that does not |
| `workflow.foreach.max-items` | int | `1000` | Runaway guard for [forEach](/guides/loops-and-multi-instance/#foreach--once-per-item): the longest list one forEach step may run over. A longer one fails the step when it starts |
| `workflow.loops.max-iterations` | int | `1000` | Runaway guard for [repeat and loopBack](/guides/loops-and-multi-instance/#caps): the most runs any loop may make, whatever its `maxIterations` says. Going past it fails the step |
| `rules.persistence` | `jpa` \| `mongo` \| `memory` | `memory` | Rule catalog persistence mode |
| `rules.source` | `local` \| `classpath` \| `rest` \| `grpc` | `local` | Where the rule runtime reads rules from |
| `rules.catalog.url` | URL | — | Catalog base URL for `rules.source=rest` |
| `rules.catalog.username`<br/>`rules.catalog.password` | string | — | User and password (HTTP Basic) for `rules.source=rest`, when the catalog asks for them |
| `rules.catalog.token` | string | — | Bearer token for `rules.source=rest`, instead of a user and password |
| `rules.catalog.grpc-target` | `host:port` | — | Catalog gRPC target for `rules.source=grpc` |
| `rules.cache.ttl` | ISO-8601 duration | `PT5M` | Remote rule cache TTL (`PT0S` = never expires) |
| `rules.kafka-refresh` | `true` \| `false` | `false` | Refresh the rule cache from `RulePublished`/`RuleDeleted` events |
| `rules.grpc.enabled` | `true` \| `false` | `false` | Start the catalog's gRPC read API. Plaintext and unauthenticated: anyone reaching the port reads every rule — enable it only behind mTLS (service mesh) and a network policy |
| `rules.grpc.port` | port | `9090` | Catalog gRPC port |

### Where an embedded worker runs

By default the engine calls your `EmbeddedTaskExecutor` on the thread that dispatched the task and
waits for it to return. With `workflow.persistence=jpa` that thread is `embedded-outbox-relay`,
the single thread that drains the outbox and therefore the only one advancing every process in the
JVM. A worker that blocks there — an HTTP call to a service that accepts the connection and never
answers — stops the engine: no step-over runs, and processes created afterwards sit with every
step in `CREATED`, which reads as "waiting for its preconditions" and looks nothing like the
problem it is.

A worker that answers before it returns moves its process on from inside that answer, and the next
step is dispatched there. That step's worker does not run on top of the first: it runs once the
first has returned, on the same thread, so a synchronous flow of any length — a long chain, a
sequential forEach, a `repeat` with many passes — uses the stack of one step. A worker therefore
sees its own call return before the next step's worker starts.

`workflow.embedded.worker-threads > 0` hands the task to a pool instead. Three things change:

- **Delivery stops meaning completion.** Inline, the outbox row is marked `Sent` only once the
  worker returned, so a crash mid-task redelivers it. Through a pool, `Sent` means handed off —
  what it already means in `kafka` mode. A task lost to a crash after the handoff is recovered by
  the step's own `timeout`, so give ACTION steps one (or set `workflow.default-step-timeout-ms`)
  before enabling this.
- **Redelivery stops retrying the worker.** Inline, a retryable failure propagates and the relay
  re-dispatches next cycle. Off-thread the step is failed instead, and the ordinary retry and
  compensation pipeline takes over.
- **Tasks of one process can overlap.** Reporting is still serialised by the process lock, but a
  worker can no longer assume it is called one at a time.

Either way, an exception that escapes a worker now fails its step. Reporting `ERROR` through
`UpdateStepExecutionUseCase` is still the contract — a throw carries no variables and no message
of your choosing — but a step whose worker threw is no longer left waiting for a reply that is
never coming.

## Git import (`workflow.git-import.*`)

Clones Git repositories at startup and imports workflow definition files (`*.ec.yaml` recommended; also `.ec`, `.json`, `.yaml`, `.yml`). `.ec` is EventConductor's own extension — its content may be JSON or YAML (detected automatically). Works with either `workflow.persistence`: with `memory` the definitions are held in the heap and imported again at every start; with `jpa` they are stored (with version history), and what each source imported is remembered across restarts so a definition removed from the repository is archived.

| Property | Default | Description |
|---|---|---|
| `workflow.git-import.repositories[].url` | — | Git clone URL (HTTPS or SSH) |
| `workflow.git-import.repositories[].branch` | `main` | Branch to check out |
| `workflow.git-import.repositories[].directory` | — | Subdirectory to scan for definitions (relative to the repo root). Leave blank to scan the whole repository. |
| `workflow.git-import.repositories[].username` | — | Username for HTTPS authentication |
| `workflow.git-import.repositories[].password` | — | Password or personal access token |
| `workflow.git-import.webhook-secret` | — | HMAC-SHA256 secret for verifying GitHub webhook payloads (`X-Hub-Signature-256`). Without it (since 2.28.0) an unsigned webhook is refused with `401` while repositories are configured, unless Spring Security protects the application or `workflow.message-api.allow-anonymous=true`. |

The webhook endpoint is `POST /workflow/webhooks/{provider}` (`github`/`gitlab`/`bitbucket`/`generic`); it reloads only the pushed repository/branch and archives definitions removed from the repo. See [Workflow Definitions — Importing from Git](/guides/workflow-definitions/#importing-from-git) for setup instructions.

## Git import — Forms engine (`forms.git-import.*`)

Clones Git repositories at startup and imports form definition files (`.json`, `.yaml`, `.yml`). Provided by the `forms-engine` module.

| Property | Default | Description |
|---|---|---|
| `forms.git-import.repositories[].url` | — | Git clone URL (HTTPS or SSH) |
| `forms.git-import.repositories[].branch` | `main` | Branch to check out |
| `forms.git-import.repositories[].username` | — | Username for HTTPS authentication |
| `forms.git-import.repositories[].password` | — | Password or personal access token |
| `forms.git-import.webhook-secret` | — | HMAC-SHA256 secret for verifying GitHub webhook payloads (`X-Hub-Signature-256`). Without it (since 2.28.0) an unsigned webhook is refused with `401` while repositories are configured, unless Spring Security protects the application or `workflow.message-api.allow-anonymous=true`. |

The webhook endpoint is `POST /forms/webhooks/{provider}` (`github`/`gitlab`/`bitbucket`/`generic`); it reloads only the pushed repository/branch and deletes forms removed from the repo. See [Form Definitions — Importing from Git](/guides/form-definitions/#importing-from-git) for setup instructions.

## Web components on forms — Forms engine (`forms.web-components.*`)

| Property | Default | Description |
|---|---|---|
| `forms.web-components.<tag>` | — | The JavaScript module (relative to the application, or `https://`) that defines the custom element `<tag>`, which a form's `component` element may then show. A tag that is not registered here is not rendered: a form definition never chooses a script. See [Form Definitions — display elements](/guides/form-definitions/#headers-notices-and-web-components-display-elements). |

## Git import — Rule engine (`rules.git-import.*`)

Clones Git repositories at startup and imports rule definition files (`.json`, `.yaml`, `.yml`). Provided by the `rule-engine` module.

| Property | Default | Description |
|---|---|---|
| `rules.git-import.repositories[].url` | — | Git clone URL (HTTPS or SSH) |
| `rules.git-import.repositories[].branch` | `main` | Branch to check out |
| `rules.git-import.repositories[].username` | — | Username for HTTPS authentication |
| `rules.git-import.repositories[].password` | — | Password or personal access token |
| `rules.git-import.webhook-secret` | — | HMAC-SHA256 secret for verifying GitHub webhook payloads (`X-Hub-Signature-256`). Without it (since 2.28.0) an unsigned webhook is refused with `401` while repositories are configured, unless Spring Security protects the application or `workflow.message-api.allow-anonymous=true`. |

The webhook endpoint is `POST /rules/webhooks/{provider}` (`github`/`gitlab`/`bitbucket`/`generic`); it reloads only the pushed repository/branch and deletes rules removed from the repo. See [Rule Definitions — Git import](/guides/rule-definitions/#git-import) for setup instructions.

## Task contracts import (`tasks.*`)

Imports [task contracts](/reference/versioning/#task-contracts) (`.task.yaml`, and `.json`/`.yaml`/`.yml`) from the classpath, local directories and Git — alongside workflows, forms and rules, and **ahead of them**, so a workflow step's `task: <id>` resolves to the latest contract version as the definition loads. Contracts are versioned and **append-only**: nothing is pruned, because a version an in-flight process is pinned to must stay resolvable.

| Property | Default | Description |
|---|---|---|
| `tasks.directory-import.directories[]` | — | Local directories to scan for `.task.yaml` contracts. |
| `tasks.git-import.repositories[].url` | — | Git clone URL (HTTPS or SSH). |
| `tasks.git-import.repositories[].branch` | `main` | Branch to check out. |
| `tasks.git-import.repositories[].directory` | — | Subdirectory to scan (relative to the repo root). Leave blank to scan the whole clone. |
| `tasks.git-import.repositories[].username` | — | Username for HTTPS authentication. |
| `tasks.git-import.repositories[].password` | — | Password or personal access token. |
| `tasks.git-import.webhook-secret` | — | Secret for verifying push webhooks (GitHub/Bitbucket HMAC, GitLab/generic token). Used only when `workflow.git-import.webhook-secret` is blank. With both blank, an unsigned webhook is refused (`401`) unless Spring Security protects the application or `workflow.message-api.allow-anonymous=true`. |

Task git import runs at startup and on a **push webhook**: the workflow engine's `POST /workflow/webhooks/{provider}` (`github`/`gitlab`/`bitbucket`/`generic`) reloads the pushed repository/branch from the `tasks.git-import` repositories as well as the `workflow.git-import` ones — contracts first, then workflows, so a step's `task:` reference resolves. Nothing is pruned (contracts are append-only). Contracts also load from `classpath:/tasks/` (memory mode serves them from the heap; jpa mode imports them into the database at startup).

## Application class (embedded modes)

### Workflow engine

When embedding the workflow engine, use `@WorkflowEmbeddedApplication` instead of `@SpringBootApplication`. It sets up the correct component scan — including the UI exclusion filter — automatically.

**`workflow.persistence=memory` (default):**

```java
@WorkflowEmbeddedApplication
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(MyApplication.class, args);
    }
}
```

**`workflow.persistence=jpa`:**

```java
@WorkflowEmbeddedApplication
@EnableJpaRepositories(basePackages = "io.mateu.workflow.infra.out.persistence")
@AutoConfigurationPackage(basePackages = "io.mateu.workflow.infra.out.persistence")
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(MyApplication.class, args);
    }
}
```

`@WorkflowEmbeddedApplication` is provided by the `workflow-engine` module. It combines `@SpringBootConfiguration`, `@EnableAutoConfiguration`, and a `@ComponentScan` scoped to `io.mateu.workflow` with the UI adapter layer excluded.

### Forms engine

When embedding the forms engine, use `@FormsEmbeddedApplication` instead of `@SpringBootApplication`.

**`forms.persistence=memory` (default):**

```java
@FormsEmbeddedApplication
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(MyApplication.class, args);
    }
}
```

**`forms.persistence=jpa`:**

```java
@FormsEmbeddedApplication
@EnableJpaRepositories(basePackages = "io.mateu.workflow.infra.out.persistence")
@AutoConfigurationPackage(basePackages = "io.mateu.workflow.infra.out.persistence")
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(MyApplication.class, args);
    }
}
```

**`forms.persistence=mongo`:** the forms and the task inbox in MongoDB (`ec_form`, `ec_form_execution`) — add
`spring-boot-starter-data-mongodb` and set `spring.mongodb.uri`; nothing else to annotate.

`@FormsEmbeddedApplication` is provided by the `forms-engine` module and follows the same pattern as `@WorkflowEmbeddedApplication`.

**Forms engine next to an embedded workflow engine.** Add `forms-engine` to a `@WorkflowEmbeddedApplication` and the two talk in process — no broker: the forms engine takes every `USER_TASK` that names a `formId` (plus its escalations and cancellations) before the application's `EmbeddedTaskExecutor`, puts it in the task inbox, and a submitted form completes the step on the engine directly. Task events (`HumanTaskChanged`) are published as Spring application events (`@EventListener void on(HumanTaskChanged changed)`) instead of on the `humanTasks` binding. Forms are loaded with `forms.directory-import.directories[]` or `forms.git-import.*`, not from the classpath.

| Property | Default | Description |
|---|---|---|
| `forms.embedded.serve-user-tasks` | `true` | `false` leaves USER_TASKs to the application's `EmbeddedTaskExecutor`, as without forms-engine. The workflow-test kit (`@EventConductorTest`) sets it, so `completeUserTask` keeps answering them. |

For `workflow.mode=kafka`, use `@SpringBootApplication` as normal — both engines integrate as regular Spring Boot auto-configurations.

## Database (when `workflow.persistence=jpa`)

Every engine ships its schema as Flyway migrations and applies them itself, **for each database it supports**: the database is read from the JDBC connection and the matching set is applied — nothing to configure.

| Database | Migrations | Tested in CI | Notes |
|---|---|---|---|
| **PostgreSQL** | `db/migration/<engine>` | contract tests + the whole JPA end-to-end suite | What production runs most; the only one with `LISTEN/NOTIFY` for synchronous invocation across nodes. |
| **H2** (PostgreSQL mode) | `db/migration/<engine>` | the embedded path and the test suites | Development and demos. |
| **MariaDB** 10.6+ | `db/vendor/mariadb/<engine>` (since 2.53) | contract tests + the whole JPA end-to-end suite, on 11.4 | Needs `READ COMMITTED` — see [below](#mariadb). |
| **Oracle** 19c+ | `db/vendor/oracle/<engine>` (since 2.53) | contract tests + the whole JPA end-to-end suite, on Oracle Database 23ai Free | Needs the `DBMS_LOCK` grant — see [below](#oracle). |
| MySQL | refused | — | Its `CREATE INDEX` has no `IF NOT EXISTS`. Use MariaDB, or set `*.schema.enabled=false` and own the schema. |

**Every database needs `READ COMMITTED` transactions.** It is the default of PostgreSQL, Oracle and H2, but not of MariaDB, and the standalone apps set it. In `REPEATABLE READ` or `SERIALIZABLE` a transaction does not see what others have stored since it began: work is refused and repeated, and a process can stop for good. An engine that applies its own schema warns at startup when its transactions have another isolation. Set `spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED` if your server or your connection pool changes the default.

**If you embed the engine in a web application, set `spring.jpa.open-in-view=false`**, as the orchestrator app does. With Spring's default (`true`) a request keeps its database connection until it has answered, also while it waits for Kafka, so a burst of requests can leave the engine's consumers and relay without one.

**PostgreSQL** (default in examples):

```properties
spring.datasource.url=jdbc:postgresql://localhost:5432/workflow
spring.datasource.username=workflow
spring.datasource.password=secret
spring.jpa.hibernate.ddl-auto=update
```

**MariaDB:**

```properties
spring.datasource.url=jdbc:mariadb://localhost:3306/workflow
spring.datasource.username=workflow
spring.datasource.password=secret
spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED
spring.jpa.hibernate.ddl-auto=validate
```

**Oracle:**

```properties
spring.datasource.url=jdbc:oracle:thin:@//localhost:1521/FREEPDB1
spring.datasource.username=workflow
spring.datasource.password=secret
spring.jpa.hibernate.ddl-auto=none
```

:::caution[Oracle prerequisite]
The Oracle lock dialect uses the `DBMS_LOCK` package, which is not granted by default.
A DBA must execute the following once before starting the application:

```sql
GRANT EXECUTE ON DBMS_LOCK TO <your_schema_user>;
```
:::

**Each engine ships its own migrations and applies them itself** at startup, whenever it has a data source — embedded exactly as in the standalone apps. In production also set `DDL_AUTO=validate` (`none` on Oracle), so the migrations own the schema and Hibernate only checks it.

Do not turn this off. The migrations are the only place the engine's indexes come from: `ddl-auto=update` emits no index DDL at all, so a schema built without them has primary keys and nothing else, and every deadline scan, outbox claim and message correlation becomes a sequential scan. Measured on a cluster where they were missing, PostgreSQL pinned at 750m of CPU and throughput fell to a fraction.

```properties
workflow.schema.enabled=true                       # forms.schema.*, rules.schema.* for the other two
workflow.schema.table=eventconductor_schema_history
```

| Property | Default | What it does |
|---|---|---|
| `workflow.schema.enabled` | `true` | Apply the engine's migrations at startup. Off means something else owns its tables. |
| `workflow.schema.table` | `eventconductor_schema_history` | Where the engine records **its own** migration history. |
| `forms.schema.*` | `eventconductor_schema_history_forms` | Same, for the forms engine. |
| `rules.schema.*` | `eventconductor_schema_history_rules` | Same, for the rules engine. |

Two things follow from the engine owning its schema:

- **It never writes to `flyway_schema_history`.** That table is yours. Your application's migrations are numbered from V1 and so are the engine's; a shared history would collide them and the second one to run would fail validation on a checksum mismatch. `spring.flyway.*` keeps meaning exactly what it meant before — your migrations, your history — and the engine stays out of it.
- **It adopts an existing schema.** The migrations baseline at 0 and every `V1` is written `IF NOT EXISTS`, so turning this on over tables `ddl-auto` already created applies the indexes and nothing else.

### MariaDB

Since 2.53 the engines carry MariaDB migrations of their own (`db/vendor/mariadb/<engine>` in each jar): a baseline holding the schema PostgreSQL had reached — every table, column and index — and, from then on, each new migration written for both. CI checks that both sets build the same schema and runs the contract tests and the whole JPA end-to-end suite on MariaDB 11.4.

- **Dependencies.** Next to `flyway-core`, add `org.flywaydb:flyway-mysql` (Flyway's MariaDB support) and the driver, `org.mariadb.jdbc:mariadb-java-client`. Without `flyway-mysql` startup fails and says so. The standalone images ship both.
- **`READ COMMITTED`.** The engine is written for it, and MariaDB defaults to `REPEATABLE READ`. There, a transaction does not see what others have stored since it began, so **a process can stop for good**, waiting for a lock or a message that is there already. The known cases are handled, but it is not the isolation the engine is tested with. Its gap locks also make concurrent claims (`FOR UPDATE SKIP LOCKED` on the outbox and the HTTP task queue) deadlock each other under load; those are retried. Set `spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED`, or `transaction-isolation=READ-COMMITTED` on the server; the engine warns at startup otherwise. The standalone apps set it (`DB_TRANSACTION_ISOLATION`).
- **Tables** are created `utf8mb4` with the binary collation, so ids and business keys compare exactly, as on PostgreSQL, but for one case: MariaDB ignores spaces at the end when it compares, so `R-1` and `R-1` followed by a space are the same key. A database whose default character set or collation is another does not affect them.
- **`max_allowed_packet`.** MariaDB takes no statement larger than this, 16 MB by default, and the variables of a process are written in one. A result that makes them larger cannot be stored: its step fails with `WORKER_REPLY_REJECTED`, naming this setting. If your processes gather large documents, raise it on the server (`max_allowed_packet=64M`) or, better, keep the documents elsewhere and put a reference in the process.
- **Coming from `ddl-auto`.** A schema `ddl-auto` built (the advice before 2.53) is adopted: turn `workflow.schema.enabled` (and `forms.`/`rules.`) back on and the baseline creates what is missing — the indexes — and leaves existing tables alone. That includes their column types: text columns `ddl-auto` made `TEXT` hold 64 KB, and a longer value is refused. To store more, change them to `LONGTEXT`. **This is for schemas built before 2.53.** One that `ddl-auto` built later already has the columns that the migrations after the baseline add, so startup stops with `Duplicate column name` (`already exists` on PostgreSQL): baseline that engine's Flyway history at the last migration of the version that built the schema, and then turn it on.

### Oracle

Since 2.53 the engines carry Oracle migrations too (`db/vendor/oracle/<engine>`), built and tested the same way as MariaDB's. CI runs the contract tests and the whole JPA end-to-end suite on Oracle Database 23ai Free.

- **Dependencies.** `org.flywaydb:flyway-database-oracle` next to `flyway-core`, and the driver, `com.oracle.database.jdbc:ojdbc11`. The standalone images ship the Flyway module but **not the driver**: its licence, Oracle's Free Use Terms, is not one the project redistributes. Add it at run time: put `ojdbc11.jar` in a directory of the container and point `LOADER_PATH` at it (for example a volume mounted at `/drivers` and `LOADER_PATH=/drivers`), or build your own image `FROM` ours with the jar copied in.
- **Grants.** The engine's user needs `CREATE SESSION`, `CREATE TABLE`, a quota on its tablespace and `EXECUTE ON SYS.DBMS_LOCK` (the singleton jobs' locks — see [Distributed locking](#distributed-locking)).
- **19c and later.** Each statement of the baseline ignores "already exists", so it runs on 19c (which has no `IF NOT EXISTS`) and adopts a schema `ddl-auto` built, the advice before 2.53: turn `workflow.schema.enabled` back on.
- **Types.** Long text is `CLOB`, booleans `NUMBER(1)`, times `TIMESTAMP(6)`. Three column names are quoted because Oracle reserves them or will not start a name with `_`: `step_execution_entity."_order"`, `form_execution_entity."values"` and `workflow_oauth2_authorization."MODE"`. Mind them in your own SQL against the engine's tables.
- **`ddl-auto=none`, not `validate`.** The migrations own the schema; Hibernate cannot check it on Oracle, because the entities map long text as `TEXT` and Oracle's is `CLOB` (reads and writes work: only the check does not).


Embedding the engine needs `org.flywaydb:flyway-core` on the classpath (plus the driver module, e.g. `flyway-database-postgresql`) — it is an optional dependency, since a run with `workflow.persistence=memory` needs neither. With `persistence=jpa` and no Flyway the engine warns loudly at startup rather than running indexless in silence.

The standalone apps keep their historical history-table names (`flyway_schema_history`, `…_forms`, `…_rules`) via `FLYWAY_TABLE`, so an existing deployment upgrades in place.

### Distributed locking

How the engine keeps two pods off the same process depends on the mode:

- **`workflow.mode=kafka`** — no per-process lock. Events are keyed by process, so a consumer group hands each process's partition to exactly one orchestrator: a process has a single writer by construction. An optimistic-locking `version` on the `process_entity` and `step_execution_entity` aggregates fences the brief window a Kafka rebalance leaves uncovered (the outgoing pod finishing a record the incoming one now owns) and worker replies that arrive unkeyed — a stale write is rejected instead of overwriting the new owner's work.
- **`workflow.mode=embedded` + `workflow.persistence=jpa`** — a **row lock**. The action runs in a transaction that opens with `SELECT … FOR UPDATE` on the process row and releases on commit; waiting is bounded by `workflow.process-lock-timeout-seconds` (default `10`; on Oracle the statement carries it too, as `WAIT n`, so it holds behind a proxy or a port forward). Embedded pods share no partitioning, so this is what keeps two of them off the same process. No separate connection and no watchdog are involved.
- **`workflow.mode=embedded` + `workflow.persistence=memory`** — an in-JVM lock (single process only).
- **`workflow.mode=embedded` + `workflow.persistence=mongo`** — an in-JVM lock plus a **lease document** in `ec_process_lock` naming its holder until a deadline (`workflow.mongo.process-lock-lease-seconds`, default `300`), so nodes sharing the database stay off each other's processes; waiting is bounded by `workflow.process-lock-timeout-seconds`. The lease is renewed while the work goes on. A node that dies holding a process gives it up when the lease runs out; one that only lost its connection as it let go goes on with the process as soon as the database answers.

Separately, the **singleton background jobs** — the timeout/timer scan, cron-scheduled starts, the embedded outbox relay, and the serialization-lock lease reaper (below) — take a short-lived **database advisory lock** so only one pod runs each. The lock dialect is auto-detected from the JDBC connection:

| Database | Lock mechanism |
|---|---|
| PostgreSQL | `pg_try_advisory_lock(bigint)` / `pg_advisory_unlock(bigint)` |
| MariaDB / MySQL | `GET_LOCK(name, 0)` / `RELEASE_LOCK(name)` |
| Oracle | `DBMS_LOCK.REQUEST` / `DBMS_LOCK.RELEASE`, handle from `ALLOCATE_UNIQUE_AUTONOMOUS` (via PL/SQL) |

With `workflow.persistence=mongo` (since 2.55) the lease reaper, the batch operations runner and the retention purge run on one node at a time through a lease document in `ec_scheduler_lock`, renewed while the pass works; the cron scan has one of its own. Every node runs the timeout scan and the outbox relay there: a due step is judged again under its process's lock, and an outbox row is claimed by one node.

**Several installations on one server.** Each has its own locks: PostgreSQL's belong to the database, and on MariaDB and Oracle, where a lock's name is the whole server's, the name carries the database or the schema. Up to 2.58.4 it did not there, and one installation's slow job held up the others'.

**Upgrading MariaDB or Oracle from 2.58.5 or earlier** can be done node by node: a node also takes the name the earlier versions use, so an old node and a new one never run the same job at once. Two things to know:

- While any node of an earlier version runs on the server, of any installation, it and the new ones still wait for each other.
- On **MariaDB**, if **another** installation on the server already runs the new version and yours has several `embedded` nodes, stop all of yours and start them again instead. Otherwise an old node of yours can run the relay together with a new one, and a task can reach its worker twice. Oracle does not need this, nor does MariaDB with one installation on the server.

These database locks are held only for the length of one scan and are session-scoped, so a crashed pod's locks are released automatically by the database when its JDBC connection closes — no watchdog needed.

### Serialization locks (`workflow.lock.*`)

A definition can serialize processes by a key — [`LOCK`/`UNLOCK`](/reference/step-types/#lock) steps around a critical section, or a process-level `processLock`. The held lock is a row keyed by `(name, key)`; whoever cannot take it waits its turn (FIFO). A process keeps its lock for as long as it needs it, however long that is. The **lease** is the backstop for a lock whose process ended, or was removed, without letting it go: when it runs out, a reaper renews it if the process still needs the lock, and otherwise frees it and admits the next waiter. A process that is stuck keeps its lock: cancel it to let the next one in.

| Property | Default | Description |
|---|---|---|
| `workflow.lock.lease-ms` | `900000` | How long (ms) before the reaper looks at whether the process that holds a lock still needs it. It does not limit how long a critical section can last. **In 2.58.5 and earlier it did**: a lock was lost after this time with its process still inside. While nodes of those versions run, they still take it away. |
| `workflow.lock.lease-scan-interval-ms` | `60000` | How often (ms) the lease reaper scans for expired holds (`jpa`, and `mongo` since 2.55; one pod at a time). |
| `workflow.lock.wait-timeout-seconds` | `10` | How long an acquire/release waits for the per-key row lock before giving up (jpa mode). |

A lock key can be up to 255 characters with `jpa`; a longer one fails its `LOCK` step, or the process for a `processLock`, with the reason in its log.

Only relevant to definitions that declare locks; one that uses none pays nothing. See [Step types — LOCK / UNLOCK](/reference/step-types/#lock).

### Sensitive variables (`workflow.encryption.*`)

Keys for the variables a definition declares in `sensitiveVariables`; see [Sensitive data and encryption](/guides/sensitive-data-and-encryption/). Read by the engine, the forms engine and any worker that must open sealed values — give them all the same keys.

| Property | Type | Default | Description |
|---|---|---|---|
| `workflow.encryption.keys.<id>` | base64 string | — (off) | An AES-256 key: the base64 of 32 bytes (`openssl rand -base64 32`). Several for rotation — every configured key opens what it sealed. Without any, a definition declaring `sensitiveVariables` is refused, and an engine whose store holds one does not start |
| `workflow.encryption.active-key` | string | the only key | The key new values are sealed with; required when several are configured |
| `workflow.encryption.seal-outbox-topic` | boolean | `false` | Kafka mode: seal the sensitive variables of the events the engine publishes on its own topics. Set it to `true` once every engine runs 2.60.0 or later: earlier ones cannot read them. Before going back to an earlier version, turn it off and [let the topic drain](/guides/sensitive-data-and-encryption/#upgrading-a-kafka-deployment) |
| `workflow.security.sensitive.reveal-roles` | list | — (nobody) | Roles that may reveal a sensitive variable's value (REST, MCP, console); every reveal is audited in the process log |
| `eventconductor.worker.encryption.enabled` | boolean | `true` | In a worker with keys: open sealed inputs before binding, re-seal the outputs named like them |
| `eventconductor.worker.encryption.sensitive-variables` | list | — | In a worker: output names (or globs) to seal even when no input of that name came sealed |

A `VariableCodec` bean replaces AES-GCM (a KMS or Vault transit call per value); an `EncryptionKeySource` bean supplies the keys from elsewhere (Vault, unwrapped KMS data keys).

### Process retention

`workflow.processes.*`: how long finished processes are kept when their definition does not say, and
how the purge job runs. A definition's own `retention` wins over these; see
[Process retention](/guides/workflow-definitions/#process-retention) for what is purged and what never is.

| Property | Default | Description |
|---|---|---|
| `workflow.processes.retention` | — (off) | How long a finished process is kept, counted from its end, for every terminal status (`30d`, `P30D`). Unset keeps them forever — the historical behaviour: nothing is deleted that a definition did not ask to delete. |
| `workflow.processes.retention-by-status.<status>` | — | Per terminal status, over the above: `completed`, `cancelled`, `error`, `compensated`, `compensation-failed` (any case or separator). |
| `workflow.processes.purge.enabled` | `true` | Run the purge job at all. `false` stops every deletion, whatever the retentions say. |
| `workflow.processes.purge.interval` | `PT10M` | How often it looks for processes past their retention. One pod at a time (`jpa`: an advisory lock). |
| `workflow.processes.purge.batch-size` | `100` | Process trees read per query. Each tree is deleted in its own transaction. |
| `workflow.processes.purge.max-per-pass` | `10000` | Processes one pass may delete — a backlog (retention just switched on over years of history) is worked off over several passes. |

### Expression limits (JVM system properties)

What every expression in a definition, a trigger or a rule must clear, and what one evaluation of it may cost ([what one expression may cost](/guides/transforming-data/#what-one-expression-may-cost)). These are JVM system properties (`-Deventconductor.expression.max-steps=…`), read once at startup, in the engine and in anything else that evaluates expressions (the rule engine, a worker running `worker-http`, the test kit). The defaults are far above what a business expression needs; raise one for the installation that proves otherwise.

| System property | Default | What it bounds |
|---|---|---|
| `eventconductor.expression.max-length` | `4096` | Characters of one expression's source. Longer is refused before it is parsed. |
| `eventconductor.expression.max-nesting` | `64` | Bracket nesting of one expression. |
| `eventconductor.expression.max-steps` | `1000000` | Items read by library functions plus lambda calls, per evaluation. |
| `eventconductor.expression.max-text` | `16777216` | Characters of text one evaluation may produce. |
| `eventconductor.expression.max-millis` | `2000` | CPU time of one evaluation, in milliseconds. |

### Batch operations (`workflow.batch-operations.*`)

The runner that walks [batch operations](/guides/searching-and-bulk-operations/#batch-operations). One node at a
time works batches (`jpa`: an advisory lock); every node can create and cancel them.

| Property | Default | Description |
|---|---|---|
| `workflow.batch-operations.enabled` | `true` | Run the runner on this node. Off: batches are still created and cancelled, and wait as `CREATED`. With `workflow.schedulers.background=false` its loop does not start either, and the [test kit](/guides/testing-workflows/) drives it (it is a scheduler pass). |
| `workflow.batch-operations.poll-interval` | `PT1S` | Pause between two pages — and how soon a new batch is picked up. |
| `workflow.batch-operations.page-size` | `100` | Processes read and acted on per page; the cursor and counters are saved after each page, so a restart repeats at most one page. |
| `workflow.batch-operations.max-per-second` | `50` | Throttle: processes acted on per second. `0` or less: as fast as the commands go. |
| `workflow.batch-operations.list-limit` | `200` | How many batches the console, REST and MCP list, newest first. |

Search attributes need no configuration: they are declared per definition (`searchAttributes`) and stored by the
migrations (V48 `process_search_attribute`, V49 `batch_operation`).

### Synchronous invocation (`workflow.sync.*`)

Only relevant to definitions that declare `syncInvocation`; see [Synchronous Invocation](/guides/synchronous-invocation/).

| Property | Default | Description |
|---|---|---|
| `workflow.sync.default-deadline-ms` | `5000` | How long a caller waits when neither it (`Prefer: wait=N`) nor the definition says. |
| `workflow.sync.max-deadline-ms` | `30000` | The longest any caller may wait. |
| `workflow.sync.max-waiting` | `200` | Callers and progress streams waiting per node; past it, 429. |
| `workflow.sync.poll-interval-ms` | `250` | How often a node polls for replies recorded elsewhere — the fallback when NOTIFY is unavailable. |
| `workflow.sync.retention` | `PT24H` | How long an invocation (and so its idempotency key) is remembered. |
| `workflow.sync.purge-interval` | `PT10M` | How often expired invocations are forgotten. |
| `workflow.sync.max-reply-bytes` | `262144` | Largest reply a `REPLY` step may record; larger fails the step. |
| `workflow.sync.stream-interval-ms` | `200` | How often a progress stream (SSE) looks at its process. |
| `workflow.sync.inline.enabled` | `true` | The fast path: drive a synchronously invoked process on the node that received it (jpa). |
| `workflow.sync.inline.threads` | `8` | Processes driven inline at once per node; beyond, the normal path. Keep well under the pool size. |
| `workflow.sync.inline.max-steps` | `64` | Outbox messages per inline drive before the rest goes to the relay. |
| `workflow.sync.inline.claim-lease-ms` | `30000` | How long an inline claim survives a dead node before the sweeper hands it back. |
| `workflow.sync.inline.sweep-interval-ms` | `5000` | How often lapsed inline claims are handed back. |
| `workflow.sync.notify.enabled` | `true` | PostgreSQL `LISTEN/NOTIFY` wake-up across nodes (needs a direct connection, not PgBouncer in transaction mode). |

### Input limits

What one event from outside the engine may carry — a process creation, a message, a worker's reply — whatever
the channel (REST, MCP, Kafka, the worker API). JVM system properties (`-D…`), read once at startup:

| System property | Default | Limit |
|---|---|---|
| `eventconductor.input.max-value-length` | `1048576` | Characters in one variable value, one log message or failure reason, one injected steps document. |
| `eventconductor.input.max-variables` | `500` | Variables in one event. |
| `eventconductor.input.max-total-length` | `8388608` | Characters across all the variables of one event. |
| `eventconductor.input.max-identifier-length` | `255` | A business key, correlation key, message name, definition or execution id (the width of their columns). |

An API call over them is refused (`400`). A worker's **completion** over them fails its task with
`WORKER_REPLY_REJECTED` — a final failure — whichever transport it arrived on (the HTTP worker API answers
`422 REJECTED`; a Kafka worker's reply is no longer parked while its step waits); a failure **reason** over
the value limit is cut to fit. An embedded worker's output is the application's own and is not limited.

**With Kafka, a record has a limit too**, and it is lower than these: 1 MiB unless you raise it, and a task carries all the
variables of its process. Raise it on the producer (`spring.cloud.stream.kafka.binder.producer-properties[max.request.size]`), in
the engine and in the workers, and on the broker (`message.max.bytes`) if your processes carry large documents; better,
keep the document elsewhere and carry its reference. A task that does not fit fails its step with
`TASK_NOT_DELIVERABLE`, and so does one whose `topic` is not a name Kafka accepts; a worker's result that does not fit fails
it with `WORKER_REPLY_REJECTED`. Both are final failures: compensation runs as usual, and the work is not repeated. A `topic` that
does not exist, or that the engine may not write to, ends the same way: see
[Topics that cannot be written to](#topics-that-cannot-be-written-to).

### Workers over HTTP (`workflow.workers.http.*`)

Serve the tasks of some topics to workers in any language that long-poll `/workflow/api/workers`. See [Workers over HTTP](/guides/http-workers/) and the [HTTP worker API](/reference/http-worker-api/).

| Property | Default | Description |
|---|---|---|
| `workflow.workers.http.enabled` | `false` | Turns the transport (queue, endpoints, routing) on. |
| `workflow.workers.http.topics` | `[]` | Step topics served over HTTP (`downstream` for steps that name none). `*` = every topic except the built-in tasks' (USER_TASK, RULE, HTTP_CALL, LLM_CALL, PUBLISH_EVENT), which naming their topic still routes. Other topics keep going to the embedded or Kafka workers. |
| `workflow.workers.http.api-keys.<name>` | — | Worker credentials sent as `X-Api-Key`; they open the worker API only. The engine's `workflow.message-api.api-key` (or Spring Security, or allow-anonymous) is accepted too. |
| `workflow.workers.http.max-wait` | `PT30S` | The longest an activation may long-poll. |
| `workflow.workers.http.default-lease` | `PT60S` | The lease of an activation (or heartbeat) that asks for none. |
| `workflow.workers.http.max-lease` | `PT30M` | The longest lease or heartbeat extension. |
| `workflow.workers.http.max-tasks` | `100` | The most tasks one activation gets. |
| `workflow.workers.http.max-waiting` | `200` | Activations waiting per node; past it, 429. |
| `workflow.workers.accept-unbound-replies` | `false` | Take the replies of workers that do not say which hold of the task they come from: over HTTP, a reply without its `leaseToken`; over Kafka, a reply without its `attempt` for a step that was dispatched more than once. For the time it takes to upgrade workers older than 2.55. Anyone who may call the worker API can answer any task while it is on. A reply with a wrong token or attempt is refused either way. |
| `workflow.workers.http.max-deliveries` | `100` | How many times one dispatch of a task is leased to a worker (long-poll, SSE or gRPC) before the engine gives up: a task taken this many times and never answered — each worker crashed, lost the engine, or could not report its result — is failed with `TASK_DELIVERY_LIMIT`, a final failure (an incident; the step's `retries` are not spent), instead of being redelivered without end. A lease a stopping worker gives back counts; a retry of the step starts the count again. `0`: no limit, as before. |
| `workflow.workers.http.poll-interval` | `PT1S` | How often waiting activations look at the queue when nothing woke them (tasks queued on another node, expired leases). A task queued on the same node wakes them at once. |
| `workflow.workers.http.maintenance-interval` | `PT30S` | How often cancelled and orphaned tasks are purged, the queue gauges refreshed and waiting workers woken for expired leases (a scheduler pass: with `workflow.schedulers.background=false` only the test kit runs it). |
| `workflow.workers.http.sse.enabled` | `true` | Task streams over SSE (`GET /workflow/api/workers/stream`, 2.50), on whenever the HTTP worker API is. |
| `workflow.workers.http.sse.keepalive` | `PT15S` | How often an idle stream sends `event: ping`; keep it under every proxy's idle timeout. |
| `workflow.workers.http.sse.max-streams` | `100` | Streams open per node; past it, 429. A stream waiting for tasks also takes one of `max-waiting`. |
| `workflow.workers.http.sse.max-duration` | `PT30M` | Then the engine ends the stream and the worker reconnects (rebalancing across nodes). `0`: never. |
| `workflow.workers.http.sse.verify-interval` | `PT1S` | How often a full stream checks its tasks against the queue, for answers on other nodes and expired leases (answers on its own node free the slot at once). |
| `workflow.workers.http.orphan-retention` | `P7D` | A task that has been in the queue longer than this, in engine (business) time, is checked by the maintenance pass and purged **if it is an orphan**: its step execution has finished, or is gone with its process, and no cancellation reached the queue. A task whose step still waits for it is never purged for its age — not one nobody has served yet, nor one a worker holds and keeps alive with heartbeats. Leases are wall-clock time: skipping time in a test does not expire them. |

With `workflow.persistence=jpa` the queue is the `http_task` table (migration `V50`), shared by every node; in memory mode it is in the heap.

### Remote worker (`eventconductor.worker.remote.*`, in whatever runs `worker-remote`)

The worker side of the table above: a Spring Boot application with `worker-remote` serves its
`TaskRegistration`s to the engine over HTTP. `url` turns it on; `api-key` (in `api-key-header`, default
`X-Api-Key`), `headers.*`, `topics` (default: the registrations' topics), `concurrency` (`4`), `wait`
(`20s`), `lease` (`60s`), `heartbeat-interval` (a third of the lease), `backoff-initial`/`backoff-max`
(`500ms`/`30s`), `reply-attempts` (`10`), `shutdown-grace` (`30s`), `transport` (`http`), `delivery` (`polling`, or `sse` for a
task stream, 2.50), `grpc.target`, `grpc.tls` and `grpc.max-message-size` (`16MB`, with `delivery=grpc`). Every property,
with its meaning, in [Implementing Workers → Remote worker](/guides/workers/#remote-worker-worker-remote).

### Flow control and worker rate limits (`workflow.flow-control.*`, `workflow.workers.rate-limits.*`)

See [Flow control](/guides/flow-control/).

| Property | Default | Description |
|---|---|---|
| `workflow.flow-control.release-interval` | `PT1S` | How often due debounces and queued (throttled) starts are released (a scheduler pass). |
| `workflow.flow-control.creation-grace` | `PT5M` | How long a singleton, or a schedule with `overlap: skip`, counts a start whose process is not visible yet (created asynchronously) as running. |
| `workflow.workers.rate-limits.<topic>.permits` | — | Tasks of the topic dispatched per period (Kafka, HTTP queue and embedded alike); over it they wait `PENDING`. |
| `workflow.workers.rate-limits.<topic>.period` | `PT1S` | The fixed window the permits are counted in. |
| `workflow.workers.rate-limit-interval` | `PT0.2S` | How often waiting tasks are dispatched as permits free up (priority first, then one per process in turn). |

With `workflow.persistence=jpa` the state is in `flow_control_key`, `flow_control_pending`, `rate_limit_window` and `deferred_dispatch` (migration `V56`), shared by every pod.

### Domain events (`workflow.events.*`)

| Property | Default | Description |
|---|---|---|
| `workflow.events.destinations.<name>.topic` | — | The topic a `PUBLISH_EVENT` destination is published to (kafka mode). |
| `workflow.events.destinations.<name>.format` | `binary` | `binary` / `structured` CloudEvents, or `plain`; a step may override. |
| `workflow.events.max-payload-bytes` | `262144` | Largest event payload; larger fails the step. |
| `workflow.events.trusted-authcontext-sources` | — (none) | CloudEvents sources (exact, or `prefix*`) whose unsigned authcontext (`authtype`/`authid`) is believed: a process their events trigger runs for that identity. A signed one (`ecauth`) needs no listing. Only list sources nobody else can send as. |
| `workflow.events.lifecycle.destination` | — (off) | The destination the engine announces process ends on ([process lifecycle events](/guides/publishing-events/#when-a-process-fails)): one of the `destinations` above. |
| `workflow.events.lifecycle.statuses` | `ERROR,COMPENSATION_FAILED` | Which ends are announced: any of `ERROR`, `COMPENSATION_FAILED`, `COMPENSATED`, `COMPLETED`, `CANCELLED`. |
| `workflow.events.lifecycle.type-prefix` | `io.eventconductor.process.` | The start of the events' CloudEvents type: `…failed`, `…compensation-failed`, `…compensated`, `…completed`, `…cancelled`. |
| `workflow.events.loopback` | `true` | Embedded mode: a `PUBLISH_EVENT` of this engine is also received by its own event triggers and `onEvent` waits. |
| `workflow.events.worker.enabled` | `true` | In whatever runs `worker-events` (the orchestrator, `worker-embedded`): register the built-in `publish-event@1` task that sends a `PUBLISH_EVENT`'s event — to the destination's topic in kafka mode (from the `destinations` above), to the `ExternalEventPublisher` and the loopback in embedded mode. |
| `workflow.events.worker.topic` | `event-publications` | The Kafka topic the built-in worker serves — where the engine dispatches the tasks of `PUBLISH_EVENT` steps that name no `topic`. |
| `workflow.events.consumer.enabled` | `true` | Kafka mode, with `inbound-events-kafka` on the classpath: consume the topics of the destinations event triggers and `onEvent` waits name. |
| `workflow.events.consumer.group` | `eventconductor-inbound-events` | Their consumer group — one per deployment, so each event is used by one pod. |
| `workflow.events.consumer.bootstrap-servers` | — | Brokers; empty means `spring.cloud.stream.kafka.binder.brokers`, else `spring.kafka.bootstrap-servers`. |
| `workflow.events.consumer.auto-offset-reset` | `latest` | Where a new group starts; `latest` does not replay a topic's history when a trigger is turned on. |
| `workflow.events.consumer.refresh-interval` | `PT30S` | How often the set of topics is recomputed from the definitions. |
| `workflow.events.consumer.retry-backoff` | `PT5S` | Back-off before retrying an event whose starts or messages could not be handed over. |
| `workflow.events.consumer.concurrency` | `1` | Consumer threads. |
| `workflow.events.consumer.properties.<key>` | — | Kafka client properties for this consumer only (e.g. `sasl.jaas.config`). Override `spring.kafka.*` and the binder's `configuration`, never the brokers, group, offset reset, manual commits or deserializers above. See [Kafka client security](#kafka-client-security-sasl-tls). |
| `workflow.events.receipts.retention` | `P7D` | How long an event's receipts — the protection against a redelivery — are kept. In a sharded fleet, also how long the other shards know that the event was used. |
| `workflow.events.receipts.purge-interval` | `PT10M` | How often old receipts are purged. |
| `workflow.messages.buffer.purge-interval` | `PT1M` | How often the messages kept for a `WAIT_FOR_MESSAGE` with a [`buffer`](/reference/step-types/#messages-that-arrive-early) that nobody took before they expired are forgotten (`0` turns the background purge off). |
| `workflow.messages.delivery-retention` | `P1D` | How long the engine remembers which deliveries of a message it has used, so that the same delivery repeated by Kafka completes nothing else. Purged with the buffered messages, at `buffer.purge-interval`. |

The `workflow.events.consumer.*` properties take effect only with the `io.mateu.workflow:inbound-events-kafka` module on the classpath — it holds the Kafka consumer of domain events. `orchestrator-standalone-app` includes it; an application embedding the engine in kafka mode adds it to receive domain events over Kafka.

See [Starting on and waiting for domain events](/guides/domain-event-triggers/).

### Webhook gateway (`workflow.webhooks.*`)

Read by the `webhook-gateway` module (`webhook-gateway-standalone-app`, or any application embedding it). See [Webhooks](/guides/webhooks/).

| Property | Default | Description |
|---|---|---|
| `workflow.webhooks.enabled` | `true` | `false` leaves the endpoints unmapped. |
| `workflow.webhooks.path` | `/webhooks` | The path the endpoints hang from: `POST <path>/<endpoint>`. |
| `workflow.webhooks.max-body-bytes` | `26214400` (25 MB) | The largest webhook body accepted; a larger one is refused with `413` before it is read whole (declared length or chunked). |
| `workflow.webhooks.transport` | `kafka` | `kafka`: binary CloudEvents on the destination's topic (`workflow.events.destinations.<name>.topic`); `rest`: the engine's `POST /workflow/api/events/{destination}`. |
| `workflow.webhooks.engine.url` | — | The engine's base URL, for the `rest` transport (e.g. `http://orchestrator:8080`). |
| `workflow.webhooks.engine.api-key` | — | Its `X-Api-Key`, when the message API requires one. |
| `workflow.webhooks.engine.timeout` | `PT10S` | How long a hand-over to the engine may take. |
| `workflow.webhooks.kafka.bootstrap-servers` | — | Brokers, for the `kafka` transport; empty means `spring.cloud.stream.kafka.binder.brokers`, else `spring.kafka.bootstrap-servers`. |
| `workflow.webhooks.kafka.send-timeout` | `PT10S` | How long a send may take before the webhook is answered with an error (`502`), Kafka being down included: the producer's `max.block.ms` is never longer. |
| `workflow.webhooks.kafka.properties.<key>` | — | Kafka client properties for the gateway's producer only (e.g. `sasl.jaas.config`). Override `spring.kafka.*` and the binder's `configuration`, never the brokers, byte-array serializers, `acks=all` or idempotence. See [Kafka client security](#kafka-client-security-sasl-tls). |
| `workflow.webhooks.endpoints.<name>.provider` | `generic` | `github` or `generic`. `<name>` is the last path segment of the endpoint's URL. |
| `workflow.webhooks.endpoints.<name>.destination` | — | The logical destination the event is published on (never a topic). |
| `workflow.webhooks.endpoints.<name>.secret` | — | The shared secret the sender signs with. Required for GitHub; optional for a generic sender. |
| `workflow.webhooks.endpoints.<name>.source` | the endpoint's name | The CloudEvents `source`. |
| `workflow.webhooks.endpoints.<name>.type-prefix` | `com.github.` | GitHub: the type prefix (`com.github.push`, `com.github.pull_request.opened`). |
| `workflow.webhooks.endpoints.<name>.signature-header` | `X-Signature-256` | Generic: the header carrying the signature (hex HMAC-SHA256 of the body, `sha256=` prefix tolerated). |
| `workflow.webhooks.endpoints.<name>.type-header` | `CE-Type` | Generic: the header carrying the CloudEvents type; absent or empty, `type`. |
| `workflow.webhooks.endpoints.<name>.type` | — | Generic: the type when no header carries one. |
| `workflow.webhooks.endpoints.<name>.id-header` | `CE-Id` | Generic: the header carrying the event id. Without a `secret` it is the event's id (absent, a random UUID: every delivery is a new event). With a `secret` the id is the SHA-256 of what was signed and this header is only kept as the extension `deliveryid`. |
| `workflow.webhooks.endpoints.<name>.subject-header` | `CE-Subject` | Generic: the header carrying the subject (also the record key); optional, unsigned. Ignored when `subject-pointer` is set. |
| `workflow.webhooks.endpoints.<name>.subject-pointer` | — | Generic: a JSON Pointer into the body (`/order/id`) the subject is read from instead of a header; a body without a value there is refused with `400`. |
| `workflow.webhooks.endpoints.<name>.timestamp-header` | — | Generic, with a `secret`: the header carrying the time of sending in Unix seconds. When set it is required, the signature is the HMAC-SHA256 of `<timestamp>.<body>`, and a delivery outside `timestamp-tolerance` is refused with `401`. See [What the signature covers](/guides/webhooks/#what-the-signature-covers). |
| `workflow.webhooks.endpoints.<name>.timestamp-tolerance` | `PT5M` | Generic: how far a timestamped delivery's time may be from the gateway's clock, either way. |

The gateway reads the destinations' topics from the same `workflow.events.destinations.<name>.topic` keys as the engine, so one set of environment variables names the topics for every component.

### HTTP calls (`workflow.http.*`, in whatever runs `worker-http`)

In kafka mode that is the orchestrator itself (`orchestrator-standalone-app` runs the built-in workers), or the optional `http-worker-standalone-app`; in embedded mode, the application with `worker-http` (or `builtin-workers`).

| Property | Default | Description |
|---|---|---|
| `workflow.http.enabled` | `true` | Register the built-in `http-call@1` task. |
| `workflow.http.topic` | `http-calls` | The Kafka topic the task is served on. |
| `workflow.http.connections.<name>.base-url` | — | Base URL of a named connection. |
| `workflow.http.connections.<name>.auth` | — | Default auth profile for the connection. |
| `workflow.http.connections.<name>.connect-timeout` / `read-timeout` | `PT5S` / `PT30S` | Timeouts for the connection. |
| `workflow.http.connections.<name>.headers.*` | — | Headers added to every call on the connection. |
| `workflow.http.connections.<name>.idempotency-header` | `Idempotency-Key` | Header carrying the step execution id; `none` to omit. |
| `workflow.http.auth.<name>.type` | `none` | `none`, `basic`, `bearer`, `api-key`, `oauth2-client-credentials`. |
| `workflow.http.auth.<name>.*` | — | `username`/`password`, `token`, `header`/`value`/`in`, `token-uri`/`client-id`/`client-secret`/`scope`. |
| `workflow.http.auth.<name>.hosts` | *(none)* | Hosts the profile's credentials may be sent to (`api.x.com`, `*.partner.com`). Without it, the profile is used through a connection, or on an absolute URL only when `allowed-hosts` is set; with it, every target (connections too) must match. A refusal fails the step with `HTTP_FORBIDDEN_AUTH`. |
| `workflow.http.credentials-to-any-host` | `false` | Since 2.28.0, credentials (named profiles, inline `${secret:…}` blocks) are not sent to an absolute URL outside a profile's `hosts` / `allowed-hosts`. `true` restores the earlier behaviour, in which a definition author could send them to any public host. |
| `workflow.http.secrets.<NAME>` | — | What `${secret:NAME}` resolves to (else, with `secrets-from-environment`, the `NAME` property / env var). |
| `workflow.http.secrets-from-environment` | `false` | Whether a `${secret:NAME}` not listed under `workflow.http.secrets` falls back to **any** environment variable or Spring property named `NAME`. Off since 2.27.0, so a definition author cannot reach other values of the process (database passwords, cloud credentials); `true` restores the fallback. While `true` and `allowed-hosts` is empty, a WARN at startup says so. |
| `workflow.http.allowed-hosts` | *(any public host)* | Hosts absolute URLs — and the `token-uri` of an inline OAuth2 block — may target (`api.x.com`, `*.partner.com`). Internal addresses are always refused for them; a host that does not resolve is refused too (a retryable `HTTP_IO`). |
| `workflow.http.connect-timeout` / `read-timeout` | `PT5S` / `PT30S` | Timeouts for absolute URLs. |
| `workflow.http.max-response-bytes` | `1048576` | Largest response read; larger fails the step. |
| `workflow.http.credentials.engine-url` | — | A standalone worker: the engine that resolves `auth: { credential }` (its internal endpoint). Not needed beside the engine. |
| `workflow.http.credentials.service-key` | — | Sent as `X-Service-Key`; must match the engine's `workflow.credentials.service-key`. |
| `workflow.http.credentials.cache-ttl` | `5m` | How long a fetched credential is kept (a token's expiry shortens it). |

### Integrations (iPaaS modules)

The opt-in modules of the [integration layer](/guides/integrations/). The standalone orchestrator image and the `dev-app` include all four; the credential store stays off until `workflow.credentials.master-key` is set (`WORKFLOW_CREDENTIALS_MASTER_KEY`).

### Stored credentials (`workflow.credentials.*`, in the engine with `integration-credentials`)

See [Stored Credentials](/guides/credentials/).

| Property | Default | Meaning |
|---|---|---|
| `workflow.credentials.enabled` | `true` | Create the store's beans at all. |
| `workflow.credentials.master-key` | — | 32 random bytes, base64 (`openssl rand -base64 32`). Without it the store is disabled — never in clear. |
| `workflow.credentials.keys.<id>` | — | Several master keys, for rotation; old ones stay readable. |
| `workflow.credentials.active-key` | — | The key id that wraps new data keys (required with several `keys`). |
| `workflow.credentials.service-key` | — | What standalone HTTP workers send to `/workflow/internal/credentials/{name}/access`; empty, the endpoint answers 404. |
| `workflow.credentials.persistence` | `auto` | `auto` (the database when there is a data source), `jdbc` or `memory`. |
| `workflow.credentials.oauth2.redirect-uri` | *(from the request)* | The callback as the provider redirects to it: the engine's public URL + `/workflow/oauth2/callback`, registered with every app. Set it behind a proxy or an ingress. |
| `workflow.credentials.oauth2.completion-url` | — | Where the callback sends the browser afterwards (`?result=authorized&credential=…` or `result=failed&error=…`); empty, it answers a small page. |
| `workflow.credentials.oauth2.authorization-ttl` | `10m` | How long a started consent flow can be completed (its `state` is single-use). |
| `workflow.credentials.oauth2.apps.<name>.authorization-uri` / `.token-uri` | — | An OAuth2 app defined in configuration (read-only over the API); both https. |
| `workflow.credentials.oauth2.apps.<name>.client-id` / `.client-secret` | — | Its client; omit the secret for a public client (PKCE required). |
| `workflow.credentials.oauth2.apps.<name>.scopes` | — | Scopes asked for when an authorization names none. |
| `workflow.credentials.oauth2.apps.<name>.pkce` | `true` | Send a PKCE S256 challenge. |
| `workflow.credentials.oauth2.apps.<name>.client-authentication` | `basic` | `basic` (client_secret_basic) or `post` (client_secret_post). |
| `workflow.credentials.oauth2.apps.<name>.authorization-parameters.<param>` | — | Extra consent-page parameters (Google: `access_type: offline`, `prompt: consent`). |
| `workflow.credentials.oauth2.apps.<name>.hosts` | — | Hosts its credentials are bound to when an authorization lists none. |

### Connectors (`workflow.connectors.*`, in the engine with `integration-connectors`)

See [Connectors](/guides/connectors/).

| Property | Default | Meaning |
|---|---|---|
| `workflow.connectors.enabled` | `true` | Load connectors and expand steps that name an operation. Off, such a step fails its import. |
| `workflow.connectors.directories` | — | Directories walked for `*.connector.yaml`, besides the classpath's `connectors/**`. |

### Polling triggers (`workflow.poll.*`, in the engine with `integration-polling`)

See [Polling Triggers](/guides/polling-triggers/).

| Property | Default | Meaning |
|---|---|---|
| `workflow.poll.enabled` | `true` | Create the scheduler's beans at all. |
| `workflow.poll.tick` | `1s` | How often the scheduler looks for due polls (`workflow.schedulers.background=false` stops the loop). |
| `workflow.poll.max-items` | `500` | Items read per poll when a trigger sets no `maxItems`. |
| `workflow.poll.reply-timeout` | `PT2M` | How long a claimed poll waits for the HTTP worker; past it, the poll counts as failed and another node may claim it. |
| `workflow.poll.failure-threshold` | `5` | Failures in a row that raise an incident (Events page, `ERROR` log, `eventconductor.poll.incidents`). |
| `workflow.poll.max-backoff-factor` | `8` | Back-off after failures: `every` × 2, × 4… up to this factor. |
| `workflow.poll.seen-retention` | `P30D` | Item ids not seen again for this long are forgotten. |
| `workflow.poll.topic` | `http-calls` | The topic `http-poll@1` is dispatched on (kafka mode). |
| `workflow.poll.persistence` | `auto` | `auto` (the database with `workflow.persistence=jpa`, MongoDB with `mongo`), `jdbc`, `mongo` or `memory`. |

### LLM calls (`workflow.llm.*`, in whatever runs `worker-llm`)

In kafka mode that is the orchestrator itself, or the optional `llm-worker-standalone-app`; in embedded mode, the application with `worker-llm` (or `builtin-workers`).

| Property | Default | Description |
|---|---|---|
| `workflow.llm.enabled` | `true` | Register the built-in `llm-call@1` task. |
| `workflow.llm.topic` | `llm-calls` | The Kafka topic the task is served on. |
| `workflow.llm.connections.<name>.provider` | `anthropic` | `anthropic` or `openai` (OpenAI and any OpenAI-compatible endpoint). Needs `spring-ai-anthropic` / `spring-ai-openai` on the classpath. |
| `workflow.llm.connections.<name>.model` | — | The model steps use unless they name another (e.g. `claude-sonnet-5-5`). |
| `workflow.llm.connections.<name>.api-key` | — | Required. Configuration only — from an env var, a K8s secret, Vault; never in a definition. |
| `workflow.llm.connections.<name>.base-url` | the provider's | A gateway, a proxy or a self-hosted OpenAI-compatible server. For `openai` the API root **with** `/v1` (`http://vllm:8000/v1`; a bare host gets `/v1` added); for `anthropic` the host **without** it (`https://api.anthropic.com`; a trailing `/v1` is dropped). See [LLM Calls](/guides/llm-calls/#base-url-and-v1). |
| `workflow.llm.connections.<name>.temperature` | *(unset)* | Default temperature; unset sends none (current Claude models accept only the default). |
| `workflow.llm.connections.<name>.max-tokens` | `4096` | Default most output tokens. |
| `workflow.llm.connections.<name>.timeout` | `PT60S` | One call's limit; a longer one fails the step as `LLM_IO` (retried). |
| `workflow.llm.connections.<name>.structured-output` | `prompt` | How a `responseSchema` is enforced: `prompt` (in the system prompt, then validated) or `native` (also the provider's structured output). |

### Agents (`workflow.agents.*`, in the engine)

The IA catalogue that [`AGENT` steps](/guides/workflow-agents/) are validated against when a definition is imported.
Read with OAuth2 client credentials; without a catalogue configured, a definition with an `AGENT` step is refused.

| Property | Environment variable | Default | Description |
|---|---|---|---|
| `workflow.agents.catalogue-url` | `WORKFLOW_AGENTS_CATALOGUE_URL` | *(unset: no catalogue)* | The published catalogue's endpoint (a JSON list of agents). Setting it enables the catalogue. |
| `workflow.agents.token-uri` | `WORKFLOW_AGENTS_TOKEN_URI` | — | The token endpoint the client credentials are exchanged at. |
| `workflow.agents.client-id` | `WORKFLOW_AGENTS_CLIENT_ID` | `workflow-agent-executor` | The engine's service-account client id. |
| `workflow.agents.client-secret` | `WORKFLOW_AGENTS_CLIENT_SECRET` | — | Its secret. Configuration only — from an env var, a K8s secret, Vault; never in a definition. |

The engine dispatches `run-agent@1` on the `agent-calls` topic; the agent runtime serves it and replies on
`upstream`. HTTP workers with `workflow.workers.http.topics=*` leave `agent-calls` to the runtime. The test kit
replaces the catalogue with one that accepts every reference, so tests never contact it.

## MongoDB (when `workflow.persistence=mongo`)

The engine's state in MongoDB instead of a relational database, for embedded mode. It keeps memory mode's
behaviour — the same synchronous progress, the same features, checked by running the whole memory-mode
end-to-end suite on MongoDB in CI — and makes it durable and shareable by several nodes:

- **Every store is a collection** (`ec_process`, `ec_step_execution`, `ec_log_message`, `ec_outbox`, …): one
  document per value, the value as JSON plus the fields its queries filter on. Sensitive variables are sealed
  as in JPA mode (`workflow.encryption.*`).
- **Events survive a crash.** Every domain event a save raises is written in the same document as the state it
  announces (one atomic write, no transaction needed), then moved to `ec_outbox` before it is handled, and
  deleted once handled. If the database goes away between the save and the move, the relay moves it later.
  One whose handling never finished (the JVM died, or it failed retryably) is delivered again by the relay of any node after `workflow.mongo.outbox.inline-grace-ms` (default `60000`),
  at least once; one that can never be handled is parked as `Error`. The grace is only for a node that died: it is
  renewed while the handling goes on, so an embedded worker may take longer than that and its task still runs once.
- **A write never undoes another node's.** A process or a step that another node saved since it was read is not
  written over: the event or the request that was changing it is done again from what is stored.
- **Uniqueness and coordination** come from MongoDB itself: unique indexes for a business key's holder and for
  idempotency keys; lease documents for the per-process lock, serialization locks, flow-control keys and the
  cron scan, so one node fires each cron occurrence and remembers it across restarts.
- **A document holds 16 MB at most**, a limit of MongoDB. A step is stored with the variables of its process and,
  until it is delivered, with the task it sends, which carries them again: about 8 MB of variables in a process is
  the most that works. A step that does not fit fails, without retries, with `VARIABLES_TOO_LARGE` in its log.
  Keep files and large results elsewhere and pass a reference.
- **Indexes** are created at startup, idempotently — there are no migrations to run.
- **Acknowledged means durable.** The engine answers a start, a completion or a message once it is written, so
  it writes with `w: majority, j: true` on a replica set or a sharded cluster, and with `w: 1, j: true` on a
  standalone server, unless the connection string sets a write concern of its own (`?w=…&journal=…`). Do not set
  `w=majority` for a standalone server: MongoDB then confirms before the journal is written, and a write it
  confirmed can be lost if it is killed. The driver's default (`w: 1`, no journal) acknowledges a write that is only in memory:
  a mongod killed within its journal interval, or a primary lost in a failover, takes it with it.

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-mongodb</artifactId>
</dependency>
```

```properties
workflow.mode=embedded
workflow.persistence=mongo
spring.mongodb.uri=mongodb://localhost:27017/workflow
```

A standalone server is enough: the engine needs no multi-document transactions, hence no replica set (one
works too).

| Property | Default | Description |
|---|---|---|
| `workflow.mongo.outbox.inline-grace-ms` | `60000` | How long an event's own delivery owns its outbox row before the relay may deliver it again, if the node dies; renewed while it goes on |
| `workflow.mongo.outbox.claim-lease-ms` | `60000` | How long the relay owns a row it claimed; renewed while it delivers it |
| `workflow.mongo.process-lock-lease-seconds` | `300` | How long a node's hold on a process lasts if it never lets go (it died); renewed while it works |
| `workflow.outbox-poll-interval-ms`, `workflow.outbox.batch-size`, `workflow.outbox.relay-enabled` | `500`, `100`, `true` | The relay's pace, as in JPA mode |

Also kept in MongoDB in this mode:

- **Definitions and task contracts** deployed through the API or the editor, or imported from git or a
  directory (`ec_workflow_definition`, `ec_task_contract`). The classpath's are read again at every start, as
  in memory mode; a kept definition wins over the classpath copy of the same id when it is a later version.
  What one node deploys, disables or deletes, the others see within a second (before 2.55, when they restarted).
- **The HTTP workers' task queue** (`ec_http_task`): a task leased by a worker, or waiting, survives a restart,
  and several nodes share the queue (every change is a compare-and-set).
- **Polling triggers' state** (`ec_poll_state`, `ec_poll_seen`) when `workflow.poll.persistence` is `auto`
  (the default) or `mongo`: cursors survive a restart and one node runs each poll.
- **Credentials and OAuth2 apps** (`ec_credential`, `ec_credential_audit`, `ec_credential_lock`,
  `ec_oauth2_app`, `ec_oauth2_authorization`) when the application has no data source, or with
  `workflow.credentials.persistence=mongo`; the secrets sealed as in every store.
- **Forms and rules**, with their own properties: `forms.persistence=mongo` (`ec_form`, `ec_form_execution`) and
  `rules.persistence=mongo` (`ec_rule`). These can be on `mongo` whatever `workflow.persistence` is, as long as
  the application configures `spring.mongodb.uri`.

**Before 2.55**, the background jobs that rescue stuck work were incomplete with `workflow.persistence=mongo`: an
expired lock was never passed on, the stalled gauges were not measured, each node ran the batch operations and the
retention purge, and a rate-limited task was lost if its node died while dispatching it. Upgrade if you use locks,
batch operations or several nodes. A start held back by a `startPolicy` was also lost if its node died while
releasing it. After the upgrade, `workflow.lock.lease-ms` applies here too, as with `jpa`.

What `mongo` does not cover:

- **Embedded mode only.** The distributed mode (`workflow.mode=kafka`, sharding) needs `jpa`, and that is a
  design choice rather than a missing piece: there, a command's state change, its outbox rows, its event
  receipt and its idempotency record commit in one relational transaction (Spring's `@Transactional` on the
  JPA transaction manager), the outbox drain and the partition locks rely on row locks (`FOR UPDATE SKIP
  LOCKED`), and the Kafka consumer's offsets follow that transaction. Doing the same on MongoDB would need
  multi-document transactions on a replica set threaded through every use case, for no gain over the
  relational databases the mode already supports (PostgreSQL, MariaDB, Oracle, H2).
- **A start is several writes.** A node that dies between storing the steps of a new process and the process itself
  leaves those steps in `ec_step_execution`, with a `processId` nothing has. They do nothing and the start is made
  again; the retention purge does not remove them.
- **Version history of a definition** (the admin UI's version pages, deploying a version other than the
  latest): MongoDB keeps the latest version of each definition, as memory mode does.
- **Analytics are computed from the stores** on every request, as in memory mode: there are no daily
  rollups (`workflow.analytics.rollup`), which are `jpa` only — fine for thousands of processes, slow for
  millions.

## Kafka (when `workflow.mode=kafka`)

```properties
spring.kafka.bootstrap-servers=localhost:9092
```

### Kafka client security (SASL, TLS)

Besides the Spring Cloud Stream binder, two components build a Kafka client of their own: the
inbound domain-event consumer (`inbound-events-kafka`) and the webhook gateway's producer
(`webhook-gateway`). Both inherit the application's Kafka client settings, so authentication and TLS
configured once reach every client. From lowest to highest precedence:

1. Spring Kafka: `spring.kafka.security.protocol`, `spring.kafka.ssl.*`, `spring.kafka.properties.*`
   and the consumer- or producer-specific `spring.kafka.consumer.*` / `spring.kafka.producer.*`;
2. the binder's `spring.cloud.stream.kafka.binder.configuration.*`, then its
   `consumer-properties.*` / `producer-properties.*`;
3. the client's own map: `workflow.events.consumer.properties.*` or `workflow.webhooks.kafka.properties.*`;
4. what each client needs to work, which nothing overrides — brokers, group id, offset reset, manual
   commits and byte-array deserializers for the consumer; brokers, byte-array serializers, `acks=all`
   and idempotence for the producer (which is never transactional).

```properties
spring.kafka.security.protocol=SASL_SSL
spring.kafka.properties.sasl.mechanism=SCRAM-SHA-512
spring.kafka.properties.sasl.jaas.config=org.apache.kafka.common.security.scram.ScramLoginModule required username="${KAFKA_USER}" password="${KAFKA_PASSWORD}";
spring.kafka.ssl.trust-store-location=file:/etc/kafka/truststore.p12
spring.kafka.ssl.trust-store-password=${KAFKA_TRUSTSTORE_PASSWORD}
spring.kafka.ssl.trust-store-type=PKCS12
```

Settings given only as `spring.cloud.stream.kafka.binder.configuration.*` (the binder's own way) are
inherited too. As environment variables: `SPRING_KAFKA_SECURITY_PROTOCOL=SASL_SSL`,
`SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=…`; a key such as `sasl.jaas.config` is safest set in a
properties file or a `SPRING_APPLICATION_JSON`, since relaxed binding lower-cases and re-dots env-var names.

### Topic bindings

**The engine wires its own.** Destinations, a group per binding and `batch-mode` for both consumers
arrive as defaults, at the lowest precedence — set any of them yourself and yours wins. What is
left to the application is the list of functions it composes, because only it knows whether a
worker or the forms engine is on the classpath too:

```properties
spring.cloud.function.definition=consumeOutbox;consumeUpstream

# Auto-create topics (dev/test only)
spring.cloud.stream.kafka.binder.auto-create-topics=true
```

With `worker-kafka` on the classpath, `consumeWorkerEvent` is **appended** to that list for you
(merged with whatever the application declares), and its inbound group defaults to
`${spring.application.name:eventconductor-worker}` — so the worker's group follows the
application name unless you set one.

:::caution[Don't drop `batch-mode` if you wire the bindings yourself]
The engine's consumers take a **batch** — `Consumer<Message<List<DomainEvent>>>` — because a poll
batch is committed as one transaction per process. A binding without `batch-mode` delivers one
unconverted record, so the payload arrives as a `byte[]` and the first event dies with
`ClassCastException: class [B cannot be cast to class java.util.List`; retries exhaust and the
outbox is dead-lettered event by event.

And give each consumer **its own group**. A group whose members subscribe to different topics is
assigned per topic by the default range assignor, and with mixed subscriptions it leaves
partitions with no consumer at all — messages nobody reads, processes that never move.
:::

These are what the defaults set, if you need to name them explicitly:

```properties
# Outbox topic (internal domain events)
spring.cloud.stream.bindings.consumeOutbox-in-0.destination=outbox
spring.cloud.stream.bindings.consumeOutbox-in-0.group=orchestrator-outbox
spring.cloud.stream.bindings.consumeOutbox-in-0.consumer.batch-mode=true
spring.cloud.stream.bindings.outbox.destination=outbox

# Upstream topic (integration events from external services)
spring.cloud.stream.bindings.consumeUpstream-in-0.destination=upstream
spring.cloud.stream.bindings.consumeUpstream-in-0.group=orchestrator-upstream
spring.cloud.stream.bindings.consumeUpstream-in-0.consumer.batch-mode=true
spring.cloud.stream.bindings.upstream.destination=upstream

# Downstream topic (task execution requests to workers) — the worker's own binding, from worker-kafka
spring.cloud.stream.bindings.consumeWorkerEvent-in-0.destination=downstream
spring.cloud.stream.bindings.consumeWorkerEvent-in-0.group=${spring.application.name:eventconductor-worker}
spring.cloud.stream.bindings.downstream.destination=downstream

# Where events the engine can never process are parked
spring.cloud.stream.bindings.deadLetter.destination=dead-letter
```

### Consumer redelivery (`workflow.consumer.retry.*`)

A Kafka consumer that fails with a **retryable** error — an optimistic-lock conflict or a deadlock between two consumers writing the same process, the database or the broker being away, or a database that takes no writes for now because it is read-only or out of space — has the record redelivered with exponential back-off, **without limit**, until it succeeds. It is never discarded and its offset is not committed until it has been processed, or deliberately parked on the `dead-letter` topic. Only a failure that will fail the same way forever (a defective event, a record that cannot be converted) is parked. Batches are retried from the failed record: the records before it are committed, so a conflict on one process does not redo the whole poll.

The engine names this error handler on every one of its consumer bindings (`consumeOutbox-in-0`, `consumeUpstream-in-0`, `consumeMessages-in-0`) itself, with `spring.cloud.stream.kafka.bindings.<binding>.consumer.common-error-handler-bean-name=eventconductorEngineErrorHandler` and `spring.cloud.stream.bindings.<binding>.consumer.max-attempts=1` (so the binder's own in-memory retry, which ends in a discard, is not in front of it). Both are lowest-precedence defaults: an application that names its own handler still wins.

| Property | Default | Description |
|---|---|---|
| `workflow.consumer.retry.initial-interval` | `100ms` | First pause before a failed record is redelivered |
| `workflow.consumer.retry.multiplier` | `2.0` | Growth of the pause from one attempt to the next |
| `workflow.consumer.retry.max-interval` | `10s` | Longest pause; an outage is retried at this rate for as long as it lasts |
| `workflow.consumer.retry.max-attempts` | `0` | `0` = no limit. A positive value bounds the deliveries of one record, after which it is parked on `dead-letter` (never discarded) — for operators who prefer a dead letter to a partition stalled behind a failure that will not clear |
| `workflow.consumer.retry.warn-after` | `10` | A record still failing after this many attempts is logged at WARN, and again every this many attempts |

Each redelivery is counted in `eventconductor.events.redelivered` (tags `topic`, `cause`) — see [Observability](/reference/observability/). The same behaviour, with the same properties under `eventconductor.worker.consumer.retry.*`, applies to every consumer that answers tasks — `consumeWorkerEvent-in-0` (`worker-kafka`, the standalone, HTTP and LLM workers), `consumeWorkerEventForRuleRuntime-in-0` (rule runtime) and `consumeWorkerEventForFormsEngine-in-0` (forms engine), whose handler `eventconductorWorkerErrorHandler` comes from the `shared` module: a task whose reply the broker refused is redelivered rather than committed unanswered, counted in `eventconductor.worker.tasks.redelivered`. `eventconductor.worker.consumer.ack-mode` (default `RECORD`) is when the first two commit: after each task, so a worker that dies repeats at most the one each consumer thread had in hand, or with `BATCH` once per poll (up to 500 tasks), as up to 2.60.0. For one binding only, set `spring.cloud.stream.kafka.bindings.<binding>.consumer.ack-mode`; a binding in `batch-mode` is left alone. The projector's consumer uses `projector.consumer.retry.*`. The inbound domain-event consumer keeps its own fixed back-off (`workflow.events.consumer.retry-backoff`), also unlimited.

### Topics that cannot be written to

A definition can name a topic (a step's `topic`) and the configuration another (`workflow.events.destinations.<name>.topic`).
Where only the administrators create topics (`spring.cloud.stream.kafka.binder.auto-create-topics=false`) or there are
ACLs, one of them can be missing or closed to the engine. It does not hold up the other processes:

- The engine asks the brokers for such a topic before its first send to it, for a second at most.
- When the brokers answer that it does not exist, or that the engine may not write to it, and they still say so after
  `workflow.kafka.unreachable-topic-grace`, the step fails with `TASK_NOT_DELIVERABLE` (`EVENT_DESTINATION` for a `PUBLISH_EVENT`).
  It is a final failure: create the topic or correct the ACL, and retry the step. Until the grace is over it is asked for
  again, so a topic created a moment ago gets its task.
- A broker that is down or does not answer is not that case: the task waits for it, without limit.
- The engine's own topics (`outbox`, `upstream`, `dead-letter`…) are not in this case either: without them nothing works,
  and what is to be sent waits.

| Property | Default | Description |
|---|---|---|
| `workflow.kafka.unreachable-topic-grace` | `5s` | How long the brokers must go on refusing a topic before what is sent to it fails for good. Raise it if your topics or ACLs take longer to reach every broker; the partition of the refused task waits meanwhile. |

With `auto-create-topics=true`, the default, a missing topic is created on the first send, as always. The engine does not
ask for topics either when the binder has several clusters (`spring.cloud.stream.binders.*`); an ACL that refuses a
write is still told apart. With `workflow.consumer.retry.max-attempts` set, leave it enough attempts to outlast the grace.

### Startup resilience (broker down at startup)

An application starts without a broker. It waits for it `workflow.kafka.startup-wait` (default `10s`) and then goes on; its consumers are bound in the background as soon as the broker answers. `0` waits for every consumer in turn, as before 2.58.3.

While the broker is away:

- Liveness and readiness are `UP`: the consoles and the REST API work, and in the engine what is to be sent waits in the outbox.
- `/actuator/health` is `DOWN` through its `binders` component. It gives the broker 5 s to answer (`spring.cloud.stream.kafka.binder.health-timeout`).
- The logger `org.apache.kafka.clients.admin.internals.AdminMetadataManager` is at `WARN`: at `INFO` it repeats one line about a thousand times a second.

The standalone apps also set the following, so that each attempt to bind a consumer gives up soon and is repeated:

```properties
# Retry failed bindings every 10 s so consumers bind once the broker becomes available
spring.cloud.stream.bindingRetryInterval=10

# Bound the broker-provisioning admin timeout (Kafka default is 120 s).
# Kafka requires default.api.timeout.ms >= request.timeout.ms.
spring.cloud.stream.kafka.binder.configuration.default.api.timeout.ms=15000
spring.cloud.stream.kafka.binder.configuration.request.timeout.ms=10000
```

## Sharding (advanced, opt-in)

Run the engine as **N shared-nothing shards** to scale writes past a single database, with shards added
and removed **hot**. Entirely opt-in and off by default — a single-cluster deployment is unchanged and
never touches any of this. Design and deployment: `k8s/scale/sharded/README.md` and
`k8s/reliability/ELASTIC-SHARDING-DESIGN.md` in the benchmark module.

| Property | Values | Default | Description |
|---|---|---|---|
| `workflow.sharding.enabled` | `true` \| `false` | `false` | Master switch. On: `MessageReceived` routes to a shared `messages` topic every shard consumes (cross-shard `SEND_MESSAGE`→`WAIT_FOR_MESSAGE`), and operator commands (retry/cancel/pause/resume) route to the shard that owns the process. Off: messages and commands go through this shard's own `upstream` exactly as before |
| `workflow.sharding.shard-id` | string | — | This shard's id. Stamped on every `ProcessStatusChanged` (so the read-model row records where the process lives — the lookup command routing and ingress idempotency use). Leave unset when not sharded |
| `workflow.sharding.active-shards` | csv | — | Static list of active shard ids the ingress router places new processes across (round-robin). Overridden by `registry-file` when set |
| `workflow.sharding.registry-file` | path | — | Path to a file listing the active shard ids (comma/newline separated, `#` comments). Re-read on an interval, so editing it — in Kubernetes, a mounted ConfigMap — scales the fleet hot, no restart. Keeps the last good list when the file cannot be read or names no shard, with a warning. When set, it is the active-shard source instead of `active-shards` |
| `workflow.sharding.retired-shards` | csv | — | Ids of the shards that were taken down and are not coming back. Only from one of these, and only when it is not active, can a business key move to another shard, once the process index confirms that what it started has ended. See [Retiring a shard](/guides/sharding/#retiring-a-shard-in-order) |
| `workflow.sharding.registry-refresh-ms` | ms | `5000` | How often `registry-file` is re-read |
| `workflow.sharding.placement.datasource.url` / `.username` / `.password` / `.pool-size` | | — / — / — / `4` | The database holding the **placement claims** — which shard each business key is placed on, decided once and synchronously before the creation is published. Usually the same database as the read model, separate pool (this one must be writable). **Setting the URL is what switches the claim on**; without it the ingress router falls back to the eventually-consistent read model and the engine warns at startup that a redelivered creation can be placed a second time. See [placement](/guides/process-index/#placement-the-synchronous-half) |
| `workflow.sharding.placement.required` | `true` \| `false` | `false` | On: with sharding on and no placement database configured, the engine refuses to start instead of warning |
| `workflow.sharding.message-routing.enabled` | `true` \| `false` | `false` | **Experimental.** Sends a message to the shards subscribed to it, instead of broadcasting it to every shard. Needs the placement database, which also holds the subscriptions. There is a case in which a message misses a step that the broadcast reaches: [Reliability](/guides/reliability/#sharded-message-routing-is-experimental) |
| `workflow.sharding.message-routing.filter.enabled` | `true` \| `false` | `false` | **No longer has any effect**; on, the engine warns at startup. It made a shard with several pods discard messages that a step was waiting for. `workflow.sharding.message-routing.filter.false-positive-rate` and `.expected-waiters` have none either |

Each shard is the stock engine re-pointed by config: its own `DB_URL`, per-shard Kafka bindings
(`upstream-<i>`/`downstream-<i>`/`outbox-<i>`/`dead-letter-<i>` via `spring.cloud.stream.bindings.*.destination`),
**consumer groups of its own** (`spring.cloud.stream.bindings.*.group`, [why](/guides/sharding/#consumer-groups-one-set-per-shard)),
and two shared topics — `messages`, consumed under a **per-shard consumer group** so every shard sees
every message, and `process-index`, produced to by every shard and consumed by the projector under
**one** group. See the sharded manifests for the full set of overrides.

## Complete configurations by mode

### Mode: embedded + memory (no external dependencies)

```properties
workflow.mode=embedded
workflow.persistence=memory
```

Kafka and JPA autoconfiguration are excluded automatically — no `spring.autoconfigure.exclude` needed.

### Mode: embedded + mongo

```properties
workflow.mode=embedded
workflow.persistence=mongo
spring.mongodb.uri=mongodb://localhost:27017/workflow
```

Needs `spring-boot-starter-data-mongodb` on the classpath. Kafka and JPA autoconfiguration are excluded automatically. See *MongoDB*.

### Mode: embedded + jpa (PostgreSQL, MariaDB, Oracle or H2)

```properties
workflow.mode=embedded
workflow.persistence=jpa

spring.datasource.url=jdbc:postgresql://localhost:5432/workflow
spring.datasource.username=workflow
spring.datasource.password=secret
spring.jpa.hibernate.ddl-auto=update
```

Kafka autoconfiguration is excluded automatically. Workflow definitions placed in `classpath:/workflows/` are imported into the database at startup.

### Mode: kafka + jpa (full distributed; PostgreSQL, MariaDB or Oracle)

```properties
workflow.mode=kafka
workflow.persistence=jpa

spring.datasource.url=jdbc:postgresql://localhost:5432/workflow
spring.datasource.username=workflow
spring.datasource.password=secret
spring.jpa.hibernate.ddl-auto=update

spring.kafka.bootstrap-servers=localhost:9092

# The engine's own bindings (destinations, a group each, batch-mode) come as defaults;
# worker-kafka appends consumeWorkerEvent and names its group after spring.application.name.
spring.cloud.function.definition=consumeOutbox;consumeUpstream
spring.cloud.stream.kafka.binder.auto-create-topics=true
```

## Observability

Metrics (Micrometer/Prometheus) and distributed tracing (OpenTelemetry/OTLP), including the meter
catalogue for every engine and how to enable Prometheus scraping and OTLP export, are documented on
the dedicated [Observability](/reference/observability/) page.

## HTTP security

**The engine's REST API** (`/workflow/api/**`: [processes](/reference/processes-rest-api/), messages, events, triggers, schedules, sync invocations) lets a request in when:

1. `workflow.message-api.api-key` is set and the `X-Api-Key` header matches it; or
2. no key is set and a Spring Security filter chain of the application covers the request (its `securityMatcher` matches; the request has passed the application's own authentication — the standalone apps below); or
3. no key is set and `workflow.message-api.allow-anonymous=true`.

Otherwise it answers `401`. Since 2.27.0: before, an engine embedded in an application without Spring Security and without a key answered anybody who could reach the port. At startup the engine logs which of the three applies. A request that no filter chain matches is refused even when the application has chains for other paths (until 2.56.1 any chain counted). A filter chain that permits everything (for instance `eventconductor.security.enabled=false` in the standalone apps) counts as protection — set a key if such an engine is reachable on a network.

Calling it from outside: send `X-Api-Key` when the engine has a key; against the standalone orchestrator (Spring Security, no key) send its HTTP Basic credentials (`eventconductor.security.user` / `.password`) instead.

**The consoles** — the admin UI (`/_workflow`, `/_workflow-admin`, `/_rules`, `/_forms…`, and every other Mateu UI in an application that mounts one of them, since the engine's menus and pages can be mounted in any of them), the MCP endpoints (Mateu's `/mateu/mcp`, and a Spring AI MCP server exposing the engine's tools), the rule-read endpoints (`GET /rules`, `GET /rules/{id}`) and the task-project downloads (`/eventconductor/tasks/{group}/*.zip`) — follow the same rule **without the api key**, which a browser cannot send. A request comes in when:

1. a Spring Security filter chain of the application covers the request; or
2. `workflow.message-api.allow-anonymous=true`; or
3. for the MCP endpoints only, it carries a bearer token the engine verified itself (`workflow.security.jwt.*`).

Otherwise it answers `403`, with a page (or a JSON body) that tells the operator what to do. Since 2.28.0: before, an application without Spring Security served them to anyone who could reach the port. The check is made on the handler Spring MVC resolved for the request, not on its path, so no spelling of a URL (encoded characters, `;parameters`, a UI mounted at the application's root) gets past it; the application's own endpoints, the actuator and static resources are not touched, and an application without a console (a worker with Mateu pages of its own) keeps its UIs as they were. The startup line of the engine says how the API and the consoles are protected.

**Browser security headers** (`workflow.security.headers.*`, since 2.53.0). Every servlet application that carries an EventConductor module — the engine, the consoles, the forms app — adds these headers to each response, unless the application already set the header itself:

| Property | Default | Header |
|---|---|---|
| `workflow.security.headers.enabled` | `true` | All of them off with `false` |
| `workflow.security.headers.content-security-policy` | `default-src 'self'; script-src 'self'{script-sources}; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob: https:; font-src 'self' data:; connect-src 'self'; worker-src 'self' blob:; manifest-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'; frame-ancestors {frame-ancestors}` | `Content-Security-Policy`. `{script-sources}` becomes the origins of the `https://` modules registered under `forms.web-components`, so those web components load and no other script does. Inline styles stay allowed (the UI components set them); inline and `eval`'d scripts do not |
| `workflow.security.headers.extra-script-sources` | — | More script origins, space separated |
| `workflow.security.headers.frame-ancestors` | `'self'` | Who may frame the pages (CSP `frame-ancestors`). The IDE plugins draw the graph from their own bundled files and do not frame the server |
| `workflow.security.headers.frame-options` | `SAMEORIGIN` | `X-Frame-Options`, for older browsers. Blank it when `frame-ancestors` allows other sites |
| `workflow.security.headers.permissions-policy` | camera, microphone, geolocation, payment, USB and motion sensors off | `Permissions-Policy` |
| `workflow.security.headers.referrer-policy` | `strict-origin-when-cross-origin` | `Referrer-Policy` |
| `workflow.security.headers.content-type-options` | `nosniff` | `X-Content-Type-Options` |
| `workflow.security.headers.cross-origin-opener-policy` | `same-origin` | `Cross-Origin-Opener-Policy` |
| `workflow.security.headers.cross-origin-resource-policy` | `same-site` | `Cross-Origin-Resource-Policy` |

A blank value leaves that header out. `Cross-Origin-Embedder-Policy` is not sent: `require-corp` would block the `https:` images of forms and Markdown and any cross-origin web component that does not opt in.

**Mounting the admin UI.** The consoles are the beans in `io.mateu.workflow.infra.in.ui` (pages, adapters and the controllers Mateu generates for them). Whether an application has them depends on two things:

- **Mounted by a scan.** A `@SpringBootApplication` in a package under `io.mateu.workflow` — every standalone app — scans them with everything else. `@WorkflowEmbeddedApplication`, `@FormsEmbeddedApplication` and `@RulesEmbeddedApplication` leave them out on purpose, so a headless or in-memory app never loads them; an embedded application that shows the UI (its own `@UI` mounts `WorkflowMenu`, `FormsMenu` or `RulesMenu`) adds **`@EnableWorkflowUi`** beside the embedded annotation (since 2.28.0: until then Mateu's own scan of all of `io.mateu` swept them in, wanted or not).
- **Needs JPA.** The console reads the engine's tables, so it needs `workflow.persistence=jpa` and `spring-boot-starter-data-jpa` (with `@EnableJpaRepositories` / `@AutoConfigurationPackage` on `io.mateu.workflow.infra.out.persistence` in an embedded application); `@EnableWorkflowUi` in a memory-persistence application fails at startup (`NoClassDefFoundError: JpaRepository`). Its frontend ships inside the engine: no Vaadin dependency, no frontend build. See the [Quick Start](/guides/quickstart/#the-admin-console).
- **Removed by `workflow.ui.enabled=false`.** However they were mounted — scan or `@EnableWorkflowUi` — the property drops them before any is created. It wins over the annotation, so one image can ship the UI and a deployment can still turn it off.

Mounted either way, they sit behind the access rule above: the check is made on the resolved handler, so `@EnableWorkflowUi` changes what is mounted, never who may reach it.

| Property | Type | Default | Description |
|---|---|---|---|
| `workflow.ui.enabled` | boolean | `true` | Mount the admin UI. `false` drops every console bean the EventConductor modules contribute (`io.mateu.workflow.infra.in.ui`: the workflow, workflow-admin, rules and forms consoles and the task-project zips) before it is created, so those routes answer `404` — also when `@EnableWorkflowUi` mounted them. An application whose own Mateu UI mounts `WorkflowMenu` must drop that too |
| `workflow.ui.locale` | string | `en` | The language the console is drawn in, a BCP 47 tag. The engine's pages are written in English; this makes Mateu's own words on them (the *New* button, the search box, confirmations, toasts) match, instead of following the browser's `Accept-Language`. `auto` follows the browser, as before 2.41. An application that declares its own Mateu `Translator` keeps deciding the language (and translating) |

The MCP server is the application's (the `spring-ai-starter-mcp-server-webmvc` starter and the `ToolCallbackProvider` it registers), so it is switched off with Spring AI's own `spring.ai.mcp.server.enabled=false`.

The standalone apps protect their HTTP endpoints (UI, REST, actuator) with basic authentication, configured via `eventconductor.security.*`:

| Property | Env variable | Default | Description |
|---|---|---|---|
| `eventconductor.security.enabled` | `SECURITY_ENABLED` | `true` | Master switch for HTTP security. `false` permits every request, the startup log warns that the consoles are open: only for an isolated deployment or behind a gateway that authenticates |
| `eventconductor.security.user` | `SECURITY_USER` | `admin` | Username |
| `eventconductor.security.password` | `SECURITY_PASSWORD` | *(blank)* | Password. If left blank, a random password is generated at startup and — since 2.28.0 — **not** shown, so nobody can log in: set it |
| `eventconductor.security.users.<name>.password` | — | — | An extra Basic user (orchestrator app): a **BCrypt hash** (`{bcrypt}$2a$10$…`); a clear password is refused at startup |
| `eventconductor.security.users.<name>.roles` | — | — | That user's roles, e.g. `eventconductor-deployer` for `workflow.deployment.required-roles` |
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` / `.jwk-set-uri` | — | — | Set either and the orchestrator app also accepts OAuth2 bearer tokens (JWT): scopes from `scope`/`scp`, roles from `workflow.security.claims.roles` |

### People and permissions from Modux Access

The orchestrator image can take the permissions of people from [Modux Access](https://github.com/miguelperezcolom/modux-access),
each one granted for one installation, `ec:bookings`, or for all, `*`. It is what the
[console of several installations](https://github.com/miguelperezcolom/eventconductor-console) needs.

| Property | Env variable | Default | Description |
|---|---|---|---|
| `workflow.modux-access.installation` | `WORKFLOW_MODUXACCESS_INSTALLATION` | — | The name of this installation in the grants: lower-case letters, digits, `-` and `_`. Setting it turns this on. All the shards of an installation have the same one |
| `workflow.modux-access.jwk-set-uri` | `WORKFLOW_MODUXACCESS_JWKSETURI` | — | The public keys of the gateway: `https://<gateway>/.well-known/permissions/jwks.json` |
| `workflow.modux-access.issuer` | `WORKFLOW_MODUXACCESS_ISSUER` | — | The issuer of the gateway's tokens |
| `workflow.modux-access.audience` | `WORKFLOW_MODUXACCESS_AUDIENCE` | `eventconductor` | The audience of the gateway's route to this installation or to the console |

With a token of that issuer, each request to `/workflow/api/processes` needs its permission of the context `processes`:

| Permission | Requests |
|---|---|
| `view` | `GET` of the list, of a process with its variables (the sensitive ones masked), of its steps and of its log |
| `start` | `POST` to start a process |
| `cancel`, `pause`, `resume`, `retry`, `restart` | `POST` of that operation |

Everything else is refused to those tokens, the web console included. The other ways in stay as they are: HTTP Basic, API keys
and the tokens of your identity provider. The tokens carry no roles, so a definition that requires roles refuses them. Leave
`workflow.message-api.api-key` unset: with it, the API asks for the key as well, which the console does not send.

## Docker / environment variables

The standalone images are fully configured via environment variables. All variables have defaults so only values that differ from the defaults need to be set. Note that `apps/docker-compose.yml` overrides several of them (it sets `SERVER_PORT=8080` inside each container and the compose Postgres credentials `workflow`/`secret`).

### orchestrator-standalone-app

| Variable | Default | Maps to |
|---|---|---|
| `SERVER_PORT` | `8105` | `server.port` |
| `WORKFLOW_MODE` | `kafka` | `workflow.mode` |
| `WORKFLOW_PERSISTENCE` | `jpa` | `workflow.persistence` |
| `DB_URL` | `jdbc:postgresql://127.0.0.1:5432/workflow` | `spring.datasource.url` |
| `DB_USERNAME` | `user_app` | `spring.datasource.username` |
| `DB_PASSWORD` | — (no default: set it) | `spring.datasource.password` |
| `DB_DRIVER` | `org.postgresql.Driver` | `spring.datasource.driver-class-name` |
| `JPA_DIALECT` | `org.hibernate.dialect.PostgreSQLDialect` | `spring.jpa.database-platform` |
| `DDL_AUTO` | `update` | `spring.jpa.hibernate.ddl-auto` |
| `FLYWAY_ENABLED` | `true` | `workflow.schema.enabled` |
| `FLYWAY_TABLE` | `flyway_schema_history` | `workflow.schema.table` |
| `DB_POOL_SIZE` | `16` | `spring.datasource.hikari.maximum-pool-size` |
| `DB_CONNECTION_TIMEOUT` | `20000` | `spring.datasource.hikari.connection-timeout` (ms) |
| `KAFKA_BROKERS` | `localhost:9092` | `spring.cloud.stream.kafka.binder.brokers` |
| `KAFKA_CONCURRENCY` | `3` | Consumer threads per pod on each consumer binding |
| `KAFKA_MIN_PARTITIONS` | `6` | `spring.cloud.stream.kafka.binder.min-partition-count` |
| `BUILTIN_WORKER_TOPICS` | `http-calls,llm-calls,event-publications` | The topics the orchestrator's built-in workers (HTTP_CALL, LLM_CALL, PUBLISH_EVENT) consume, binding `consumeWorkerEvent`, group `orchestrator-builtin-workers`. Take a topic out when a standalone worker serves it, and turn the built-in one off (`WORKFLOW_HTTP_ENABLED` / `WORKFLOW_LLM_ENABLED` / `WORKFLOW_EVENTS_WORKER_ENABLED=false`) — two groups on one topic run every task twice |
| `BUILTIN_WORKERS_START_OFFSET` | `earliest` | Where that group starts on a topic it has not consumed yet. Set `latest` for the rollout that moves a topic from a standalone worker onto the orchestrator, or the retained tasks are run again |
| `DEFAULT_STEP_TIMEOUT_MS` | `0` (off) | `workflow.default-step-timeout-ms` — fallback deadline for ACTION, RULE, HTTP_CALL, LLM_CALL and PUBLISH_EVENT steps that declare none |
| `STALLED_STEP_AFTER_MS` | `900000` | `workflow.stalled-step-after-ms` — how long a live step with no deadline may wait before `eventconductor.steps.stalled` counts it |
| `SECURITY_ENABLED` | `true` | `eventconductor.security.enabled` |
| `SECURITY_USER` | `admin` | `eventconductor.security.user` |
| `SECURITY_PASSWORD` | *(blank)* | `eventconductor.security.password` |
| `TRACING_SAMPLING` | `0.0` | `management.tracing.sampling.probability` |
| `OTLP_TRACING_ENDPOINT` | `http://localhost:4318/v1/traces` | `management.opentelemetry.tracing.export.otlp.endpoint` |
| `OTLP_METRICS_ENABLED` | `false` | `management.otlp.metrics.export.enabled` — push metrics to a collector as well as exposing them for scraping |
| `OTLP_METRICS_ENDPOINT` | `http://localhost:4318/v1/metrics` | `management.otlp.metrics.export.url` |
| `OTLP_METRICS_INTERVAL` | `60s` | `management.otlp.metrics.export.step` |

### forms-standalone-app

| Variable | Default | Maps to |
|---|---|---|
| `SERVER_PORT` | `8106` | `server.port` |
| `WORKFLOW_MODE` | `kafka` | `workflow.mode` |
| `WORKFLOW_PERSISTENCE` | `jpa` | `workflow.persistence` |
| `DB_URL` | `jdbc:postgresql://127.0.0.1:5432/workflow` | `spring.datasource.url` |
| `DB_USERNAME` | `user_app` | `spring.datasource.username` |
| `DB_PASSWORD` | — (no default: set it) | `spring.datasource.password` |
| `DB_DRIVER` | `org.postgresql.Driver` | `spring.datasource.driver-class-name` |
| `JPA_DIALECT` | `org.hibernate.dialect.PostgreSQLDialect` | `spring.jpa.database-platform` |
| `DDL_AUTO` | `update` | `spring.jpa.hibernate.ddl-auto` |
| `FLYWAY_ENABLED` | `true` | `forms.schema.enabled` |
| `FLYWAY_TABLE` | `flyway_schema_history_forms` | `forms.schema.table` |
| `DB_POOL_SIZE` | `16` | `spring.datasource.hikari.maximum-pool-size` |
| `DB_CONNECTION_TIMEOUT` | `20000` | `spring.datasource.hikari.connection-timeout` (ms) |
| `KAFKA_BROKERS` | `localhost:9092` | `spring.cloud.stream.kafka.binder.brokers` |
| `SECURITY_ENABLED` | `true` | `eventconductor.security.enabled` |
| `SECURITY_USER` | `admin` | `eventconductor.security.user` |
| `SECURITY_PASSWORD` | *(blank)* | `eventconductor.security.password` |
| `TRACING_SAMPLING` | `0.0` | `management.tracing.sampling.probability` |
| `OTLP_TRACING_ENDPOINT` | `http://localhost:4318/v1/traces` | `management.opentelemetry.tracing.export.otlp.endpoint` |
| `OTLP_METRICS_ENABLED` | `false` | `management.otlp.metrics.export.enabled` — push metrics to a collector as well as exposing them for scraping |
| `OTLP_METRICS_ENDPOINT` | `http://localhost:4318/v1/metrics` | `management.otlp.metrics.export.url` |
| `OTLP_METRICS_INTERVAL` | `60s` | `management.otlp.metrics.export.step` |

The **rule-standalone-app** follows the same variable set with `SERVER_PORT` defaulting to `8107`, plus `RULES_PERSISTENCE` (`jpa`), `RULES_GRPC_ENABLED` (`false` since 2.28.0: the gRPC read API is plaintext and unauthenticated — enable it only behind mTLS/a network policy) and `RULES_GRPC_PORT` (`9090`).

### Switching databases via environment variables

To use MariaDB instead of PostgreSQL, override the three DB-related variables (the images carry the driver and Flyway's MariaDB support, and already run `READ COMMITTED`):

```shell
DB_URL=jdbc:mariadb://db:3306/workflow
DB_DRIVER=org.mariadb.jdbc.Driver
JPA_DIALECT=org.hibernate.dialect.MariaDBDialect
DDL_AUTO=validate
```

For Oracle (remember the `DBMS_LOCK` grant prerequisite):

```shell
DB_URL=jdbc:oracle:thin:@//db:1521/FREEPDB1
DB_DRIVER=oracle.jdbc.OracleDriver
JPA_DIALECT=org.hibernate.dialect.OracleDialect
DDL_AUTO=none
```

## ia-agent-service configuration

See [ia-agent-service](/guides/ia-agent-service/) for the full `application.yaml` reference.

Key environment variables:

| Variable | Description |
|---|---|
| `ANTHROPIC_API_KEY` | Anthropic API key (required) |
