# EventConductor — AI Reference (Compact)

EventConductor is an event-driven **workflow / saga orchestration engine** for Java/Spring. A business
process is a **workflow definition** (YAML or JSON) made of **steps** and the preconditions between them;
the engine schedules steps, enforces retries/timeouts/deadlines and runs compensation, and delegates business
logic to **workers** (or to built-in steps: HTTP_CALL, LLM_CALL, PUBLISH_EVENT…). The same
definitions run in one JVM with no dependencies or on a Kafka + PostgreSQL cluster.

Artifacts: `io.mateu.workflow:*`, one version for all (2.57.0 at the time of writing; if Central does not
serve it yet, use the newest `<release>` of `https://repo1.maven.org/maven2/io/mateu/workflow/workflow-engine/maven-metadata.xml`).
Spring Boot 4.2, Java 21. Full reference: `eventconductor-ai-full.md`. Examples of every pattern:
`plugins/eventconductor/skills/eventconductor/reference/patterns.md` in the repo (the Claude Code plugin:
`/plugin marketplace add miguelperezcolom/eventconductor`, `/plugin install eventconductor@eventconductor`).

---

## Set up a project (no archetype, no BOM)

```xml
<parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>4.2.0</version></parent>
<properties><java.version>21</java.version><eventconductor.version>2.57.0</eventconductor.version></properties>
<dependencies>
  <dependency><groupId>io.mateu.workflow</groupId><artifactId>workflow-engine</artifactId><version>${eventconductor.version}</version></dependency>
  <dependency><groupId>io.mateu.workflow</groupId><artifactId>worker-embedded</artifactId><version>${eventconductor.version}</version></dependency>
  <dependency><groupId>io.mateu.workflow</groupId><artifactId>workflow-test</artifactId><version>${eventconductor.version}</version><scope>test</scope></dependency>
</dependencies>
<build><plugins>
  <plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin>
  <plugin><groupId>io.mateu.workflow</groupId><artifactId>workflow-maven-plugin</artifactId><version>${eventconductor.version}</version>
    <executions><execution><goals><goal>validate</goal></goals></execution></executions></plugin>
</plugins></build>
```
The engine brings `spring-boot-starter-webmvc` (REST/UI/MCP are served; `spring.main.web-application-type=none`
for no server) and needs nothing else to start (2.49: no spring-jdbc, no executor bean). Add only what you use:
`spring-boot-starter-data-jpa` + a database (`workflow.persistence=jpa`, also needed by the admin console),
`forms-engine` (USER_TASK), `rule-engine`/`rule-runtime` (RULE), `worker-embedded` (typed `TaskHandler`s
in-process; also serves PUBLISH_EVENT), `worker-http` + `worker-embedded` (HTTP_CALL in-process), `worker-llm` +
`worker-embedded` + `spring-ai-anthropic`/`spring-ai-openai` (LLM_CALL) — or `builtin-workers` (all built-in
steps in one dependency, `<type>pom</type>`; LLM_CALL still needs a provider), `inbound-events-kafka` (kafka mode with
triggers/`onEvent`), `flyway-core` (jpa).

```java
@WorkflowEmbeddedApplication           // io.mateu.workflow.autoconfigure; NOT @SpringBootApplication in embedded mode
public class OrdersApplication {
    public static void main(String[] args) { SpringApplication.run(OrdersApplication.class, args); }
}
```
```properties
workflow.mode=embedded            # embedded | kafka
workflow.persistence=memory       # memory | jpa
workflow.message-api.allow-anonymous=true   # LOCAL DEV ONLY — see Security
```
Definitions: `src/main/resources/workflows/<id>.ec.yaml` (recommended; also `.ec`, `.workflow.yaml`, `.yaml/.yml/.json`; `events.yaml`
and `cron.yaml` there hold triggers/schedules). Loop: `mvn eventconductor:validate` → `mvn test` →
`java -jar eventconductor-runner-<v>.jar flow.ec.yaml` (one run, no app: real HTTP calls, USER_TASKs and tasks
answered at the console, timers skipped, `--save-scenario`, `--debug <port>` over DAP; the IDE plugins' *Run /
Debug Workflow Locally*) → `mvn spring-boot:run`. Start processes from your code with
`ProcessUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested(defId, key,
List.of(new io.mateu.workflow.dtos.Variable("name", "Ana")))))` (packages `io.mateu.workflow.infra.in.async.processupstreamevent`,
`io.mateu.workflow.dtos.events.integration`).

## Deployment modes

