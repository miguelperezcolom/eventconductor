# Gotchas, validation errors, upgrades, modes

## Embedded app and Java API traps (2.49)

- **Two `Variable` types.** `io.mateu.workflow.dtos.Variable` for events (`ProcessCreationRequested`,
  `TaskExecutionRequested`); `io.mateu.workflow.domain.aggregates.Variable` for commands
  (`UpdateStepExecutionCommand`, `CompleteStepManuallyCommand`, `SetProcessVariables…`). The wrong one does not compile.
- **Package names an IDE will not guess**: `ProcessUpstreamEventUseCase` / `ProcessUpstreamEventCommand` in
  `io.mateu.workflow.infra.in.async.processupstreamevent`; `ProcessCreationRequested` in
  `io.mateu.workflow.dtos.events.integration`; `CompleteStepManuallyUseCase` / `Command` in
  `io.mateu.workflow.application.usecases.process.operate`; `@WorkflowEmbeddedApplication` in
  `io.mateu.workflow.autoconfigure`; `TaskHandler`, `TaskRegistration`, `TaskContext`, `TaskFailure` in
  `io.mateu.workflow.worker.api`; the kit in `io.mateu.workflow.test`.
- **`@SpringBootApplication` instead of `@WorkflowEmbeddedApplication`** in embedded mode → engine beans missing.
  The annotation scans `io.mateu.workflow` and the app's own package only: `@Import` a tasks module's
  `@Configuration` (or scan its package) or its handlers are never registered.
