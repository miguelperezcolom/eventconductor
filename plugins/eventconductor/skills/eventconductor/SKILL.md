---
name: eventconductor
description: Design, test and operate business processes with EventConductor — the Java/Spring event-driven workflow & saga orchestration engine (io.mateu.workflow, release 2.53). Use when writing a workflow definition (*.ec.yaml steps), choosing a step type or pattern (saga/compensation, human approval, HTTP integration, event-triggered flows, request/response, forEach fan-out, agents, step input/output mappings, process updates), implementing task handlers (TaskHandler + TaskRegistration, in their own module with worker-api, hosted by worker-embedded, worker-kafka or worker-remote over HTTP, or Python HTTP workers), testing definitions with the workflow-test kit (mocked or real handlers), running or debugging one locally with the workflow runner (Run / Debug Workflow Locally), validating with the Maven plugin, calling the engine over REST/MCP/Java, or operating running processes (incidents, retries, batch operations, migration). Triggers on workflow-engine, *.ec.yaml, TaskHandler, TaskRegistration, worker-api, worker-embedded, worker-remote, workflow-runner, eventconductor-runner, Run Workflow Locally, ProcessUpstreamEventUseCase, CompleteStepManuallyUseCase, @EventConductorTest, WorkflowTestRuntime, eventconductor:validate, /workflow/api, START/ACTION/USER_TASK/RULE/TIMER/WAIT_FOR_MESSAGE/HTTP_CALL/LLM_CALL/AGENT/TRANSFORM/PUBLISH_EVENT/REPLY/CHOICE/FORK/JOIN/PROCESS/CONTINUE_AS_NEW/END steps, workflow.mode, workflow.persistence.
---

# EventConductor

A **workflow definition** (YAML or JSON) is the process as data: steps and the preconditions between
them. The engine schedules steps, enforces retries/timeouts/deadlines and runs compensation.
**Business logic lives in stateless workers** (or in built-in steps: HTTP_CALL, LLM_CALL,
PUBLISH_EVENT…). Never hand-roll a state machine, scheduler or retry loop — declare it on the step.

Current release: **2.54.1** (`io.mateu.workflow:*`, one version for every artifact; Spring Boot **4.2.x**,
Java 21) — if Maven Central does not serve it yet, use the newest `<release>` in
`https://repo1.maven.org/maven2/io/mateu/workflow/workflow-engine/maven-metadata.xml`. Since 2.49: the
engine starting with nothing but `workflow-engine` (no webmvc/spring-jdbc additions, no executor bean),
`worker-remote`, the local runner's debugger and the IDE Run/Debug Locally actions. Since 2.50: remote workers over
SSE or gRPC, and `TaskContext.log/resource/variables` while a task runs. Since 2.51: the `worker-archetype`
(a worker service on Spring Boot, plain Java, Micronaut or Quarkus), `RemoteWorkers` (worker-remote without
Spring) and workers that end their long-poll when they stop. Since 2.52: step `groups` (compensate + route on
a failure or timeout in part of the flow), `onErrorStepId` on a compensation, form `output` fields with prefill,
and `namespace` (filter + optional isolation, `workflow.security.namespaces.enabled`). Since 2.53: MariaDB,
Oracle and MongoDB (`workflow.persistence=mongo`, embedded) storage; the process initiator, engine-signed task
assertions, `TaskContext.tokenFor` / `HTTP_CALL` `on-behalf-of` (token exchange), CloudEvents authcontext; form
display elements (`element: header|markdown|notice|image|component|badge|card…`, `row`).

## Workflow for a newcomer

1. **Scaffold** a Spring Boot 4 app with the embedded engine → `eventconductor-scaffold` skill (pom, main class,
   properties, who starts processes, multi-module layout).
2. **Write the definition** in `src/main/resources/workflows/<id>.ec.yaml` → [patterns.md](reference/patterns.md)
   (copy-paste examples), [workflow-definitions.md](reference/workflow-definitions.md) (every field).
3. **Validate** → `mvn eventconductor:validate` (also runs in `mvn verify`).
4. **Try it without the app** → `java -jar eventconductor-runner-<v>.jar <file>.ec.yaml` or the IDE's
   *Run / Debug Workflow Locally* → `eventconductor-run` skill.
5. **Implement the ACTION steps** as `TaskHandler`s registered with `TaskRegistration` beans, in a module of their
   own that depends on `worker-api` only → [workers.md](reference/workers.md).
6. **Test** with `workflow-test` (`@EventConductorTest`: mocks, real handlers, a clock you move) →
   [testing.md](reference/testing.md).
7. **Run** the app (`mvn spring-boot:run`), then move handlers to a **remote worker** (`worker-remote`) or Kafka
   (`worker-kafka`) without changing them → `eventconductor-run`, [workers.md](reference/workers.md).