| mode + persistence | use | notes |
|---|---|---|
| `embedded` + `memory` (default) | tests, local, embedding | state lost on restart; migration only to the current version |
| `embedded` + `jpa` | single node, durable | add `@EnableJpaRepositories` + `@AutoConfigurationPackage(basePackages = "io.mateu.workflow.infra.out.persistence")`, `flyway-core`, `ddl-auto=validate` |
| `kafka` + `jpa` | multi-pod | events keyed by process (one owner per partition); set `spring.cloud.function.definition=consumeOutbox;consumeUpstream`; bindings are contributed by the engine |
| sharded | very large | each shard its own DB and topics (`workflow.sharding.enabled`) |

Flyway migrations target PostgreSQL and H2. Standalone images: `orchestrator-standalone-app`,
`forms-standalone-app`, `worker-standalone-app`, `http-worker-standalone-app`, `llm-worker-standalone-app`,
`rule-standalone-app`, `webhook-gateway-standalone-app` (`apps/docker-compose.yml`: orchestrator on 8105,
HTTP Basic `admin:$SECURITY_PASSWORD`). The orchestrator serves HTTP_CALL, LLM_CALL and PUBLISH_EVENT itself
(built-in workers, group `orchestrator-builtin-workers`, `BUILTIN_WORKER_TOPICS`); the http/llm worker images
are optional, to keep egress and its secrets out of the orchestrator.

---

## Definition rules

- **Every step has `id`, `type`, `name`.** Unknown keys are schema errors.
- **At most one `START`**; every other step needs a precondition — except compensation steps and a
  `WAIT_FOR_MESSAGE` beginning a flow.
- **Order is data flow**: a step runs when ALL its preconditions are `COMPLETED` and its guards hold; all
  eligible steps run concurrently. Array order is irrelevant; `parallel` is ignored.
- **No precondition cycles** — use `repeat` / `loopBack`.
- **One `END`**; converge branches with `JOIN` (`joinType: AND` after FORK, `XOR` after CHOICE).
- Preconditions: `preconditionStepId` (one), `preconditionStepIds` (all), or `preconditions: [{stepId,
  expression?, onFalse?: WAIT|DISCARD}]` (a guard per incoming link; `WAIT` holds the step, `DISCARD` = branch
  not taken). `preconditionExpression` = a step-wide `DISCARD` guard.
- **Variables are strings** (JSON text for structures); worker outputs merge into the process. JEXL in guards
  and mappings (`amount > 1000`, `status == 'OK'`); `${expr}` templates in payloads (a leaf that is exactly
  one `${expr}` keeps its type; context: variables, `process`, `step`, `now`, `businessKey`).