- **`builtin-workers` is a pom** — declare it with `<type>pom</type>` or Maven cannot resolve it.
- **USER_TASK without forms-engine** (embedded): the step dispatches task `complete-form`, worker-embedded logs
  `No task handler registered for task 'complete-form'` (expected) and the step stays `PENDING` — that is how your
  own inbox finds and completes it (`CompleteStepManuallyUseCase`, [api.md](api.md#user-tasks-without-forms-engine)).
- **Completing a user task by `formId`** — tests (`completeUserTask`), the runner and `CompleteStepManuallyCommand`
  take the **step** (step id in tests, step-execution id in the use case), not the form.
- **Retries and TIMERs in a running app are not instant**: due steps are picked up by a scan every
  `workflow.timeout-scan-interval-ms` (10 s) on top of the backoff (`workflow.retry.backoff-base-ms` 1 s ×2, max
  60 s, ±20 % jitter), so an `HTTP_CALL` with `retries: 3` against a flaky service takes tens of seconds. For a
  demo lower the scan (`workflow.timeout-scan-interval-ms=1000`); tests and the local runner skip time anyway.
- **An `HTTP_CALL` to `localhost` by absolute `url`** is refused by the HTTP worker's SSRF guard: use a named
  connection (`workflow.http.connections.<name>.base-url=http://localhost:8080/...`, `connection: <name>` + `path`).
- **A topic routed to HTTP workers leaves the in-process handler**: with `workflow.workers.http.topics=greetings`
  the embedded app no longer runs those steps itself; with no remote worker up they wait `PENDING` (by design).
- **Spring Boot 4.2** is the supported line (4.2.0 tested); since 2.44 the engine's environment post-processors use
  `org.springframework.boot.EnvironmentPostProcessor` — move your own off the removed `...boot.env` one.

### Fixed in 2.49 (remove the workarounds)

- `spring-boot-starter-webmvc` is a regular dependency of `workflow-engine`: no need to add it, and no
  `FileNotFoundException: jakarta/servlet/Filter.class`. Headless: `spring.main.web-application-type=none`.
- No `spring-jdbc` with `workflow.persistence=memory` (`TypeNotPresentException: JdbcTemplate` is gone).
- No `EmbeddedTaskExecutor` bean required to start: without one, ACTION steps wait `PENDING` and a log line says
  how to serve them.
- Up to 2.48 keep those three workarounds (webmvc + spring-jdbc dependencies, a worker-embedded or executor bean).

## Definition mistakes

- **Missing `name` on a step** — the schema requires `id`, `type` AND `name` on every step (the Maven
  plugin and the engine's import refuse the file). Unknown keys are refused too (`retires: 3` fails).
- **Two `START`s** — at most one START per definition; branch after it with a FORK.
- **A step with no way in** — every non-START step needs a precondition, except a compensation step
  and a `WAIT_FOR_MESSAGE` that begins a flow.
- **Array order means nothing** — steps run by preconditions; all eligible steps run concurrently.
  `parallel` is ignored.
- **Cycles** — rejected; use `repeat` (one step) or `loopBack` (a section).
- **Non-idempotent compensations** — a step cancelled mid-flight whose work completes later is
  compensated, possibly without the id its create returned: compensate by a business key, accept 404.
- **Expecting cancel to undo** — an operator cancel (REST/console/CANCEL batch) only cancels, children
  included; nothing is compensated. Only when the *engine* cuts a running child short (parent rollback,
  `failFast` forEach, `compensateLosers`/`compensateAbandoned`) does the child roll itself back.
- **Double undo of a sub-process** — a child cut short undoes its own steps; the parent's
  `compensationStepId` runs only for a child that had already completed. Don't also undo the child's
  work in the parent's compensation for the cut-short case.
- **`compensateLosers` / `compensateAbandoned` / `compensate` elsewhere** — only on an XOR `JOIN` / an
  `END` / an `END`; refused on any other step, and `compensate` is refused beside `compensateAbandoned`.
- **Failing on purpose to undo** — don't make a step fail (or a fake worker throw) to get a rollback
  for a business decision ("the guest cancelled"): end that branch with `END` `compensate: true`. It
  reads as a decision, not an incident, and is not counted as a failed process.
- **AND-JOIN after a CHOICE or guarded branch** — the branches not taken never complete, the JOIN never
  fires, and the process completes implicitly, cancelling everything after it. Use `joinType: XOR`
  after a CHOICE; the plugin warns about JOINs on guarded steps.
- **CHOICE without a default** — if no guard holds, no branch runs. Leave one link unguarded.
- **Guarded chain with no alternative** — a step whose `DISCARD` guard is false is skipped, and so is
  everything that depends on it. `onFalse: WAIT` instead holds the step and keeps the process open.
- **Compensation step with preconditions** — compensation steps must have none (older definitions use
  `preconditionExpression: "false"`; still works). Without `compensable: true` on the step being undone
  nothing is compensated. The failing step itself is never compensated.
- **`onTimeoutStepId` target reachable on the happy path** — guard it with
  `preconditions: [{stepId: <origin>, expression: "false"}]` so only the timeout route reaches it.
- **Request then WAIT_FOR_MESSAGE** — a fast reply arrives before the wait is armed and is dropped
  (messages are not buffered unless the `WAIT_FOR_MESSAGE` declares `buffer`). Use `awaitReply` on the request step (or FORK the wait and the request).
  `messageName`/`correlationExpression` written directly on an HTTP_CALL/PUBLISH_EVENT are ignored (warning).
- **Correlating on an id the other side returns** — choose the correlation id before sending (business key).
- **Business keys are unique across ALL workflows** — include the workflow in trigger keys
  (`booking-onboarding-${data.bookingId}`). Reusing a key needs `businessKeyPolicy`.
- **Variables are strings** — JEXL coerces numbers (`amount > 1000`); structures are JSON text; a template
  leaf that is exactly `${expr}` keeps its type.
- **forEach outputs are not on the process** — read the `output` variable.
- **`maxIterations` is required** on `repeat`/`loopBack`; exceeding any cap fails the step.
- **PROCESS children** get ALL parent variables and return only `outputVariables`; their business key is
  `parent:<stepExecutionId>` — but inside an **inline body** (`steps:`) templates and guards read
  `${businessKey}` as the parent's. Under `forEach` a child also gets `as`/`indexAs`, the item read as
  structure in its templates (`${room.number}`).
- **USER_TASK with forms-engine** needs the form loaded from `forms.directory-import.directories` or git —
  forms are NOT read from the classpath. Embedded: forms-engine in the same app takes the USER_TASK in
  process. Without forms-engine, see the trap above. In tests, `completeUserTask` needs no forms-engine.
- **Secrets in definitions** — literal HTTP credentials, `${secret:}` outside an inline `auth` block, or an
  LLM key in a definition fail validation.
- **A hand-written `EmbeddedTaskExecutor`** replaces worker-embedded's: it receives every task (built-in HTTP/LLM/
  PUBLISH_EVENT/`complete-form` too) and your `TaskHandler`s stop being called. Use `TaskRegistration`s.
- **Reporting with `stepId`** instead of `taskExecutionId` (low-level API) silently does nothing.
- **Non-idempotent handlers** — delivery is at-least-once (lease expiry, redelivery): key side effects on
  `TaskContext.taskExecutionId()`.
- **Throwing in a Kafka worker** instead of replying `ERROR` — use `WorkerReply.failed(…, reason)`.
- **A paused definition still creates instances** (born `PAUSED`); `DISABLE` it to refuse them.

## Common validation errors → fix

Messages from the JSON schema come in the JVM's language (e.g. Spanish `no se encontró la propiedad
requerida 'name'`); set `MAVEN_OPTS=-Duser.language=en` to get English. The engine's own messages are English.

| Message (engine / `mvn eventconductor:validate`) | Fix |
|---|---|
| `/steps/N: required property 'name' not found` (localized) | add `name` to the step |
| `/steps/N: property 'x' is not defined in the schema` (localized) | typo / field on the wrong level (check the schema) |
| `A workflow can have at most one START step, but found N.` | keep one START |
| `Step 'X' has no preconditions and is not a START, a WAIT_FOR_MESSAGE, or another step's compensation — nothing would ever start it.` | add `preconditionStepId` |
| `Step 'X' references unknown precondition step 'Y'.` / `unknown compensation step` | fix the id |
| `Duplicate step id 'X'.` | rename |
| `START step 'X' cannot have preconditions.` | remove them |
| `Timer step 'X' must define a duration, an untilVariable or an until.` | add one (not `0`) |
| `Message step 'X' must define a messageName.` / `a correlationExpression.` | add both (`correlationExpression: businessKey`) |
| `Process step 'X' must define a childWorkflowDefinitionId.` | add it (≠ own id) |
| `Step 'X' declares a deadline, but a <TYPE> step does not wait for anything that could miss it.` | remove `deadline` |
| `HTTP_CALL step 'X' must define exactly one of connection and url.` / `path is only for a connection; put it in the url.` | pick one |
| `retryOn value 'v' is not 4xx, 5xx, io, connect or a status code.` | fix `retryOn` |
| `Step 'X' awaitReply: only an HTTP_CALL or a PUBLISH_EVENT awaits a reply.` | move to a WAIT_FOR_MESSAGE |
| `Step 'X' declares forEach together with awaitReply…` | run a PROCESS per item |
| `Step 'X' loopBack must define maxIterations…` / `goes back to 'Y', which is not upstream of it` | add the cap / point upstream |
| `… must declare exactly one of step, http, process and task.` | one kind per tool |
| `Step 'X' declares both a deadline and an escalation` | keep one |
| `REPLY step 'X' declares more than one of replyVariables, replyExpression and replyTemplate` | keep one |
| `…sync-invocable (syncInvocation.enabled) but no REPLY step…` | add a reachable REPLY |
| `Unterminated ${ at position N` | close the template |
| `'expr' is not a valid cron expression` | Spring cron has 6 fields (`0 0 9 * * *`) |
| `…declares sensitive variables […] but no encryption key is configured` | set `workflow.encryption.keys.<id>` |
| search attribute / correlation / lock / startPolicy key computed from a sensitive variable | use a non-sensitive variable |

## What each mode supports

| | embedded + memory | embedded + jpa | kafka + jpa | sharded (kafka + jpa per shard) |
|---|---|---|---|---|
| use for | tests, local, embedding | single node, durable | multi-pod production | very large scale |
| state survives restart | no | yes | yes | yes |
| definitions from classpath / directory / git | yes | yes (+ versions history) | yes | yes |
| migration to older/other versions | current version only | yes | yes | yes |
| search attributes | computed on read | stored (V48) | stored | per shard |
| batch operations, retention purge | in heap | yes, one node at a time | yes | per shard |
| HTTP workers | yes | yes (`http_task`) | yes | per shard |
| event triggers consumed from Kafka | — (REST/embedded/loopback) | — | needs `inbound-events-kafka` | yes |
| sync invocation across nodes | — | PostgreSQL NOTIFY | PostgreSQL NOTIFY (else polling) | `ON_ANOTHER_SHARD` refusal |

Flyway migrations exist for PostgreSQL/H2 and (since 2.53) MariaDB — add `flyway-mysql`, the driver and `spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED`; Oracle too (`flyway-database-oracle`, `ojdbc11` — not in the standalone images: mount it and set `LOADER_PATH` —, grant `EXECUTE ON SYS.DBMS_LOCK`, `ddl-auto: none`); MySQL is refused. Every database needs `READ COMMITTED` transactions; the engine warns at startup when it gets another isolation.

`workflow.persistence=mongo` (since 2.53, embedded mode only) needs `spring-boot-starter-data-mongodb` and `spring.mongodb.uri` (a standalone server is enough). It behaves like memory mode, durably: API-deployed definitions, the HTTP task queue, polling state and credentials are kept too (latest definition version only, no version history); no kafka mode (by design: it needs one relational transaction per command), no analytics rollups. Forms and rules have their own switch: `forms.persistence=mongo`, `rules.persistence=mongo`.

With jpa always add `flyway-core` (without it the engine warns and runs without indexes).

## Kafka consumer behaviour (since 2.33.1)

- A retryable failure (optimistic-lock conflict, deadlock, DB/broker away) is **redelivered with
  exponential back-off, without limit**, from the failed record; earlier records of the batch are
  committed. Nothing is discarded; only permanently defective records go to `dead-letter`.
- Engine: `workflow.consumer.retry.{initial-interval: 100ms, multiplier: 2.0, max-interval: 10s,
  max-attempts: 0 (=unlimited; >0 parks on dead-letter), warn-after: 10}`. Workers / rule runtime / forms
  engine: `eventconductor.worker.consumer.retry.*`. Projector: `projector.consumer.retry.*`. Inbound
  events: `workflow.events.consumer.retry-backoff`.
- Watch `eventconductor.events.redelivered{topic,cause}` (a trickle is normal under parallel forEach;
  a climbing rate holds a partition) and `eventconductor.worker.tasks.redelivered`.
- Up to 2.32.0 the default batch error handler discarded a batch after 9 instant retries — fan-out
  processes could get stuck with iterations `PENDING`.
- Don't rewire the engine's bindings; if you do: `batch-mode=true` and a distinct group for
  `consumeUpstream-in-0` and `consumeOutbox-in-0`.

## Breaking changes and upgrade notes (2.27 → 2.49)

| Version | What changed | Action |
|---|---|---|
| 2.49.0 | `workflow-engine` depends on `spring-boot-starter-webmvc` (no longer optional) | drop your own webmvc/spring-jdbc workarounds; `spring.main.web-application-type=none` for headless |
| 2.44.0 | Spring Boot 4.2 + Spring Cloud 2026.0; `org.springframework.boot.env.EnvironmentPostProcessor` gone | move to Boot 4.2.x; re-register own post-processors under `org.springframework.boot.EnvironmentPostProcessor` |
| 2.42.0 | `WebhookProvider` → `WebhookDeliveryProvider` | rename in custom webhook providers |
| 2.35.0 | `PUBLISH_EVENT` is a task (`publish-event@1`) | hand-written `EmbeddedTaskExecutor`s must serve it — or use worker-embedded |
| 2.34.0 | `AGENT_CALL` removed | use `AGENT` (`agent: {ref, …}`) |
| 2.27.0 | `${secret:NAME}` resolves only from `workflow.http.secrets.<NAME>` | list secrets, or `workflow.http.secrets-from-environment=true` |
| 2.27.0 | `/workflow/api/**` refuses anonymous (401) | `workflow.message-api.api-key` / Spring Security / `allow-anonymous=true` (dev); webhook gateway `rest` transport needs `ENGINE_API_KEY` |
| 2.27.0 | migrations V43 (analytics), V44 (outbox index, not concurrent) | with `workflow.analytics.rollup=true` stop all 2.26 pods first (Recreate); big outbox: pre-create `idx_outbox_key_status_ts` |
| 2.28.0 | admin UI, MCP, rule reads refuse anonymous (403); `workflow.ui.enabled` | Spring Security or `allow-anonymous=true`; `spring.ai.mcp.server.enabled=false` if unused |
| 2.28.0 | embedded apps mounting the console need `@EnableWorkflowUi` (Mateu no longer scans `io.mateu`) | add it; no `@ComponentScan` on the app class |
| 2.28.0 | HTTP_CALL credentials bound to hosts (`HTTP_FORBIDDEN_AUTH`) | `workflow.http.auth.<name>.hosts`, `allowed-hosts`, or call via a `connection` |
| 2.28.0 | unsigned git-import webhooks refused | set `workflow.git-import.webhook-secret` (and `forms.`/`rules.`/`tasks.` ones) |
| 2.28.0 | standalone apps no longer print a generated admin password | set `SECURITY_PASSWORD` |
| 2.28.0 | rules gRPC off by default | `rules.source=rest`, or `RULES_GRPC_ENABLED=true` behind mTLS |
| 2.28.0 | forms trust a forwarded bearer token only with `workflow.security.trust-forwarded-token=true` | set it on the forms pod behind a verifying gateway |
| 2.28.0 | V45 backfills `process_entity.finished` (row locks), V46 | run in a quiet window |
| 2.28.0 | `TaskExecutionRequested.attempt` / `TaskStatusChanged.attempt` appended | record patterns must add the component |
| 2.29.0 | V47; `maxSuccessfulExecutions`/`defaultMaxStepExecutions` now enforced | check loops against the caps |
| 2.30.0 | V48–V50; incident "Retry all" is an async batch | — |
| 2.31.0 | forms V8; claimed tasks are `ASSIGNED` | **rolling: upgrade forms engines and workers before any definition uses `escalation`**; inbox filters read `ASSIGNED` |
| 2.32.0 | V53; `sensitiveVariables` needs encryption keys; Kafka/HTTP workers get ciphertext unless they share keys | configure `workflow.encryption.*` on engine (and workers that read them) |
| 2.33.0 | V55, V56 (brief exclusive lock per ALTER), V56.1 (concurrent indexes) | busy DB: `lock_timeout` or off-peak |
| 2.33.0 | `TaskExecutionRequested.priority` appended | record patterns add the component |
| 2.33.0 | rolling from 2.32 | **don't import definitions using `CONTINUE_AS_NEW` or a reusing `businessKeyPolicy` until every pod runs 2.33** |
| 2.26.x | own kafka-mode apps using triggers/`onEvent` | add `io.mateu.workflow:inbound-events-kafka` |

General rolling-upgrade order: database migrations run on the first new engine pod; upgrade **forms
engines and workers before engines start emitting new message types**, and **all engine pods before
importing definitions that use new DSL features**.