8. **Call & operate** over REST/MCP/Java (start, messages, user tasks, updates, incidents, batch, migration) →
   [operations.md](reference/operations.md), [api.md](reference/api.md).
9. **Secure** it (API key, Spring Security, HTTP credentials, sensitive variables) → [security.md](reference/security.md).
10. **Before shipping / upgrading** → [gotchas.md](reference/gotchas.md) (traps, validation errors, breaking changes, modes).

## Which step type / pattern?

| You want | Use |
|---|---|
| automated work in your code | `ACTION` + a `TaskHandler` registered under the step id (or `task:` contract id); `topic` routes it to Kafka / HTTP workers |
| say exactly what a worker/form/rule/child gets and returns | step `input:` (name → template) / `output:` (name → JEXL over the result) on ACTION, USER_TASK, RULE, PROCESS |
| call a REST API without a worker | `HTTP_CALL` (`http: {connection, path, …}`; embedded: needs `worker-http` or `builtin-workers`; kafka: the orchestrator serves it) |
| classify / extract / summarize with a model | `LLM_CALL` (`llm: {connection, prompt, …}`; embedded: needs `worker-llm` or `builtin-workers` + a Spring AI provider; kafka: the orchestrator serves it) |
| run a governed agent (tools, RAG, peers) published in the IA catalogue | `AGENT` (`agent: {ref, taskPrompt?, input?, outputVariable}`; the IA runtime serves `agent-calls`) |
| human approval / data entry | `USER_TASK` (`formId`, `assignment`, `escalation`; forms-engine, or your own inbox with `CompleteStepManuallyUseCase` — [api.md](reference/api.md#user-tasks-without-forms-engine)) |
| headings, notices, quotes, badges, cards, images or a web component on a form; fields side by side | form entries with `element:` (shown, never submitted; a `component` with `answer: true` answers); `row:` for side by side; a `component` needs `forms.web-components.<tag>` — [patterns.md](reference/patterns.md#2-human-approval-with-an-exclusive-decision) |
| pick ONE branch by data | `CHOICE` + guarded `preconditions` links, converge with `JOIN joinType: XOR` |
| run branches in parallel, then wait for all | `FORK` … `JOIN` (`preconditionStepIds` = branch ends) |
| run only when a condition holds | `preconditions: [{stepId, expression, onFalse}]` or `preconditionExpression` |
| undo completed work on failure (saga) | `compensable: true` + `compensationStepId` (compensation step has no preconditions) |
| undo what was done because of a business decision (the guest cancelled) | `END` with `compensate: true` on that branch: completed compensable steps undone newest first → `COMPENSATED` |
| undo what losing / abandoned branches did | `compensateLosers: true` on an XOR `JOIN`; `compensateAbandoned: true` on `END` |
| a failure in ONE part of the flow: undo that part and carry on elsewhere | step group: top-level `groups: [{id, timeout?, onError, onTimeout?}]` + `group: <id>` on its steps — a member failing (or the group's timeout) cancels the group, compensates its completed steps newest first, then routes to `onError`/`onTimeout`; the process does not fail |
| plan B when a compensation itself fails | `onErrorStepId` on the compensation step (fallback has no preconditions): runs it, then the rollback goes on (`COMPENSATED`, not `COMPENSATION_FAILED`) |
| undo a sub-process the engine cut short | automatic: a running child `PROCESS` stopped by a rollback, a `failFast` forEach or those opt-ins rolls itself back; a completed child is undone by the parent's `compensationStepId` |
| no duplicates in the target system | `HTTP_CALL` header `Idempotency-Key: "${businessKey}-…"` (replaces the automatic one), or `GET` lookup + `CHOICE` |
| wait a duration / until a date | `TIMER` (`duration`, `untilVariable`, or `until: {date, offset, at, zone}`) |
| finish by a date or route elsewhere | `deadline` / `timeout` + `onTimeoutStepId` |
| wait for a callback / external signal | `WAIT_FOR_MESSAGE` (`messageName` + `correlationExpression`; `onEvent` for a domain event) |
| send a request AND wait for its reply | `awaitReply` on `HTTP_CALL` / `PUBLISH_EVENT` (never request → separate WAIT_FOR_MESSAGE) |
| emit a domain event | `PUBLISH_EVENT` (`event: {destination, type, payload}`) |
| start on a domain event / webhook | definition `triggers` (or `events.yaml`) |
| start once per new row/issue of an API that cannot push | trigger with `id` + `poll: {every, http \| http.operation, items, itemId, cursor?}` (module `integration-polling`) |
| call a SaaS API by typed operation | `HTTP_CALL` `http: {operation: slack/chat.postMessage, auth: {credential: NAME}, input: {...}}` (modules `integration-connectors` + `connectors`) |
| name a credential, never a secret | `auth: { credential: NAME }` — stored, host-bound, OAuth2 refreshed by the engine (`integration-credentials`) |
| start on a schedule | `schedules` / `cronExpression` (or `cron.yaml`) |
| caller waits for the answer over HTTP | `syncInvocation.enabled` + a `REPLY` step |
| reshape data (totals, filters, grouping, dates) without a worker | `TRANSFORM` (`set:` templates with `sum`/`filter`/`groupBy`/`formatDate`…) |
| change a running process with validation and an answer | definition `updates` (+ update-with-start) |
| same step once per list item | `forEach` (parallel/sequential, `output`) |
| several steps once per list item (dynamic fork) | `PROCESS` with `forEach` + inline `steps:`; `forEach.onIterationFailure` (failFast/continue/compensateAll) |
| poll until a condition | `repeat: {until, maxIterations, delay}` |
| redo a section (rework loop) | `loopBack: {to, while, maxIterations}` — never a precondition cycle |
| reusable sub-process | `PROCESS` (`childWorkflowDefinitionId`, `outputVariables`) |
| one process at a time per entity | `LOCK`/`UNLOCK` or definition `processLock` |
| business rule / decision table | `RULE` (`ruleId`) |
| debounce/throttle/singleton starts per key | definition or trigger `startPolicy` |
| endless / very long process | `CONTINUE_AS_NEW` + `businessKeyPolicy` |
| find processes by business data | `searchAttributes` + `query=` |
| separate teams/tenants (filter + optional isolation) | `namespace:` on the definition; `workflow.security.namespaces.enabled` + role/scope `namespace:<name>` |
| authenticate inbound commands (REST token, Kafka producers) | `workflow.security.jwt.issuer-uri` (engine verifies tokens, 401 when invalid); `workflow.security.inbound.mode=warn→enforce` + `producers.<name>.*`; `workflow.security.signing.enabled` on producers — see reference/security.md |
| have an event-triggered process run for the event's user | sign events (`workflow.security.signing.enabled`) + register the producer, or list its source in `workflow.events.trusted-authcontext-sources` — see reference/security.md |
| call another service as the process's user | `ctx.tokenFor("orders-api", "orders:read")` or `HTTP_CALL auth: {type: on-behalf-of, audience}` (token exchange, RFC 8693) — see reference/security.md |
| know who a process runs for (in a handler, a listing) | `TaskContext.initiator()` (subject, roles, scopes, allowed claims; null when none); `startedBy=` filter; `workflow.security.context.claims` allow-lists claims; never a token |
| delete finished processes | `retention` |
| protect PII | `sensitiveVariables` + `workflow.encryption.keys.*` |

## Minimal definition

```yaml
id: order-processing
name: Order processing
version: 1
steps:
  - id: start
    type: START
    name: Start
  - id: validate
    type: ACTION
    name: Validate the order
    topic: order-validator
    preconditionStepId: start
  - id: charge
    type: ACTION
    name: Charge the card
    topic: payments
    preconditionStepId: validate
    timeout: PT30S
    retries: 2
  - id: end
    type: END
    name: Done
    preconditionStepId: charge
```

## Non-negotiable rules

- **Every step has `id`, `type` and `name`** (the schema requires `name`).
- **At most one `START`; every other step needs a precondition** — except compensation steps
  and a `WAIT_FOR_MESSAGE` beginning a flow.
- **Order is data flow, not array order.** A step runs when ALL its preconditions completed (and its
  guards hold); all eligible steps run concurrently. `parallel` is ignored.
- **No precondition cycles** — use `repeat` / `loopBack`.
- **Reaching any `END` finishes the process** (what is still running is cancelled). Several ENDs are fine (one per
  outcome); to continue after branches, merge them with a `JOIN` (`AND` after FORK, `XOR` after CHOICE).
- **Variables are strings** (JSON text for structures); worker outputs merge into the process.
- **Compensation steps declare no preconditions**; the step they undo sets `compensable: true`
  (`rollbackable` is the old spelling).
- **Workers are `TaskHandler`s** found by step id (or `task:` id) — not one hand-written `EmbeddedTaskExecutor`;
  delivery is at-least-once, so make them idempotent (key: `TaskContext.taskExecutionId()`).
- **No secrets in definitions**: HTTP credentials via named profiles / `${secret:NAME}`, LLM keys in config.
- **Secure by default**: the REST API needs `X-Api-Key`/Spring Security (401), the consoles need
  Spring Security (403); `workflow.message-api.allow-anonymous=true` only for local dev.

Canonical sources (prefer them if anything here looks stale): the docs site
(`doc/src/content/docs/` in https://github.com/miguelperezcolom/eventconductor), the schema
https://raw.githubusercontent.com/miguelperezcolom/eventconductor/main/modules/workflow-engine/src/main/resources/workflow-definition-schema.json,
and https://raw.githubusercontent.com/miguelperezcolom/eventconductor/main/doc/public/eventconductor-ai-full.md. The examples in this skill are validated by
`AiReferenceExamplesTest` (workflow-maven-plugin).