- **Saga:** `compensable: true` + `compensationStepId` on the step; the compensation step has NO
  preconditions. On final failure completed compensable steps are undone in reverse → `COMPENSATED`
  (`COMPENSATION_FAILED` if an undo fails; `ERROR` if nothing to undo). `rollbackable` = old spelling.
  A compensable step cancelled while running (rollback, END in another branch, XOR join) whose work
  completes anyway is kept as completed and undone too (in a non-failed process as a *cleanup*: status
  unchanged, a failed cleanup = incident). Opt-ins: `compensateLosers: true` on an XOR `JOIN` (cancel and
  undo the losing branches; one winner = first link to complete, losers' outputs discarded), `compensateAbandoned: true` on `END` (undo what the cut-short branches did). On a business decision
  (guest cancelled), not a failure: an `END` with `compensate: true` rolls the process back on purpose —
  in-flight work cancelled, completed compensable steps undone newest first → `COMPENSATED`.
  A running child PROCESS the engine cuts short (parent rollback, `failFast` forEach, those two opt-ins)
  rolls itself back first (child ends `COMPENSATED`; the parent waits for it, and its `compensationStepId`
  is not run for that child); a child that already completed is undone by the parent's
  `compensationStepId`. An operator cancel never rolls back.
- **No secrets** in definitions (HTTP via profiles / `${secret:NAME}`, LLM keys in config).

```yaml
# yaml-language-server: $schema=https://raw.githubusercontent.com/miguelperezcolom/eventconductor/main/modules/workflow-engine/src/main/resources/workflow-definition-schema.json
id: booking-saga
name: Booking with a cooling-off period
version: 1
steps:
  - { id: start, type: START, name: Start }
  - { id: reserve, type: ACTION, name: Reserve the room, topic: reserve-room, preconditionStepId: start,
      compensable: true, compensationStepId: release }
  - { id: charge, type: ACTION, name: Charge the card, topic: charge-card, preconditionStepId: reserve,
      retries: 2, timeout: PT30S, compensable: true, compensationStepId: refund }
  - { id: cooling-off, type: TIMER, name: Three days, duration: P3D, preconditionStepId: charge }
  - { id: capture, type: ACTION, name: Capture the payment, topic: capture-payment, preconditionStepId: cooling-off }
  - { id: release, type: ACTION, name: Release the room, topic: release-room }
  - { id: refund, type: ACTION, name: Refund the card, topic: refund }
  - { id: end, type: END, name: End, preconditionStepId: capture }
```

## Which step type / pattern?

| You want | Use |
|---|---|
| work in your code | `ACTION` (+ worker; `topic` routes it in kafka mode, `task` names a contract) |
| REST call without a worker | `HTTP_CALL` `http: {connection, method, path, body, output, retryOn}` |
| model call / structured extraction | `LLM_CALL` `llm: {connection, system, prompt, responseSchema, output}` |
| governed agent from the IA catalogue | `AGENT` `agent: {ref, taskPrompt, input, outputVariable}` |
| human approval / input | `USER_TASK` `formId` (+ `assignment`, `escalation`) |
| exactly one branch by data | `CHOICE` + guarded `preconditions` links (+ unguarded default) → `JOIN joinType: XOR` |
| parallel branches | `FORK` … `JOIN` (`preconditionStepIds`) |
| wait a duration / until a date | `TIMER` `duration` \| `untilVariable` \| `until: {date, offset, at, zone, ifPast}` |
| finish by a moment / route on timeout | `deadline`, `timeout` + `onTimeoutStepId` |
| wait for a callback | `WAIT_FOR_MESSAGE` `messageName` + `correlationExpression` (+ `onEvent` for a domain event) |
| send a request and wait for its reply | `awaitReply` on `HTTP_CALL`/`PUBLISH_EVENT` (never request → separate wait: races) |
| emit a domain event | `PUBLISH_EVENT` `event: {destination, type, key, payload}` |
| start on an event / webhook / schedule | `triggers` (or `events.yaml`) / `webhook-gateway` / `schedules` (`misfire`/`misfireGrace`/`overlap: skip` for catch-up after a restart and no overlap), `cronExpression` (or `cron.yaml`) |
| start per new item of an API that cannot push | trigger with `poll: {every, http, items?, itemId, cursor?, initial?: skip\|start, maxItems?}` (no destination/type; module `integration-polling`; served as `http-poll@1` by the HTTP worker; `http` may name a connector `operation` + `input`, expanded on import) |
| caller waits over HTTP | `syncInvocation.enabled` + `REPLY` |
| change a running process, get an answer | definition `updates` (+ update-with-start) |
| once per list item / poll / rework | `forEach` / `repeat` / `loopBack` (`maxIterations` required) |
| sub-process | `PROCESS` `childWorkflowDefinitionId` or inline `steps:`, `outputVariables` |
| several steps per list item (dynamic fork) | `PROCESS` + `forEach` + inline `steps:` (child def `<workflow>.<step>`) |
| one-at-a-time per entity | `LOCK`/`UNLOCK` or `processLock` (`holdOnError: true` keeps it while a failure waits for an operator) |
| decision table | `RULE` `ruleId` |
| debounce/throttle/singleton starts | `startPolicy` (definition or trigger) |
| endless process | `CONTINUE_AS_NEW` + `businessKeyPolicy` |
| find / clean up / protect | `searchAttributes`, `retention`, `sensitiveVariables` |

## Step types

| Type | Notes |
|---|---|
| `START` | single entry point; no preconditions |
| `ACTION` | task to a worker; `timeout`, `retries` (or `retryPolicy {retries, backoff, multiplier, max}`, also as a group default), `priority`, `task`, `topic` |
| `USER_TASK` | `formId`; `assignment: {assignee, candidateUsers, candidateGroups, priority, dueDate, followUpDate}`; `escalation: [{after, action: reassign\|notify\|escalateTo, to, escalateTo, publishEvent}]`; submitted values → variables. Forms are loaded by `forms.directory-import.directories`/git, not the classpath |
| `RULE` | `ruleId`; outputs → variables |
| `TIMER` | exactly one of `duration`, `untilVariable`, `until` |
| `WAIT_FOR_MESSAGE` | `messageName` + `correlationExpression` (`businessKey` for the key); `onEvent: {destination, type, correlationKey, filter, variables}`; unmatched messages are dropped unless the wait declares `buffer: PT24H` (kept, taken once when it starts waiting) |
| `SEND_MESSAGE` | emit a message (`messageVariables`); fire-and-forget |
| `PUBLISH_EVENT` | domain event, rendered by the engine, sent by built-in `publish-event@1` (worker-events; topic `event-publications`), which completes the step after sending; at-least-once, stable `ce_id`; destination mapped by `workflow.events.destinations.<name>.topic`; CloudEvents on Kafka |
| `HTTP_CALL` | built-in `http-call@1` (worker-http; topic `http-calls`, served by the orchestrator in kafka mode); `output` = JEXL over `{status, headers, body}`; default `retryOn: [5xx, io]` (4xx final); same `Idempotency-Key` (step execution id) on retries — a step header of the same name replaces it (business key, e.g. `${businessKey}-${room.number}`); no key support → `GET` with `successStatus: [200, 404]` + `CHOICE` |
| `LLM_CALL` | built-in `llm-call@1` (worker-llm; `llm-calls`); `responseSchema` validated (`LLM_INVALID_OUTPUT`); `output` over `{text, json, usage, model}` |
| `AGENT` | invoke an agent published in the IA catalogue (`ref` checked at import; prompt, model, tools, output schema are the catalogue's): task `run-agent@1` on `agent-calls`, variable `__agent`, `invocationId` on every reply; `retries: 0`, timeout 5 min; result = exactly `outputVariable` (JSON, `json:parse(x).f`); uncertain outcome → `REVIEW_REQUIRED` + process `PAUSED` until reconciled; `forEach` = one invocation per item |
| `PROCESS` | child with ALL parent variables (or only its `input`), key `parent:<stepExecutionId>`; `outputVariables` (or `output`) come back; the child is `childWorkflowDefinitionId` or the inline `steps:` (definition `<workflow>.<step>`, versioned with the parent, not startable alone; inside it `${businessKey}` is the parent's); under `forEach` each child also gets `as`/`indexAs`, the item read as structure (`${room.number}`) |
| `FORK` / `JOIN` / `CHOICE` | gateways (see above); CHOICE picks the longest satisfied guard first, latches; XOR `JOIN` `compensateLosers: true` undoes the losing branches |
| `LOCK` / `UNLOCK` | `lockName`, `lockKey` (JEXL); waiters park `WAITING_ON_LOCK`, FIFO |
| `REPLY` | answer a sync caller: `replyVariables` \| `replyExpression` \| `replyTemplate`; at most one per run |
| `TRANSFORM` | compute variables, no worker: `set: {name: "${template}"}`, `unset: [names]`; all or nothing; null/failing value → step ERROR; no `forEach` |
| `CONTINUE_AS_NEW` | `continueAsNew: {version: same\|latest, variables}`; fresh run, same business key; nothing after it |
| `DYNAMIC` | a worker injects steps at runtime (advanced) |
| `END` | completes the process; `compensateAbandoned: true` undoes what the branches it cut short completed; `compensate: true` instead rolls the whole process back on purpose (→ `COMPENSATED`) |

**Step `input` / `output`** (ACTION, USER_TASK, RULE, PROCESS; optional, absent = all variables in, everything returned written):
`input: { amount: "${booking.total}", currency: EUR }` — name → template (whole-value `${…}` keeps its type,
`$${` literal, fields of a JSON variable read directly, forEach item available); present = the worker/form/rule/child
gets ONLY these; null → step ERROR (use `${x ?? ''}`). `output: { chargeId: "id", total: "result.amount * 2" }` —
name → JEXL expression (no `${}`) over what the step returned (each by name, all as `result`) + process vars,
`process`, `step`, `now`, `businessKey`; present = ONLY these are written; null/failure → step ERROR, final. Not with
`outputVariables`; PROCESS `output` reads all child vars. Refused on HTTP_CALL/LLM_CALL/AGENT (use their own blocks).
Names: identifiers, no `__`, not process/step/now/businessKey/formId(USER_TASK)/ruleId(RULE). An input reading a
sensitive variable must keep a sensitive name; `sensitiveOutputs: true` covers `output` keys.

Top-level fields: `id`, `name`, `version`, `description`, `status` (`DRAFT|ACTIVE|DISABLED|ARCHIVED`), `steps`,
`tags`, `triggers`, `schedules`, `cronExpression`, `syncInvocation {enabled, onFailure, onLockBusy,
defaultDeadlineMs}`, `updates`, `startPolicy {key, debounce, throttle {limit, period, onLimit: queue|drop},
singleton: skip|replace}`, `businessKeyPolicy` (`unique|allowAfterFinished|allowAfterFailed|terminateRunning`),
`processLock {name, key}`, `retention` (`P30D` or per status, `forever`), `searchAttributes` (≤ 20, typed),
`sensitiveVariables`, `requiredRoles`/`requiredScopes`, `defaultMaxStepExecutions`,
`limitConcurrentExecutions`/`maxConcurrentExecutions`/`enqueueOnLimit`.

### Short patterns

Request and wait for the reply (armed in the same transaction as the request):
```yaml
- id: ask-quote
  type: PUBLISH_EVENT
  name: Ask for a quote
  preconditionStepId: start
  timeout: PT5M
  onTimeoutStepId: no-quote
  event: { destination: quote-requests, type: com.acme.quote.requested, key: "${process.businessKey}",
           payload: { requestId: "${process.businessKey}", item: "${item}" } }
  awaitReply:
    messageName: quote-ready
    correlationExpression: businessKey
    onEvent: { destination: quote-replies, type: com.acme.quote.ready, correlationKey: "${data.requestId}",
               variables: { price: "${data.price}" } }
```

Started by an event; HTTP call; fan-out:
```yaml
id: onboarding
name: Booking onboarding
version: 1
triggers:
  - { id: on-created, destination: bookings, type: com.acme.booking.created,
      businessKey: "onboarding-${data.bookingId}", variables: { bookingId: "${data.bookingId}", rooms: "${data.rooms}" } }
steps:
  - { id: start, type: START, name: Start }
  - id: register
    type: HTTP_CALL
    name: Register the booking
    preconditionStepId: start
    retries: 2
    http: { connection: crm, method: POST, path: "/bookings/${bookingId}", output: { crmId: "body.id" } }
  - id: prepare-room
    type: ACTION
    name: Prepare a room
    topic: housekeeping
    preconditionStepId: register
    forEach: { items: rooms, as: room, mode: parallel, output: prepared }
  - { id: end, type: END, name: End, preconditionStepId: prepare-room }
```

---

## Workers

- **Recommended — `TaskHandler` + `TaskRegistration`** (`io.mateu.workflow.worker.api`, artifact `worker-api`): a
  handler with input/output records bound to process variables by name, registered under the ACTION's step id (or
  its `task:` contract id). Return = completed; `TaskFailure(code, reason, retryable)` = business failure
  (`false`: no retries); any other exception = retryable. Keep handlers in a module with only `worker-api` +
  `spring-context`, testable alone; host them with `worker-embedded` (in the engine's JVM), `worker-kafka` or
  `worker-remote` (a separate service long-polling the engine over HTTP: `eventconductor.worker.remote.url`,
  `.api-key`, `.topics`; engine side `workflow.workers.http.enabled/topics/api-keys.<name>`).
```java
public record GreetIn(String name) {}
public record GreetOut(String greeting) {}

@Bean
TaskRegistration<GreetIn, GreetOut> greet() {            // serves the ACTION step "greet"
    return new TaskRegistration<>("greet", 1, null, GreetIn.class, GreetOut.class,
            (in, ctx) -> new GreetOut("Hello, " + in.name()));
}
```
- **Delivery** (HTTP/remote and Kafka): the engine's queue is the source of truth, tasks are leased and
  heartbeated, an expired lease redelivers (at-least-once — idempotent handlers keyed by
  `TaskContext.taskExecutionId()`), first reply wins, no worker → the step waits `PENDING`, several workers on a
  topic compete. SSE/WebSocket/gRPC transports are planned.
- **Typed from a contract:** a `.task.yaml` contract + `generate-worker-sources` → implement `<Id>V1Task`.
- **USER_TASK without forms-engine** (embedded): dispatches `complete-form`, stays `PENDING`; complete it from your
  inbox with `CompleteStepManuallyUseCase` / `CompleteStepManuallyCommand(processId, stepExecutionId,
  List<io.mateu.workflow.domain.aggregates.Variable>, reason, requestedBy)`.
- **Kafka raw:** consume `TaskExecutionRequested` (`taskExecutionId, processId, workflowDefinitionId, stepId,
  taskId, variables, attempt, priority`) from `downstream`/the topic; reply with `WorkerReply.completed(bridge, req,
  vars)` / `WorkerReply.failed(bridge, req, vars, reason)` — never ignore `bridge.send`'s `false`.
- **HTTP, any language:** `POST /workflow/api/workers/activate` (long poll), `/tasks/{id}/complete|fail|heartbeat`;
  Python SDK `sdks/python/eventconductor-worker` (`Worker(url, api_key=…)`, `@worker.task("payments")`, `worker.run()`).
- **Low level (avoid):** one `EmbeddedTaskExecutor` bean receives every task, built-ins included, and replaces
  worker-embedded's executor; report with `UpdateStepExecutionUseCase` by `taskExecutionId` and
  `io.mateu.workflow.domain.aggregates.Variable` (events use `io.mateu.workflow.dtos.Variable`).

## Validate and test

- `mvn eventconductor:validate` (plugin goal `validate`, bound to `process-resources`): schema + engine rules for
  `src/main/resources/{workflows,forms,rules,tasks}`. `mvn eventconductor:check-migration -Dfrom=<git ref>`
  before shipping a new version of a running workflow. For CI, one goal: `eventconductor:verify` (validate +
  check-migration with `-Deventconductor.migration.from=<ref>` + workflow coverage floors `minStepCoverage`/`minBranchCoverage`).
- `workflow-test` (`io.mateu.workflow.test`): `@EventConductorTest` boots the engine in memory with a test clock;
  inject `WorkflowTestRuntime`:
```java
@EventConductorTest
class BookingSagaTest {
    @Test
    void compensatesWhenTheCaptureFails(WorkflowTestRuntime runtime) {
        runtime.whenTask("reserve-room").thenComplete();
        runtime.whenTask("charge-card").thenComplete(Map.of("chargeId", "ch_2"));
        runtime.whenTask("capture-payment").thenFail("CARD_EXPIRED", false);   // final
        runtime.whenTask("refund").thenComplete();
        runtime.whenTask("release-room").thenComplete();
        var booking = runtime.start("booking-saga", "B-2", Map.of("amount", 120));
        runtime.advanceTime(Duration.ofDays(3));                                // fires the TIMER
        assertThat(booking).isCompensated().hasPassedSteps("refund", "release").hasNotPassedSteps("capture");
    }
}
```
  `whenTask(task|step id|topic)` / `whenStep(id)` → `thenComplete(map)`, `thenFail(code[, retryable])`,
  `thenTimeout()`, `thenAnswer(fn)`; `whenHttpCall(step).thenRespond(status, body)` (+ `.whenIteration(i)` / `.whenItemHas(field, v)` /
  `.whenRequest(pred)` scoped stubs per forEach item), `whenLlmCall(step).thenAnswer(text)` (validated against `responseSchema`;
  `.thenInvalidAnswer(text)` for a bad model answer);
  `whenAgent(step).thenOutput(json)` / `.thenReviewRequired()` (+ `resolveAgentReview(p, step)`) / `.thenFail(code, msg)`;
  `completeUserTask(p, stepId, values)` (the step id, not the formId),
  `sendMessage`, `publishEvent`, `update`, `updateWithStart`, `advanceTime`. Assertions (`WorkflowAssertions.assertThat`):
  `isCompleted/isCompensated/isFailed/isWaitingAt/hasPassedSteps/hasVariable/hasReplied/hasPublishedEvent`,
  `hasCompensated/hasCompensatedInOrder/hasNoCompensations`, `hasEscalated(step[, n])`,
  `iterations(step).hasSize/hasOnlyFailed/hasCompensated/iteration(index|label|item)`.
  Real handlers: `@EventConductorTest(classes = {WorkflowTestApplication.class, Tasks.class, MyHandler.class})`
  (+ `worker-embedded` on the classpath) runs your `TaskHandler`s for every task no mock answers — mocks win;
  `@Autowired` works in the test class. The clock moves only with `advanceTime` (timers, timeouts, retry backoffs).
  Unique business key per test; don't run kit tests in parallel in one JVM.

## Call and operate (REST `/workflow/api`, MCP)

- Processes: `POST /processes {definitionId, businessKey?, variables?}` (201; 200 existing key; 202/429 by
  `startPolicy`), `GET /processes?definitionId&status&tag&query&attr.<name>[.gte]…`, `/by-key?businessKey=`,
  `/{id}`, `/steps`, `/variables`, `/logs`, `POST /{id}/cancel|pause|resume|retry|restart`. OpenAPI:
  `/openapi/eventconductor-api.yaml`; live `/v3/api-docs/eventconductor` with springdoc + `workflow.api.openapi.enabled=true`.
- `POST /messages {messageName, correlationKey, variables}`; `POST /events/{destination}` (CloudEvent);
  `POST /definitions/{id}/invocations` (`Idempotency-Key`, `Prefer: wait=N`); `POST /processes/{id}/updates/{name}`;
  `POST /definitions/{id}/update-with-start`.
- Repair (audited, `reason` required): `POST /processes/{id}/variables {set, remove, reason}`,
  `/steps/{stepExecutionId}/complete`, `/retry-from/{stepId}`; incidents `GET /incidents`, `POST /incidents/{key}/retry`.
- Failure alerts: `workflow.events.lifecycle.destination=<destination>` → CloudEvent `io.eventconductor.process.failed`
  / `compensation-failed` (more via `workflow.events.lifecycle.statuses`), key = process id, no variables.
- Batch: `POST /batch-operations {type: CANCEL|RETRY|RESTART|PAUSE|RESUME|SET_VARIABLES|RETRY_FROM_STEP|MIGRATE, filter, …}`.
- Migration: `POST /processes/{id}/migrate/dry-run` then `/migrate {targetVersion, stepMapping, reason}`.
- Search query language: `customerId = "C-9" AND amount > 100` (ops `= > >= < <=`, AND only).
- MCP tools: `listProcesses`, `getProcessDetails`, `sendMessage`, `retryProcess`, `restartProcess`,
  `setProcessVariables`, `completeStepManually`, `retryProcessFromStep`, `listIncidents`, `retryIncident`,
  `createBatchOperation`, `migrateProcess`, `updateProcess`, `updateWithStart`, `publishInboundEvent`,
  schedule/trigger/forms/rules tools… No start-process tool.

## Security (secure by default since 2.27/2.28)

- `/workflow/api/**`: `X-Api-Key` = `workflow.message-api.api-key`, or a Spring Security chain, or
  `workflow.message-api.allow-anonymous=true`; else 401. Consoles (admin UI, MCP, rule reads): Spring Security or
  `allow-anonymous`; else 403. `workflow.ui.enabled=false` unmounts the UI; `@EnableWorkflowUi` for embedded apps
  mounting it. Standalone apps: HTTP Basic, set `SECURITY_PASSWORD`; they refuse state-changing requests a browser
  sends for another site (trust a page's origin with `SECURITY_TRUSTED_ORIGINS`); embedded apps with CSRF off for the
  engine's paths: `workflow.security.cross-site-guard.enabled=true`.
- Stored credentials (module `integration-credentials`): `auth: { credential: NAME }` names a credential created at runtime (REST `/workflow/api/credentials`), encrypted, host-bound; never write secret values in a definition. `oauth2-authorization-code` credentials come from a person's consent (`POST /workflow/api/oauth2/authorizations` → open `authorizationUrl`); the engine refreshes them, and one that needs re-authorisation fails its steps final with `HTTP_CREDENTIAL` (`POST /workflow/api/credentials/{name}/reauthorize`, then retry).
- Connectors (module `integration-connectors`): `http: { operation: slack/chat.postMessage, auth: { credential: NAME }, input: {...} }` names a typed operation of an `.connector.yaml` file (classpath `connectors/**`, `workflow.connectors.directories`); expanded on import into a plain HTTP_CALL pinned to `slack@1` — don't also set method/url/path/query/headers/body. `output: { var: <output name> }`. MCP `listConnectors`, `describeConnectorOperation`. Any HTTP_CALL: `errorWhen` (JEXL over `{status, headers, body}` failing a 2xx, code `HTTP_ERROR`) and named `errors: { name: { when, retryable } }` (the name is the error code). Generate an editable `.connector.yaml` from OpenAPI 3.x: `mvn io.mateu.workflow:workflow-maven-plugin:generate-connector -Deventconductor.connector.spec=openapi.yaml -Deventconductor.connector.id=acme -Deventconductor.connector.operations=a,b` (or the `connector-generator-*-cli.jar`).
- Connector pack (module `connectors`): `slack`, `microsoft-teams`, `google-sheets`, `gmail`, `jira`, `github`, `stripe` — e.g. `stripe/paymentIntents.create`, `jira/issues.create`, `google-sheets/values.append`; operations, inputs and errors in guides/connector-pack.
- Try a step (`workflow.try.enabled`, off by default; dev/test engines): `POST /workflow/api/try/step {definition, stepId, variables, mode: render|execute}` renders a step (credentials redacted; connector operations expanded first) or executes an HTTP_CALL/LLM_CALL/TRANSFORM/RULE through its handler outside any process; caller needs `workflow.try.required-roles`; IDE ▶ with samples in `<name>.ec.samples.yaml`. Guide: guides/trying-a-step. `POST /workflow/api/try/poll {definition, triggerId, cursor, mode}` does the same for a polling trigger's call (items found, next cursor; nothing marked seen, no process); IDE ▶ on each `poll:` trigger, with a sample `cursor`.
- Deploy a definition over HTTP (`workflow.deployment.enabled`, off by default): `PUT /workflow/api/definitions/{id}` with the .ec/.ec.yaml/.json text (any content type) → 201 new / 200 updated `{id, name, version, previousVersion, created, changed, status}`; same pipeline as a directory/git import (validation, connector expansion, versioning only on change); 400 with `problems[]`; a document declaring another `id` is 400; 409 when a directory/git source holds the id. `DELETE` archives a definition deployed through the API (deploying again reactivates it). Who: a named key `workflow.deployment.api-keys.<name>` (plain or `{sha256}<hex>`, sent as `X-Api-Key`, deploy-only — not the engine key), or an authenticated caller (HTTP Basic, OAuth2 JWT) holding all `workflow.deployment.required-roles`/`required-scopes` (none configured = keys only); `workflow.deployment.allow-unidentified` only for the IDE's local engine. Deployed definitions live under provenance source `deployment-api`, never pruned by imports. `AUDIT deployment:` log line per deploy/archive. Orchestrator app: extra Basic users `eventconductor.security.users.<name>.password` (BCrypt only) / `.roles`; JWT resource server when `spring.security.oauth2.resourceserver.jwt.issuer-uri` or `jwk-set-uri` is set. IDE: *EventConductor: Deploy to Engine* (remote auth: API key, Basic, OAuth2 login + PKCE (IntelliJ), OAuth2 client credentials, bearer). Guide: guides/deploying-definitions.
- Integrations (iPaaS on top of the engine, opt-in modules): `integration-credentials` (+ OAuth2), `integration-connectors`, `connectors` (pack), `integration-polling`; overview guides/integrations, n8n mapping guides/coming-from-n8n, examples guides/integration-examples.
- HTTP credentials: `workflow.http.connections.<name>`, profiles `workflow.http.auth.<name>` (bound to hosts via
  `.hosts` or `workflow.http.allowed-hosts`, else `HTTP_FORBIDDEN_AUTH`), `${secret:NAME}` only from
  `workflow.http.secrets.<NAME>`. LLM keys: `workflow.llm.connections.<name>.api-key`.
- `sensitiveVariables` need `workflow.encryption.keys.<id>` (base64, 32 bytes) + `active-key`; masked in UI/REST/MCP;
  reveal with `POST /processes/{id}/variables/{name}/reveal {reason}` for `workflow.security.sensitive.reveal-roles`;
  never usable as search attribute, correlation, lock or startPolicy key; LLM_CALL needs `llm.allowSensitiveVariables: true`, AGENT (taskPrompt/input) `agent.allowSensitiveVariables: true`.
- AGENT catalogue: `workflow.agents.catalogue-url`, `token-uri`, `client-id`, `client-secret` (`WORKFLOW_AGENTS_*`).

## Gotchas and upgrades

- A step without `name`, two STARTs, a step with no way in, a cycle → refused. AND-JOIN after a CHOICE never fires.
- Business keys are unique across workflows: put the workflow in trigger keys. Reuse needs `businessKeyPolicy`.
- forEach outputs are not on the process (read `output`); `maxIterations` required on `repeat`/`loopBack`.
- `forEach.onIterationFailure`: `failFast` (default) | `continue` (step completes; `output` elements `{status, value|error}`) | `compensateAll` (wait all; any failure → fail + compensate all completed; needs `completion: all`). `forEach.label` (JEXL) names iterations in the console / `itemLabel`.
- Compensations and workers must be idempotent: a cancelled step's late `COMPLETED` is compensated.
- Cancelling a process (operator) only cancels — children included; rollback happens only when the engine cuts a child short.
- Kafka consumers (since 2.33.1) redeliver retryable failures with unlimited back-off
  (`workflow.consumer.retry.*`); records are never discarded, only parked on `dead-letter` when defective.
- 2.27: secrets from `workflow.http.secrets`, API refuses anonymous. 2.28: consoles refuse anonymous,
  `@EnableWorkflowUi`, HTTP credentials host-bound, signed git webhooks, `SECURITY_PASSWORD`. 2.31: upgrade forms
  engines and workers before using `escalation`. 2.32: sensitive variables need keys. 2.33: don't import
  `CONTINUE_AS_NEW`/reusing `businessKeyPolicy` definitions until every pod runs 2.33; `TaskExecutionRequested`
  gained `priority` (record patterns). 2.34: `AGENT_CALL` removed (use `AGENT`). 2.35: a hand-written
  `EmbeddedTaskExecutor` must serve `publish-event@1`. 2.44: Spring Boot 4.2. 2.49: workflow-engine depends on
  webmvc; drop spring-jdbc / webmvc / executor-bean workarounds.
- Reaching any `END` completes the process (several ENDs are fine). Retries and TIMERs in a running app fire on a
  10 s scan (`workflow.timeout-scan-interval-ms`). HTTP_CALL to `localhost` needs a named connection (SSRF guard).
