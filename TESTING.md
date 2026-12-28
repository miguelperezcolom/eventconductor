# EventConductor — Test Specifications

This document defines the automated test suite that validates EventConductor's behavior as a
workflow engine, with emphasis on the guarantees an evaluation against Camunda / Temporal
cares about: **correct orchestration semantics, failure handling, durability, and concurrency
safety**.

## Test levels

| Level | Module | Infrastructure | Runs in CI |
|---|---|---|---|
| Unit | `modules/*/src/test` | None (Mockito / plain objects) | Yes (`mvn verify`) — ~1,260 tests |
| End-to-end (embedded + JPA) | `modules/workflow-e2e` | None for the embedded harness (engine in `embedded` + `memory` mode, programmable workers); H2 in PostgreSQL mode for the durability one, which exercises the real outbox relay, JDBC advisory locks and JPA persistence | Yes (`mvn verify`) — 128 tests across both (see §5) |
| Distributed (Kafka) | `modules/workflow-dist-e2e` (Testcontainers) | PostgreSQL + Kafka in Docker | Yes — dedicated CI job via the `dist-e2e` Maven profile — 8 tests (see §6) |
| Browser (UI) | `modules/workflow-ui-e2e` (Playwright) | A real Chromium, downloaded on first run | Yes — dedicated CI job via the `ui-e2e` Maven profile — 27 tests over 8 journeys (see §7, §8d) |

`mvn verify` runs 1,392 tests over the reactor and enforces the per-module coverage floors below.

The e2e tests drive the engine exclusively through its public surface: upstream events
(`ProcessCreationRequested`, worker status callbacks), the `EmbeddedTaskExecutor` port, and the
repositories for assertions. No engine internals are mocked.

**Adversarial coverage runs at every level rather than in a suite of its own** (§8). A hostile
workflow definition is a unit test on the validator, a runaway one is an e2e test on the engine,
an injected business key is a JPA e2e test against a real database, and a script payload is a
browser journey — because each of those claims can only be made where it can actually be observed.
Where the tests found a real hole, the engine was hardened and the test pins the fix; those are
called out one by one in §8.

## Coverage, and what the number means

The JaCoCo gate is a **floor per module**, set just under what that module measures today and
raised as it improves. It is not a target, and it is deliberately not one number for the repository.

| Module | Floor | Alone | With the e2e runs merged in |
|---|---|---|---|
| `test-worker` | 0.85 | 90.0% | 90.0% |
| `workflow-maven-plugin` | 0.87 | 90.2% | 90.2% |
| `rule-runtime` | 0.87 | 89.1% | 89.1% |
| `shared` | 0.85 | 87.7% | **94.1%** |
| `process-index` | 0.62 | 64.0% | **84.9%** |
| `workflow-engine` | 0.62 | 68.0% | **82.2%** |
| `forms-engine` | 0.73 | 75.7% | 75.7% |
| `rule-engine` | 0.73 | 75.8% | 75.8% |

**The second column is what the gate sees; the third is what is actually exercised.** They differ
only for the modules the end-to-end suites drive from outside — the engine, the read model, and the
shared DTOs the events are made of. `forms-engine` and `rule-engine` gain nothing from the merge,
and that is the finding, not a rounding artefact: nothing in `workflow-e2e` drives a form or a rule
catalogue, so those two are covered by their own tests alone. `rule-runtime` is different again —
it is embedded in the engine's own process, so its RULE-step work already counts under its own
tests.

**Read those numbers with two things in mind.**

*The gate used to measure far less than it appeared to.* It asked for 85% of lines, and passed,
over a bundle that excluded the outbox, the schedulers, the JPA repositories, the message REST API,
the MCP tools, the autoconfiguration and the Git import — most of what carries risk in production.
The exclusion list is now two entries: generated protobuf/gRPC stubs, and the Vaadin view classes
whose behaviour is the framework's rendering. Everything else is measured. Over that honest scope
the repository sits at **73.4%** per module, **83.2%** aggregated.

*Per-module figures undercount the engine.* JaCoCo attributes coverage to the module whose tests
ran, and the end-to-end tests live in `modules/workflow-e2e`, so everything they exercise in
`workflow-engine` — the relay, the state machine, compensation, timers — counts for neither. The
aggregated figure is the true one:

```bash
mvn -B -ntp test
CLI=~/.m2/repository/org/jacoco/org.jacoco.cli/0.8.13/org.jacoco.cli-0.8.13-nodeps.jar
java -jar $CLI merge modules/*/target/jacoco.exec --destfile /tmp/merged.exec
java -jar $CLI report /tmp/merged.exec \
  --classfiles modules/workflow-engine/target/classes --html /tmp/coverage
```

**Read that report with the exclusions in mind, or it will tell you the wrong thing.** The CLI
knows nothing about the `<excludes>` in the root pom, so it counts the Vaadin view classes the gate
deliberately leaves out — 833 lines in `workflow-engine`, none of them covered, which is enough to
drag a genuine 82.2% back down to the 68.0% the module measures alone and make the merge look
pointless. The figures in the table above are computed over the gate's own scope: everything except
`io/mateu/workflow/infra/in/ui/**`, `io/mateu/testworker/infra/in/ui/**` and the generated gRPC
stubs.

Coverage is a floor against regression, not evidence of correctness. What the engine actually
guarantees is specified below and in the reliability and scale runs under
`modules/workflow-benchmark/k8s`, not by any percentage here.

## 1. Core orchestration (E2E, embedded + memory)

| ID | Spec |
|----|------|
| E2E-SEQ-01 | **Sequential happy path.** Given a 3-step sequential definition, when a process is created, then steps execute strictly in order, each receives the accumulated process variables, the process ends `COMPLETED` with `completionPercentage=100` and `finished` set. |
| E2E-SEQ-02 | **Variable propagation.** Variables written by a worker on step N are visible to step N+1 and stored on the process. |
| E2E-PAR-01 | **Parallel fan-out.** Steps marked `parallel: true` are all dispatched without waiting for each other; the process completes when all finish. |
| E2E-END-01 | **END step semantics.** Reaching an END step completes the process and cancels any remaining non-terminal steps. |
| E2E-COND-01 | **JEXL branching (true).** A step guarded by `preconditionExpression` runs when the expression evaluates truthy against process variables. |
| E2E-COND-02 | **JEXL branching (false).** The guarded step does not run when the expression is falsy; the process still completes via the END step. |
| E2E-COND-03 | **Fail-closed guards.** A step whose precondition references a missing variable (evaluation error) must NOT run. |
| E2E-PRE-01 | **preconditionStepId gating.** A step with a `preconditionStepId` only runs after that step is COMPLETED. |
| E2E-ANA-01 | **Built-in analytics.** After running completed and failing processes, the analytics service reports exact instance counts by status, completion/error rates, created-per-day series, per-step execution counts and durations, and flags exactly one step as the bottleneck (`AnalyticsE2eTest`). |

## 2. Failure handling (E2E, embedded + memory)

| ID | Spec |
|----|------|
| E2E-RET-01 | **Automatic retry.** A step with `retries: 2` whose worker fails twice then succeeds ends COMPLETED; the process completes; `attemptCount` reflects the retries. |
| E2E-RET-02 | **Retries exhausted → process ERROR.** When a step exhausts its retries, the step ends `ERROR`, successors do NOT run, and the process ends `ERROR` (never falsely COMPLETED). |
| E2E-RET-03 | **Manual step retry.** Retrying a failed step (operator action) resets it, re-dispatches it and — if it then succeeds — the process resumes and completes. |
| E2E-RET-04 | **Manual process retry.** `RetryProcessUseCase` resets all ERROR/TIMEOUT steps and resumes the flow. |
| E2E-RET-05 | **Retry cannot revive a cancelled process.** Retrying a failed step of a CANCELLED process is a no-op. |
| E2E-COMP-01 | **Compensation (saga).** A `compensable` step that exhausts retries triggers its `compensationStepId` step; the compensation executes and the process ends `ERROR`. |
| E2E-TIME-01 | **Step timeout.** A step with `timeout` whose worker never responds transitions to `TIMEOUT` via the timeout scheduler (works in memory mode too), the worker receives `TaskCancellationRequested`, and retry/failure semantics engage. |
| E2E-CANC-01 | **Cancellation mid-flight.** Cancelling a RUNNING process marks it CANCELLED first, cancels non-terminal steps, publishes `TaskCancellationRequested` for in-flight ones, and never dispatches new steps during cancellation. |
| E2E-CANC-02 | **Late worker report after cancellation.** A `COMPLETED` report arriving for an already-CANCELLED step is ignored (terminal-state guard). |
| E2E-USER-01 | **User task.** A `USER_TASK` step dispatches a `complete-form` task carrying `formId` as a variable; completing it advances the flow. |
| E2E-USER-02 | **User task without formId fails visibly.** The step ends ERROR through the normal failure pipeline (process ends ERROR after retries), never freezing the process. |

### Numbers, dates and the night the clocks change

| Test | What it proves |
|---|---|
| `DecimalGuardE2eTest` | `amount > 1000` decides by the amount, cents included; a guard that cannot be evaluated says so in the process log. |
| `ExactNumbersE2eTest` | Decimals and 64-bit ids go through REST, `input` and `sum` digit by digit. |
| `ClockChangeE2eTest` | Timers, timeouts, `until` and throttle last what they say across both clock changes. |
| `UnrepresentableDateE2eTest` | A date out of range fails its step. |
| `JsonFunctionsE2eTest`, `SearchAttributeExampleE2eTest` | `jsonParse`, the date functions and search attributes over variables that hold JSON or epoch milliseconds. |

### Rollbacks and locks where two features meet

Each of these works on its own; the tests are about the pair.

| Test | What it proves |
|---|---|
| `EngineResolvedCompensationE2eTest` | A compensation, its fallback, a group's undo and a retried on-timeout step can be a `PUBLISH_EVENT` or a `TRANSFORM`. |
| `SharedCompensationFallbackE2eTest` | The fallback of a compensation two steps share settles one step's work, and the other's is still undone. |
| `CompensatingEndFallbackE2eTest` | A fallback runs in the rollback of an `END` with `compensate: true` too. |
| `RetryFromAHandledGroupE2eTest` | *Retry from step* is refused once a group in its path was undone and routed. |
| `InterruptedGroupRecoveryE2eTest` | A group that is undoing its work survives a cancel and retry, and a parent's rollback. |
| `GroupTimeoutRetryE2eTest` | A retry after a group's timeout gives the group its time again. |
| `LateCompletionAfterATimeoutE2eTest` | Work reported done after its timeout failed the process is undone. |
| `LoopWithTimeoutRouteE2eTest` | Each pass of a loop has its own timeout route. |
| `LockQueueWithinAProcessE2eTest` | Two branches queued for one lock both go on; a step cancelled in the queue never takes it. |
| `CompensationAndLockVariantsJpaE2eTest` | The first and the last over JPA and the outbox relay. |
| `LateWorkOfAFailedProcess…` (memory, SQL, MongoDB) | What is undone late is undone under the process's locks, also when it queued for them with a step it has cancelled since; a worker that never answers does not hold up the next process; nothing is undone in a cancelled process. |
| `AFailedChildAndItsParent…` (memory, SQL, MongoDB) | A child that undoes itself is started again; a failed child picked up by an operator, by any door, takes its parent along, and is refused, and its log says so, when the parent no longer waits for it. |
| `AnOperatorStepsInHalfWay…` (memory, SQL, MongoDB) | A group cancelled while it undoes its work undoes each item once; two overlapping locks and a retry from the first do not block each other. |

### Generated cases

`GeneratedCasesE2eTest` (package `generated`) makes definitions up from a seed — sections, `forEach`, children of children, groups, compensations, `processLock` — starts one to three processes of them, and plays a sequence of answers, failures, clock jumps, messages and operators, two of them at once now and then. It checks after every action that nothing done is forgotten or done twice and that one process at a time is inside a lock, and at the end that everything ended, was undone when it had to be, and left no lock behind. What a process undoes counts as being inside the lock it was done under, a `processLock` or a section. It judges by what the worker saw.

The suite plays the same seeds every time: 1,000 in memory, 450 more from 1,000,000,000 on, where most of what there is are children and operators at them, and 30 on H2 with the node restarting, in about a minute. By hand, any others, on any store:

```bash
# <many> seeds from <first>; generated.restarts: how often the node restarts (0 never, 6 about once in 20 actions)
mvn -pl modules/workflow-e2e -am test -Dtest='GeneratedCasesE2eTest#asAskedFor' -Dsurefire.failIfNoSpecifiedTests=false \
    -Dgenerated.store=memory -Dgenerated.first=100000 -Dgenerated.many=10000

# On H2; on PostgreSQL add -Pdb-tests -De2e.database=postgres -De2e.jdbc.url=… -De2e.jdbc.user=… -De2e.jdbc.password=…
#   -Dgenerated.store=jpa   -Dgenerated.restarts=6
# On MongoDB (a container is started, or -Dmongo.nodes.uri=mongodb://…)
#   -Dgenerated.store=mongo -Dgenerated.restarts=6
```

**It is a net for what nobody thought of, not a proof.** Put back one at a time, about half of the faults its authors had just fixed in the engine go unseen with the seeds of the suite; the tests written by hand see them all. What takes a precise sequence is what it misses: a retry of a compensation cut half way, a restart in the middle of a section, an answer after a cancel. It makes up no message or person's task with a compensation, no permissions, and one node only; and a child only shares a lock with its parent where neither can wait for the other. So a fix gets a test of its own.

A failure prints the seed, the definitions and the sequence, after taking out what it does not need. The same seed gives the same case until the generator changes: write the test of a bug it finds by hand, from what it printed, and do not rely on the seed. `-Dgenerated.reduce=0` skips the reducing, `-Dgenerated.log=DEBUG` shows the engine's log.

## 3. Timers, messages and scheduled starts (E2E, embedded + memory)

| ID | Spec |
|----|------|
| E2E-TIMER-01 | **Timer step (duration).** A `TIMER` step with an ISO 8601 `duration` (e.g. `PT0.5S`) durably pauses the process: no task is dispatched for it, successors do not run while it is PENDING, and once the duration elapses the timer scheduler completes the step and the flow resumes to COMPLETED. |
| E2E-TIMER-02 | **Timer step (absolute date from variable).** A `TIMER` step with `untilVariable` fires when the ISO 8601 date-time carried by that process variable passes; the process completes only after that moment. |
| E2E-TIMER-03 | **Misconfigured timer fails visibly.** A `TIMER` step whose `untilVariable` is missing from the process ends ERROR through the normal failure pipeline (process ends ERROR), never freezing the process. |
| E2E-MSG-01 | **Message correlation happy path.** A `MESSAGE` step durably pauses the process: no task is dispatched for it and successors do not run while it waits. A `MessageReceived` with the step's `messageName` and the process `businessKey` as correlation key completes the step, merges the message variables into the process (visible to successors) and the flow resumes to COMPLETED. |
| E2E-MSG-02 | **Correlation mismatch does not advance.** A message with the right name but a non-matching correlation key leaves the step PENDING and dispatches nothing; a later correctly-correlated message still gets through. |
| E2E-MSG-03 | **Timeout on a waiting MESSAGE step.** A `MESSAGE` step with `timeout` that receives no message transitions to `TIMEOUT` via the timeout scheduler and the normal retry/failure semantics engage (retries: 0 → process ERROR). |
| E2E-MSG-04 | **Correlation by JEXL expression.** A step with `correlationExpression` correlates by the expression's value over process variables instead of the businessKey (which no longer matches); fail-closed like preconditions. |
| E2E-MSG-05 | **Messages are ignored, not buffered.** A message arriving when no step is waiting for it is dropped: a process created afterwards still waits, and only a redelivery resumes it. This is the documented delivery contract (at-least-once upstream: the sender retries). |
| E2E-MSG-06 | **A correlation key that moves while the step waits.** The key is materialised on the step execution so an arriving message can be matched by index. A parallel branch that writes the very variable the `correlationExpression` reads moves it: the key armed at start stops matching and the new one correlates. Correlation reads the process as it is now, not as it was when the wait began. |
| E2E-CRON-01 | **Cron-scheduled process starts.** An ACTIVE definition with a `cronExpression` gets process instances created automatically at each occurrence; business keys are derived deterministically from the occurrence time (no duplicate instances per occurrence) and the instances run to COMPLETED. |
| E2E-EVT-01 | **Event triggers start processes.** An event matching a trigger's destination and type (exact or `*` wildcard) whose filter holds starts the definition with the variables the trigger maps (default: `data`'s members); a filter that does not hold, a DISABLED definition and a paused trigger start nothing, and resuming does not replay. `EventTriggerE2eTest`, `EventTriggerJpaE2eTest`. |
| E2E-EVT-02 | **An event is used once per receiver.** Delivering the same event (CloudEvents source + id) again starts no second process (duplicate reported per trigger); another event rendering the same author business key collapses into the existing process. |
| E2E-EVT-03 | **onEvent waits.** A WAIT_FOR_MESSAGE with `onEvent` is completed by an event whose rendered correlation key matches its `correlationExpression`, merging the variables it maps; another key or a filtered-out event leaves it waiting, and the same event redelivered is not correlated into the process's next wait for the same message. |
| E2E-EVT-04 | **Loopback.** In embedded mode a PUBLISH_EVENT of one workflow starts another workflow whose trigger names that destination and type. |

## 4. Idempotency, consistency, security

| ID | Spec |
|----|------|
| E2E-IDEM-01 | **Duplicate creation events.** Two `ProcessCreationRequested` deliveries with the same `businessKey` produce exactly one process. |
| E2E-IDEM-02 | **Duplicate dispatch.** A duplicate `TaskExecutionRequested` for a step already past PENDING is ignored (worker executes once). |
| E2E-IDEM-03 | **Duplicate message delivery.** Two identical `MessageReceived` deliveries complete the waiting `MESSAGE` step exactly once (terminal-state guard under the process lock); the successor executes once and the process completes normally. |
| E2E-LOCK-01 | **Stale process write rejected.** A writer holding a copy read before another committed is rejected with an optimistic-locking failure instead of silently overwriting. This is the fence for the one hole in Kafka's ownership guarantee: a consumer group assigns a partition to one consumer, but during a rebalance the outgoing pod can still be in flight on a record the incoming one now owns. |
| E2E-LOCK-02 | **Stale step-execution write rejected.** The same for the other aggregate a running process mutates. |
| E2E-LOCK-03 | **A never-persisted aggregate still inserts.** The version doubles as Spring Data's "never persisted" signal, so getting it wrong turns every creation into an update of a row that is not there. |
| E2E-OPS-01..05 | **Operator actions travel as events.** Pause, resume, cancel, retry-process and retry-step are published keyed by the process and carried out by the pod that owns it, instead of running wherever the UI click or MCP call landed. Six handlers that nothing else exercises; the routing itself is covered by the keys in DIST-11. |
| E2E-OPS-06 | **Restart runs the succeeded steps again.** A restart request re-runs the whole process from the top: a step that had already completed is invoked a second time, which is what separates a restart from a retry. |
| E2E-OPS-07 | **A cancelled process can be picked up again.** Retry from failure revives the cancelled steps — cancellation is what every unfinished step was set to — and the process runs to completion. |
| E2E-OPS-08 | **A cancelled process can be restarted from the beginning**, the same as a failed one. A process that is still RUNNING is refused by both, in the use case rather than in the button, because the list applies them to a selection. |
| E2E-GUARD-01 | **A condition on one incoming link.** A step whose guarded link's condition holds runs, and the process completes. The condition is written on the link, not on the step, so it says when arriving *by that route* counts. |
| E2E-GUARD-02 | **A false link condition holds the step.** The step the link names has COMPLETED and the other link is clear, yet the step does not run: "wait for all of them" is read literally, so an unsatisfied link waits rather than being dropped. |
| E2E-GUARD-03 | **The held step is not tidied away.** The engine's implicit completion — cancel what is left and finish, when nothing can run — must not fire around a step held by a link condition, or the hold would silently become a cancellation. The process stays RUNNING. |
| E2E-GUARD-04 | **The step-level `preconditionExpression` still skips**, rather than holding, so every definition written before links could carry conditions keeps its behaviour. |
| WD-STATUS-01 | **One status, two sources.** A workflow is open for business only if both its definition and the runtime say so, and the stricter of the two wins. Clearing the runtime status does not lift a declaration — the file is a floor. |
| WD-STATUS-02 | **A re-import keeps the operator's decision** and replaces only the declaration, instead of putting back into service whatever had been disabled. |
| WD-STATUS-03 | **Creation is refused** for a workflow closed by either source — the path the cron scheduler checked and process creation did not. |
| WD-STATUS-04 | **The older spellings still read.** `disabled: true` and `archived: true` in a file, and a legacy `status: DRAFT/ACTIVE`, are adopted into the one status; a file using them does not parse without that adoption. |
| E2E-DLQ-01 | **Embedded mode parks what it cannot process.** With no dead-letter topic, the outbox table is the queue and its `Error` status is the resting place — visible, and replayable by putting the row back to `Pending`. The alternative is not "dropped" but "retried every cycle for ever", so a healthy process is asserted to keep running alongside a parked message. |
| UNIT-ROUTE | **Unkeyed reports are re-routed, not handled locally.** In kafka mode a worker that does not echo the process leaves its report unkeyed, so it can land on a pod that does not own it — the last way two pods reach the same process once the lock is gone. `UnkeyedEventRouterTest` pins that such a report is re-published carrying the process, that a keyed one is left alone, and that nothing happens outside kafka mode. |
| UNIT-VAL-01 | **Definition validation.** Definitions with duplicate step ids, dangling `preconditionStepId` or dangling `compensationStepId` are rejected by `checkInvariants`. |
| E2E-SEC-01 | **JEXL sandbox.** A precondition attempting `''.getClass().forName('java.lang.Runtime')…` (or any reflection/System access) does not execute code and — being an evaluation error — the guarded step does not run. |
| UNIT-SEC-02 | **Webhook signature.** Malformed HMAC hex in `X-Hub-Signature-256` yields 401 (not 500); missing signature when a secret is configured yields 401. |
| UNIT-OUT-01 | **Outbox message-type allowlist.** Outbox rows whose `messageType` is not an `io.mateu.*` class are parked as `Error`, never loaded. |

## 5. Durability (E2E, embedded + JPA/H2)

Runs the engine with `workflow.persistence=jpa` against H2 (PostgreSQL mode), exercising the
real `outbox_message_entity` table, the `EmbeddedOutboxRelay` poll loop and the JDBC-backed
repositories and advisory locks. `AbstractJpaE2eTest` is the async-aware harness (events are
relayed, so tests await terminal state); each method runs in a fresh context because these
tests share real DB + relay threads + JVM-static H2 locks.

| ID | Spec | Status |
|----|------|--------|
| E2E-JPA-01 | **Happy path through the outbox.** Every domain event flows through the outbox table and the relay; the process completes and all of this run's outbox messages end `Sent` (none `Pending`, none `Error`). | ✅ `JpaDurabilityE2eTest` |
| E2E-JPA-03 | **Failure semantics on JPA.** Retries exhausted → step `ERROR`, process `ERROR` — identical to memory mode (memory/JPA state-machine parity). | ✅ `JpaDurabilityE2eTest` |
| E2E-OUT-POISON | **Outbox poison message.** A row whose `messageType` is not an `io.mateu.*` class is parked as `Error`, never retried forever (validates the allowlist added during the audit). | ✅ `JpaDurabilityE2eTest` |
| E2E-CRASH-01 | **Crash recovery / durable resume.** Node A (relay disabled) creates a process whose `ProcessCreated` event is durably parked in the outbox, then "crashes" (context closed). Node B boots against the same database with the relay enabled and drives the process to completion — no work lost. Two real Spring contexts over one file-based H2. | ✅ `CrashRecoveryE2eTest` |

## 6. Distributed suite (implemented — `modules/workflow-dist-e2e`)

Runs the real distributed topology with Testcontainers: one PostgreSQL and one Kafka
container, orchestrator "pods" booted as separate Spring contexts in `kafka` + `jpa` mode
(each with its own Kafka consumers, connection pool, outbox relay and background threads)
and a programmable Kafka worker (`WorkerStub`) consuming `downstream` / reporting on
`upstream` — the same wiring as `apps/orchestrator-standalone-app`. Topics get 6 partitions
so two pods in the `orchestrator-group` genuinely share event traffic. Processes are created
by publishing `ProcessCreationRequested` JSON onto the `upstream` topic, exactly like an
external producer; assertions read PostgreSQL directly so they survive pod kills. The module
is excluded from the default build (needs Docker); it runs under the `dist-e2e` Maven
profile and a dedicated CI job.

| ID | Spec | Status |
|----|------|--------|
| DIST-01 | **Kafka mode happy path.** Orchestrator + Kafka worker: a process created through the upstream topic completes; each step is executed exactly once by the worker; every domain event flows through the outbox and ends `Sent`. | ✅ `Dist01KafkaHappyPathTest` |
| DIST-02 | **Crash recovery (distributed).** Kafka + Postgres variant of E2E-CRASH-01: the orchestrator is killed after a step's completion is committed but before the next dispatch (the test holds the relay's advisory lock, so the domain event is durably parked `Pending` — the exact state a crash between commit and publish leaves). A fresh pod resumes from the outbox and completes the process. | ✅ `Dist02CrashRecoveryTest` |
| DIST-03 | **Two orchestrator pods.** Both consume events for the same processes (multi-partition topics, shared consumer group); advisory locks guarantee each step is dispatched exactly once — asserted on worker-side execution counts across 20 concurrent processes. | ✅ `Dist03TwoOrchestratorsTest` |
| DIST-04 | **Worker crash / redelivery.** A worker that dies mid-task (takes the task, never reports): the step times out (3 s), is retried, the second execution succeeds and the process completes. | ✅ `Dist04WorkerCrashTest` |
| DIST-05 | **Load smoke.** N=500 concurrent processes (3 ACTION steps each → 1,500 task executions) through two orchestrator pods complete within the 300 s bound; no lost or stuck instances. Measured: **11.3 s wall clock → 44.1 process instances/second** (engine-side window 8.4 s → 59.7 PI/s, first creation → last completion) on an Apple M3 Max with default settings — the baseline published in the comparison guide. | ✅ `Dist05LoadSmokeTest` |
| DIST-06 | **Kafka broker outage mid-flight.** With consumers already bound, the broker container is stopped while a process is held mid-flight; events park in the transactional outbox and, once the broker returns, the process reaches COMPLETED with the outbox fully drained. | ✅ `Dist06KafkaOutageRecoveryTest` |
| DIST-07 | **Kafka down at startup.** With bounded binder admin/request timeouts and binding retry (the config now in the standalone apps), the orchestrator boots promptly while the broker is paused; once the broker resumes the consumers bind and a process created through the upstream topic completes. | ✅ `Dist07KafkaDownAtStartupTest` |
| DIST-08 | **PostgreSQL down at startup.** With DB-resilient settings (lazy pool, `ddl-auto: none`, explicit dialect), the pod boots without a database; once PostgreSQL is reachable it drives a process parked mid-flight (Pending outbox row — the DIST-02 crash window) to completion and runs brand-new processes end to end. | ✅ `Dist08PostgresDownAtStartupTest` |
| DIST-09 | **Concurrent outbox claim.** Two sessions claim batches of pending outbox messages at the same time: both get a full batch, the batches do not overlap, neither waits on the other, and a third finds nothing left to claim. The relay is no longer a leader-elected singleton, so relay throughput grows with the cluster; this must run on real PostgreSQL, since H2 locks every row the claim matches rather than only those it returns and a second claimer there comes back empty. |
| DIST-10 | **Concurrent processes on a small connection pool.** 40 processes run through a pod whose pool holds 3 connections, and all complete. Per-process exclusion is a row lock held by the transaction the work already runs in, so a critical section costs one connection; when it was an advisory lock it cost two — the lock's own session plus the work's — and the pool, not the database, capped concurrency, with a wedge rather than a slowdown past the limit. Verified to discriminate: restoring the two-connection shape exhausts the pool and the test times out. |
| DIST-11 | **Partition ownership.** Every event of a process carries that process as its Kafka key, so all of them hash to one partition — which a consumer group hands to exactly one pod. Read off the topics directly rather than inferred: a key that silently fails to be written leaves every event round-robining as before, and nothing else would look different. This is what per-process serialization and ordering rest on. |
| DIST-13 | **A whole saga driven by a scenario, through the real test worker.** Every other test here programs its worker from Java in this JVM, which proves the engine and proves nothing about the worker anyone would test with. This one boots `modules/test-worker` — the code `apps/worker-standalone-app` ships — on its own topic, and the only instruction it gets is the `TEST_CONFIG` variable on the process: a happy path that hands variables and a log line back, a failure that rolls the saga back with its reason on the process log, `failuresBeforeSuccess: 2` answered by the engine's retries (3 attempts, counted the same on both sides), a `NO_REPLY` step timed out by the engine, and two processes disagreeing about the same task at the same time. Assertions read the engine's tables and the worker's `received_task` out of the same schema. | ✅ `Dist13TestWorkerScenariosTest` |
| DIST-12 | **An unprocessable event is parked, not dropped, and does not stall the traffic around it.** Real traffic is driven with a report for a step execution the engine has never heard of mixed into it: the real processes finish, and the poison event turns up on the dead-letter topic unchanged. Both halves matter — a poll batch shares transactions, so the scope is one process, and within it each event is tried on its own; and an event the engine gives up on has to be visible somewhere. |

### Synchronous invocation (distributed)

| ID | Spec | Status |
|----|------|--------|
| DIST-23 | **Reply recorded on another pod.** Two pods; invocations land on the first while the Kafka workers' replies are consumed by the partition owner, which reaches the REPLY about half the time. With the waiters' poll at 10 s, every caller is answered well inside it — by PostgreSQL NOTIFY (or locally). | ✅ `Dist23ReplyOnAnotherPodTest` |
| DIST-24 | **The waiting pod dies.** The caller's wait ends with the pod; the process finishes on the survivor; a retry with the same idempotency key there gets the one reply — no second process, each step run once. | ✅ `Dist24WaitingPodDiesTest` |
| DIST-25 | **Broker outage during an invocation.** Accepted with the broker paused (creation needs only the database), answered 202 at the deadline; after the broker returns the process finishes, the reply is there, no Error or stranded inline claims. | ✅ `Dist25BrokerOutageDuringSyncTest` |
| DIST-26 | **Two shards.** An invocation is placed on the shard that received it (idempotency and business keys claimed in the fleet placement store); a retry on the other shard is refused `ON_ANOTHER_SHARD` naming the owner, and creates nothing. | ✅ `Dist26ShardedSyncInvocationTest` |
| DIST-27 | **Inline drive vs partition owner.** A two-worker FORK: the receiving pod dispatches inline while a worker reply may land on the owner — two writers for a moment. Every step runs exactly once, every caller is answered. | ✅ `Dist27InlineAgainstPartitionOwnerTest` |
| DIST-28 | **NOTIFY listener killed.** The listeners' backends are terminated; callers are still answered (poll), and the listeners come back. | ✅ `Dist28ReplyListenerKilledTest` |
| DIST-29 | **PUBLISH_EVENT over Kafka.** A process publishes a domain event to a configured destination; it lands on the mapped topic once, keyed and with its CloudEvents `ce_*` headers, after the step completed. | ✅ `Dist29PublishEventOverKafkaTest` |
| DIST-32 | **Domain events in over Kafka.** A binary-mode CloudEvent produced twice onto a destination's topic, with two pods in the consumer group, starts the triggered workflow once (one STARTED receipt); an event on another topic completes its `onEvent` wait, correlated by the record key, while another key's does not. | ✅ `Dist32InboundEventsOverKafkaTest` |
| DIST-33 | **A record the broker will never take.** A task, a fan-out, a worker's reply, an inbound event and a dead letter larger than one Kafka record, and a task for a name that is no topic. Each fails its own step, or is parked, and the processes behind it go on. The control of each class sends the same thing small. | ✅ `OversizedTaskFailsItsStepTest`, `OversizedFanOutLeavesTheOutboxMovingTest`, `OversizedReplyFailsItsStepTest`, `OversizedInboundEventIsParkedTest`, `OversizedDeadLetterIsOutlinedTest`, `InvalidTopicFailsItsStepTest` |
| DIST-34 | **A good reply polled with a defective event of its process.** Only the defective one is parked; the process completes. | ✅ `GoodReplyBesideAPoisonOneTest` |
| DIST-35 | **A topic named like a bean** is created with its own Kafka settings. | ✅ `BeanNamedTopicSettingsTest` |
| DIST-41 | **`overlap: skip` over Kafka.** A schedule catching up after an outage has one process at a time, though each is created asynchronously. | ✅ `Dist41CronOverlapOverKafkaTest` |
| DIST-42 | **A date no column can hold** ends its timer in ERROR over PostgreSQL, instead of leaving the process RUNNING. | ✅ `Dist42UnrepresentableDateOverPostgresTest` |
| DIST-44 | **One process per business key in a sharded fleet**, whichever door starts it: the API on two shards, the API and an event, an event delivered again through another shard, with the registry empty, and while the key's shard is drained and after it is retired. | ✅ `Dist44ShardedStartsTest` |
| DIST-45 | **Commands and messages across shards.** A broadcast completes its wait whichever pod consumes it, a failed step is retried from another shard, and a command for a process the fleet does not know is refused. | ✅ `Dist45ShardedCommandsAndMessagesTest` |
| DIST-46 | **`overlap: skip` across shards.** A schedule has one process at a time although every shard scans it. | ✅ `Dist46ShardedCronOverlapTest` |
| — | **MariaDB in its default isolation (REPEATABLE READ), 11.8.** Two pods, 400 processes over 8 lock keys, and steps that start waiting while their message is being kept: none stops for good. | ✅ `MariaDbRepeatableReadTest` |
| — | **An encryption key missing for a while in Kafka mode.** What arrives for the processes that need it (worker answers, the engine's own events) waits and goes on by itself once it is back; the others go on meanwhile in the same partitions; only a start sealed with it, which has no process yet, goes to `dead-letter`. | ✅ `Dist35SensitiveVariablesOverKafkaTest`, `MissingKeyInKafkaModeTest` |
| — | **What waits for that key, what must not, and what is lost.** A record whose key no column takes does not stop its partition (`MissingKeyInKafkaModeTest` and its twins for PostgreSQL, MariaDB and Oracle); an answer that does not open though its process does holds nothing: the good answers of its retry, its other branches and its other items count, and its process times out and can be cancelled; a process whose own key is missing past its deadline neither times out nor is asked for its work again, and the scans add no rows; a pod killed with SIGKILL while it keeps a batch, or that loses its partition meanwhile, loses and repeats nothing. | ✅ `Dist43WaitingForAKeyTest` |
| BENCH | **Sync latency, fast path on/off, 1 and 2 pods** — opt-in (`-Dbench.sync=true`), prints p50/p95/p99. | `SyncLatencyBenchmarkTest` |

Embedded suite (`modules/workflow-e2e`): `ReplyStepE2eTest`/`ReplyStepJpaE2eTest` (REPLY recorded with
the transition), `SyncInvocationE2eTest` (over Spring MVC: reply, early reply, deadline → 202 → GET,
retries, refusals), `SyncInvocationJpaE2eTest` (through the relay; six concurrent same-key requests →
one process), `SyncInvocationStreamE2eTest` (SSE), `SyncInvocationFailureE2eTest` and its JPA twin (the
failure contract in both modes, cancellation, silent end, busy lock WAIT/FAIL), and the fast path —
`InlineFastPathJpaE2eTest` (relay switched off: only the inline drive can move the process),
`InlineBudgetJpaE2eTest`, `InlineCrashRecoveryE2eTest` (a node dies inside an embedded worker with the
row claimed; another node finishes it).

On-timeout routing and sagas (`modules/workflow-e2e`): `TimeoutRouteSagaE2eTest` (E2E-TIME-02) — a step
that times out and routes to its `onTimeoutStepId` after a compensable step completed: the flow carries on
to `END` and nothing is compensated (it used to do both). Unit: `CompensationServiceTest`.

Moments (`modules/workflow-e2e`): `MomentE2eTest` — E2E-MOMENT-01 a TIMER fires 3 days before check-in in
the hotel's zone (Asia/Tokyo); 02 a moment already past fires at once; 03 `ifPast: timeout` takes the
on-timeout route; 04 without a route fails the process; 05 a `deadline` times a WAIT_FOR_MESSAGE out
without spending its retries; 06 the check-in moves (a message) and the timer follows. `MomentJpaE2eTest`
repeats 06 on the durable path (the scheduler finds the moved timer through the indexed `deadlineAt`).
Units: `MomentRulesTest`, `MomentsTest` (DST both ways), `StepMomentTest`, `SpecValidatorTest`.

HTTP_CALL / PUBLISH_EVENT / templates (`modules/workflow-e2e`): `PublishEventE2eTest` and its JPA twin
(the event published once, after the step completed; unknown destination → ERROR),
`HttpCallDispatchE2eTest` (the rendered request reaches `http-call@1`; a `[non-retryable]` failure skips
retries), `HttpCallE2eTest` (the real `worker-http` against a local server: output mapping, 4xx final and
compensated, 5xx retried), and `ReplyStepE2eTest` (`replyTemplate`). Units: `TemplatesTest`,
`TemplateSyntaxTest`, `HttpCallRulesTest`, `ExternalEventRendererTest`, `ExternalEventSenderTest`,
`HttpRequestRendererTest`, and `modules/worker-http` (`HttpCallHandlerTest`, `HostGuardTest`,
`SecretResolverTest`).

LLM_CALL (`modules/workflow-e2e`): `LlmCallDispatchE2eTest` (the rendered prompts reach `llm-call@1`; a
final failure — a provider 4xx — skips retries; an ordinary one spends them) and `LlmCallE2eTest` (the real
`worker-llm` against a stub `ChatModel`: structured answer → variables → REPLY, usage and metrics; an
answer that never matches its `responseSchema` spends the retries and the saga compensates). Units:
`LlmCallRulesTest`, `LlmRequestRendererTest`, `SpecValidatorTest`, and `modules/worker-llm`
(`LlmCallHandlerTest`: no provider is ever called). Provider APIs are never called from CI.

## 7. The UI, in a browser (`modules/workflow-ui-e2e`)

Everything above drives the engine through its ports. These drive it the way an operator does:
a real browser, a real click, a real wait for the screen to catch up.

**Playwright rather than Selenium**, because the UI is nested *open* shadow roots four deep
(`mateu-ui` → `mateu-ux` → `mateu-app` → `vaadin-*`). Playwright's selector engines pierce open
shadow roots; with WebDriver every step would mean walking `shadowRoot` by hand.

**Selectors are text, isolated behind page objects.** The UI exposes no test hooks — Mateu emits a
fresh UUID as every component's id on every render — so there is nothing stable to select by except
custom element names and the words on screen. Selecting by visible text is the right thing for a
test that claims to simulate a user, and it does couple these tests to the UI's copy: keeping every
such selector in `io.mateu.workflow.uie2e.pages` makes a renamed button one edit instead of many,
and is where `data-testid` would land if the framework grows them.

**Assertions wait, they never sample.** An operator action does not perform anything — it publishes
a request that the pod owning the process carries out, after which the detail view's two-second
poll notices. So every assertion is on what the badge *becomes*.

| ID | Spec | Status |
|----|------|--------|
| UI-NAV-01 | The Workflow menu offers Definitions, Processes, Steps and Analytics — the engine's navigation contract with any app that embeds it. | ✅ |
| UI-NAV-02 | A started process appears in the list, under its workflow's name. | ✅ |
| UI-NAV-03 | The list is columned Id / Name / Status / Created / Started / Finished. | ✅ |
| UI-NAV-04 | A process that completes is *shown* as Completed, not merely recorded as such. | ✅ |
| UI-NAV-05 | Search narrows the list. Asserted on the grid's own item count: `vaadin-grid` reuses its cell elements, so a filtered-out row is still in the DOM holding its old text. | ✅ |
| UI-DET-01 | Opening a process shows its id, name and outcome. | ✅ |
| UI-DET-02 | The detail offers all six tabs: Diagram, Steps, Messages, Errors, Resources, Variables. | ✅ |
| UI-DET-03 | The diagram draws the steps of the definition — the one part of this UI with no equivalent in the API. | ✅ |
| UI-DET-04 | The Steps tab lists what ran, by step id. | ✅ |
| UI-DET-05 | A rolled-back saga shows COMPENSATED, its compensation step, and the reason in the Errors tab. | ✅ |
| UI-DET-06 | "Back to list" returns to the list with the process still in it. | ✅ |
| UI-OPS-01 | Pausing a running process stops it — the click reaches the engine and the badge becomes Paused. | ✅ |
| UI-OPS-02 | Cancelling asks first and only acts on confirmation. | ✅ |
| UI-OPS-03 | A running process is offered Pause and Cancel, and *not* Resume. | ✅ |
| UI-OPS-04 | Resuming a paused process sets it running again. | ⛔ Disabled — the detail never renders "Resume process" (see below) |
| UI-OPS-05 | "Retry from failure" re-drives a rolled-back process. | ⛔ Disabled — the detail never renders it |
| UI-OPS-06 | A paused process is offered Resume. | ⛔ Disabled — same cause |

### What these found

**Three of the five operator actions are missing from the process detail.**
`SimpleProcessViewModel` declares cancel, pause, resume, retry and restart, all `@Toolbar` and none
`@Hidden`. Only cancel and pause are ever rendered — in either state of the "⋯" expander, at any
window width, and whatever the process status. Confirmed by hand against
`testbench/workflow-embedded`, outside the tests. An operator therefore cannot resume, retry or
restart from the screen showing the process that needs it, which is precisely what `retryProcess`'s
javadoc says it is for. The list page offers Retry and Restart against a selection, which is the
workaround. The three specs above are written and disabled; they should pass unchanged once the
toolbar renders them.

**The engine did not apply its own schema in this application.** `WorkflowSchemaAutoConfiguration`
loaded but its initializer was conditioned away: `@ConditionalOnSingleCandidate(DataSource.class)`
asks whether the data source's *bean definition* is visible when the condition runs, and it is not.
The engine's own unmanaged-schema warning fired and `ddl-auto=validate` then failed on the missing
tables, which is the sequence that warning exists to produce instead of silence. **Fixed** by
PR #163, which found the same cause reached further than this — not one migration was being applied
in any of the three standalone apps either. The workaround this module carried is gone; these tests
run on the engine's own migrations.

### Running them

```bash
mvn -Pui-e2e -pl modules/workflow-ui-e2e -am verify
```

The first run downloads a Chromium (~150 MB). Every test leaves a screenshot and the rendered HTML
under `target/ui-e2e/`, passing or failing — a browser test that fails in CI is unreadable from a
stack trace, and the question is always "what was on screen?".

## 8. Hardening — hostile definitions and hostile input

Everything a workflow engine is given is written by somebody else. A definition arrives from a git
repository or from the editor; a business key and a variable arrive from an upstream record, the
REST message API, an MCP call or a form. None of it is the engine's own code, and the bar these
tests hold is not "the engine rejects it" but **the engine survives it**: bad input is either
refused with a message naming what is wrong, or accepted and unable to hurt a running process.

Two of these were written against a hole and are green because the hole was closed.

| ID | Spec |
|----|------|
| HARD-EXPR-01..05 | **Expression size and shape** (`ExpressionGuardTest`). Every JEXL expression clears a length and a bracket-nesting ceiling before a parser sees it, and a stack overflow during evaluation surfaces as an ordinary exception. Nesting is depth, not volume, so a long boolean chain still passes. |
| HARD-JEXL-01 | **Reflection yields nothing to call a method on.** `RESTRICTED` denies by returning null as often as by throwing, so the assertion is on the value: never a `Class`, `ClassLoader` or `Runtime` for the next term to use. `''.class` resolves and is a dead end — every property off it is denied. |
| HARD-JEXL-02..04 | **A guard cannot loop, recurse, assign or instantiate**, so it cannot spin an orchestration thread, cannot rewrite the process variables it is reading, and cannot reach a class the permissions would have allowed. |
| HARD-JEXL-05 | **An over-nested expression fails as an exception, not as an `Error`.** *This was a real hole.* A few thousand brackets overflow JEXL's recursive-descent parser, and `StackOverflowError` is an `Error` — it went straight through every fail-closed `catch (Exception)` around a guard and unwound the orchestration thread (the Kafka consumer, the timer scheduler) instead of failing the one step whose definition was bad. |
| HARD-JEXL-07 | **The expressions real definitions contain still evaluate.** Hardening that broke `name.startsWith('x')` would be a regression dressed as a fix. And they evaluate to an answer: `['ES','PT'].contains(country)` used to be null — false — without throwing, because JEXL answers an array's `contains` from its arithmetic and ours was not reachable. |
| HARD-JEXL-08 | **A guard cannot spend more than its work budget** (`ExpressionBudgetTest` for templates and rules). *This was a real hole.* Loop-free is not cheap: `map(1..9, a -> map(1..9, b -> …))` eight deep kept the thread that starts a process busy for twenty seconds, and `sum(1..2000000000)` took the heap. Steps, text produced and CPU time are metered per evaluation; spending the budget is an ordinary exception. |
| HARD-JEXL-09 | **A method on a value is not a way around the sandbox's limits.** `String.matches` and friends run on RE2 like `=~`; `repeat`, `replace` run within the text budget; `format`, `indent`, a list's `addAll`, a number's `pow` are refused out loud. |
| HARD-JEXL-10 | **An interpolated string cannot hide a lambda** (`LambdaGuardTest`). *This was a real hole.* JEXL parses the inside of a backquoted string on its own, so a self-calling lambda there never met the guard that refuses one. |
| HARD-DEF-01..06 | **Graph shape.** Duplicate step ids, dangling preconditions, dangling compensation, precondition cycles, unreachable steps and a second START are all refused, each with the offending id in the message. |
| HARD-DEF-07 | **A misspelled field is refused rather than silently ignored.** *This was a real hole.* The schema says `additionalProperties: false`, but validation ran against the record re-serialised to JSON — by which point Jackson had already dropped every key it did not recognise, so the check was applied to a document that could not contain an additional property. `"retires": 3` imported clean and ran with no retries, and nothing said so. The import paths now validate the document as written, before it is bound. |
| HARD-DEF-08..10 | **The file itself.** An unknown step type, a cron expression that is not one, and negative counts are refused. |
| HARD-DEF-11 | **Injection-shaped text is text.** SQL, script tags, `${jndi:…}`, template expressions, path traversal and bidirectional unicode are all accepted in a definition's free-text fields and round-trip unmangled. Refusing text because it contains an apostrophe is how a validator becomes the vulnerability. |
| HARD-DEF-13 | **Mutual recursion between workflows is bounded** (`RecursiveDefinitionE2eTest`). *This was a real hole.* `checkInvariants` refuses a PROCESS step naming its own workflow, which is the only spelling it can see — a definition is validated alone. A starting B starting A validates cleanly and spawned a generation per level for as long as the store would take rows. A runtime depth limit (`workflow.max-process-depth`, default 20) now stops it, fails the step that asked for the child over the line rather than leaving it waiting for a child that will never exist, and the assertion is exact — the number of processes tracks the configured limit, so only the limit can have produced it. |
| HARD-IN-01..02 | **A business key is a key, not a statement** (`HostileInputJpaE2eTest`, against H2 in PostgreSQL mode — injection is a property of how a statement is built, and a memory store cannot have the bug at all). A key that is a `DROP TABLE` runs its process and leaves the schema standing; a tautology matches only its own process. |
| HARD-IN-03..05 | **Hostile variable values and names round-trip exactly as sent** — supplied at creation and written back by a worker — because escaping on the way in is how a value silently stops being the value that was sent. A variable called `process.status` cannot become the status. |
| HARD-IN-06..07 | **Size and bytes that are not text.** A megabyte in one variable survives whole (truncation is worse than refusal: the process then runs on data nobody sent), and control characters do not wedge a process mid-flight. |
| HARD-IN-06b | **Past the ceiling, the creation is refused and no process exists.** The other side of the line HARD-IN-06 draws: "large" is carried, "absurd" is not, and the refusal happens before anything is written, so there is nothing half-created to clean up. |
| HARD-PATH-01 | **A value cannot climb out of its path segment**, however its `..` is encoded, in a step or in a poll (`HttpCallHandlerTest`, `HttpCallE2eTest`). Nothing is sent. |
| HARD-FILE-01 | **A link in a location does not lead a file job, or a mail attachment, out of it** (`FileLocationsTest`). Links that stay inside, as Kubernetes makes them, are followed. |
| HARD-FLOW-01 | **A waiting start that cannot be read, or that is refused every time, counts for nobody else of its key** (`FlowControlServiceTest`, `WaitingStartSetAsideJpaE2eTest`). It is set aside and tried again. |
| HARD-SEAL-01 | **A caller's value that looks encrypted and does not open is refused on the way in** (`MissingKeyScenario`), on SQL and MongoDB. |
| HARD-SEAL-02 | **Protection added to the file of a stored definition takes effect** (`ClasspathThenGitImportVersioningTest`), once, with eight engines starting together. |
| HARD-SEAL-03 | **A label, and a part of a JSON value an error quotes, are masked** wherever they are stored or shown (`MultiInstanceTest`, `SensitiveVariableProtectionTest`, `SensitiveVariablesJpaE2eTest`). |
| HARD-SEAL-04 | **The bytes of the `outbox` topic**, with sealing on and off, and engines of both settings together (`Dist35SensitiveVariablesOverKafkaTest`, `OutboxRelaySealedEventsTest`). |
| HARD-CHILD-01 | **Picking a child up is operating the processes that go on with it** (`WhoMayPickUpAChild`, in memory, SQL and MongoDB). Whoever may not operate one of them, at any level, gets the same refusal whatever its state, and nothing moves; by every door, and for a command that names nobody. |
| HARD-LIM-01..09 | **The ceilings themselves** (`InputLimitsTest`). An identifier at 255 passes and 256 does not — 255 because that is the width of `process_entity.id`, `business_key` and `awaiting_correlation_key`, and an over-long key otherwise fails in the JDBC driver inside the transaction saving a running process rather than in a check with a message. A megabyte in one variable still passes. Nothing sent is not something too big (`null` and empty are silent). And the limit that makes the others mean anything: variables that are each acceptable are refused when they add up past the per-event total, because 500 variables of a megabyte clears every other check and is still half a gigabyte. |
| HARD-LIM-10..18 | **Where the ceilings are enforced, and what a refusal is** (`UpstreamInputGuardTest`). One chokepoint — `ProcessUpstreamEventUseCase` — measures every event arriving from outside before a handler sees it: creations, messages, worker replies, log lines, injected steps, control requests. Events the engine generates for itself travel the outbox and are not re-judged, so a process that has legitimately grown large is not dead-lettered halfway through by a limit meant for its callers. The assertion that decides where a refusal lands: it is **not** retryable, so the consumer parks it on the dead-letter destination rather than redelivering something that will be exactly this size for ever. |

### 8b. Forms — hostile definitions and hostile submissions

| ID | Spec |
|----|------|
| HARD-FORM-01..03 | **A field with no id, a blank id, or a data type the renderer has no branch for** is refused. A field id is the name of the process variable its answer becomes. |
| HARD-FORM-04 | **Duplicate field ids are refused.** *This was a real hole.* JSON Schema can require each id to be present and non-empty — it did — but has no way to say they must differ from one another, so nothing checked. Two fields answering to one id make which value a downstream step reads arbitrary, and let a required field be satisfied by its namesake. Now an invariant on `Form`, mirroring `WorkflowDefinition.checkInvariants`. |
| HARD-FORM-05..06 | A field declaring **both its choices and where to fetch them**, and a **misspelled property**, are refused. |
| HARD-FORM-07 | **A label that looks like an exploit is accepted as text** — it is escaped where it renders (§8d), and refusing a label for containing a bracket would make the validator the vulnerability. |
| HARD-SUB-01..02 | **Mass assignment.** *This was a real hole.* Nothing compared what was submitted against the form that was asked for, so every posted name became a process variable: a task could be completed with fields the form does not have. A name the form does not declare is now dropped — dropped rather than refused, because the page's own component state legitimately carries keys that are not fields. |
| HARD-SUB-03..05 | **`required` is enforced on the server.** *This was a real hole.* It was a client-side hint and nothing more, so a task could be completed without the fields its form says it needs. Missing or blank is refused, and the check runs *after* the drop, so an undeclared name cannot satisfy a required field. |
| HARD-SUB-06 | **A value larger than `workflow.forms.max-value-length` is refused**, so one POST cannot decide how much memory the engine spends, and so is a submission carrying **more values than `workflow.forms.max-values`** — the drop of undeclared names protects the process, but it happens after every submitted value has been held and looked up, so the count is checked first. Both default to the engine-wide `InputLimits`, so a value refused arriving over Kafka is refused arriving from a browser. A large-but-reasonable value still gets through: a `richText` field legitimately holds a lot. The refusal reaches the person as an error on the page, because an exception out of a Mateu action is rendered with its message and the form keeps what was typed. |
| HARD-SUB-07..08 | Hostile **content** in a declared field is passed through unchanged; a task whose form is **gone from the catalogue** accepts nothing, because "cannot check" must not read as "everything is fine". |
| HARD-SUB-09 | **A task is completed once.** *This was a real hole.* Re-submitting a closed task overwrote the values it was completed with and sent the engine a second reply — harmless to the engine, which ignores an update for a finished step, but it silently rewrote the record of what the person actually submitted. |
| HARD-SUB-10 | And the drop is real end to end: an undeclared value never reaches the engine as a variable. |

### 8c. Rules — hostile definitions and hostile evaluation

| ID | Spec |
|----|------|
| HARD-RULE-01..02 | **The rule sandbox is the workflow sandbox**: reflection yields nothing to call a method on, and an expression cannot loop, so a rule cannot spin an orchestration thread. |
| HARD-RULE-03 | **An over-nested rule expression fails as an exception, not an `Error`** — the same `StackOverflowError` a workflow guard could raise, on the road a rule takes. |
| HARD-RULE-04..06 | **A decision table that is not one fails by name.** *This was a real hole.* A table missing its inputs, outputs or rows, or with a row carrying fewer cells than the table has columns, surfaced as an anonymous `NullPointerException` or `IndexOutOfBoundsException` from inside a loop, thrown into whichever step had asked for the rule, with nothing in it to say which rule or which row. It matters at runtime and not only at import because `RestRuleSource` and `GrpcRuleSource` fetch rules that passed through no validator at all. |
| HARD-RULE-07 | **A decision-table cell is compiled into JEXL by concatenation**, so a cell can say more than it appears to. It buys nothing — a rule author can already write any expression in `then` — and what is pinned is that the sandbox bounds it either way. |
| HARD-RULE-08..10 | Division by zero is an ordinary rule failure; a rule evaluated with no facts does not crash; a **ten-thousand-row table** evaluates rather than choking. |
| HARD-RULEDEF-01..05 | The catalogue refuses an **unparseable expression**, an **oversized** one, a **table missing its parts**, a **ragged row** (named by row), and a **cell that compiles to invalid JEXL** (named by cell). |
| HARD-RULEDEF-06 | **A misspelled key is refused** by the schema, on the document as written. Belt and braces here rather than a hole: the rule importer binds with a plain `ObjectMapper`, which already fails on an unknown property — unlike the workflow importer, which binds leniently, and where the same misspelling really did import clean (HARD-DEF-07). |
| HARD-RULEDEF-07..08 | An unknown rule type is refused; an exploit in an expression is **accepted by the catalogue and defused at evaluation**, because deciding what JEXL may say is the sandbox's job and it does it at the only moment it can be done properly. |

*Writing HARD-RULEDEF-06 surfaced something else: several rule-import fixtures were files the real
system would reject at save time, and the tests only passed because `SaveRuleUseCase` was mocked
away. They are now valid rule files.*

### 8d. The doors to the outside — REST, webhooks, and the browser

| ID | Spec |
|----|------|
| HARD-REST-01..02 | With `workflow.message-api.api-key` set, **no key and a wrong key are both refused** and nothing is published; the right one is accepted. |
| HARD-REST-03..04 | A message with **nothing to correlate on** is 400; a body that is **not JSON** is a client error, not a server one. |
| HARD-REST-05 | **A JSON bomb** — thousands of nested arrays in a few kilobytes — is refused by the parser's own nesting limit rather than overflowing the dispatcher thread. |
| HARD-REST-06..07 | Injection-shaped **names and keys reach the dispatcher verbatim**; a **megabyte** of variable is carried whole. |
| HARD-REST-08..09 | The git webhook **refuses an unsigned push** and a **forged signature** — including one that is not even hex. |
| HARD-REST-10 | **An unknown provider is read as `generic`**, so it still has to authenticate. The alternative — an unrecognised path segment skipping verification — would make the check optional to anyone who could type a URL. |
| HARD-REST-11..12 | An **unreadable payload is acknowledged** rather than crashing the endpoint; a push naming **a repository nobody configured** imports nothing. |
| HARD-REST-13..14 | **An impossible key and an absurd variable are refused to the caller's face** — 400 with the reason, nothing published. The chokepoint would park them, but 202 followed by a silent dead letter tells the sender nothing, and this is the one channel still able to answer. |
| HARD-BODY-01..03 | **A body big enough that reading it is the attack never gets read** (`RequestBodyLimitFilterTest`). `Content-Length` answers the ordinary case; a chunked request declares nothing, so the body is also counted as it is read and abandoned past the limit — both 413, and the dispatcher untouched. Registered on the engine's own paths only: this ships inside a library, and a host application's own upload endpoint is not this module's business. |
| HARD-UI-01 | **Stored XSS, in a real browser** (`StoredXssJourneyTest`, Playwright). A process whose variables are `<img src=x onerror=…>`, `<svg onload=…>`, an attribute breakout and a `<script>` is read tab by tab: nothing executes, no element from the payload exists in the document, and — the control — the payload is provably on the page as text. |
| HARD-UI-02 | And it is **shown, not swallowed**: markup in a variable is displayed as the characters it is made of, and not as the elements it spells. |

**Every browser journey carries a control**, and that is the point of them. "Nothing executed" is
satisfied just as well by a page that never rendered the payload — a tab that did not open, a value
the view dropped — and such a test passes for ever while protecting nothing. Two further journeys
were written and removed for exactly that: a payload as the business key is not drawn anywhere (the
grid has no business-key column, nor does the detail header), and a payload typed into search
matches nothing and is not echoed back. A green XSS test that never rendered its payload is worse
than no test — it is a standing claim that the UI is safe, backed by nothing.

### 8e. Flow authorization — who may start a process, who may do a task

Two questions, asked in two places, from two declarations. A **workflow** says which scopes and roles
a caller must hold to *start* a process of it; a **form** says which ones a person must hold to *see,
claim and complete* a task of it. Both are requires-all and both are fail-closed: a caller nobody
could identify holds nothing, so anything required refuses them. Both are inert unless
`workflow.security.flow-authorization.enabled`, because the declarations parsed long before anything
enforced them and a deployment that has never configured an identity must not find its restricted
definitions refused the moment it upgrades.

Where the identity comes from is a per-deployment answer, so it is a port: `CallerResolver`, with a
default that reads whichever of the two real sources is there — an application that authenticated the
caller itself (Spring Security, which is the standalone apps' HTTP Basic and any resource server) or
a gateway that validated a token and forwarded it. **Verified beats asserted**: a request carrying
both is answered by the login, so the forwarded-token opt-in cannot quietly override a real one. A
deployment that knows better supplies its own bean.

| ID | Spec |
|----|------|
| AUTHZ-WHO-01..02 | **The identity this application established** (`CallerResolutionTest`). Spring's authority prefixes read as what they mean — `ROLE_x` is a role, `SCOPE_x` is a scope, an unprefixed authority is a role — so a deployment's existing authorities work without being restated, the standalone apps' `ROLE_ADMIN` included. Not logged in, and Spring's anonymous stand-in for it, are both **nobody**. |
| AUTHZ-WHO-03..04 | **The identity a gateway forwarded.** Keycloak's own shapes are read (`realm_access.roles` nested, `scope` space-delimited), and every claim is accepted as either a delimited string or an array — issuers disagree about which, and guessing wrong grants nothing while looking like it worked. |
| AUTHZ-WHO-05..08 | **Absence is an answer, and never an exception.** No request in progress (a Kafka consumer, a scheduler), no header, a header that is not a bearer token, a token that is truncated or not base64 or not JSON, and a valid token carrying no claim we recognise: every one of them is *nobody*, which is what makes a fail-closed check fail closed rather than fail loudly. A malformed credential must be refused with a reason, not with a stack trace. |
| AUTHZ-WHO-09 | **Verified beats asserted.** A request carrying both a login this application performed and a token it was handed is answered by the login. |
| AUTHZ-FLOW-01..04 | **Starting a process** (`CreateProcessFlowAuthorizationTest`). Holding everything the definition asks for starts it; missing one of two does not, and nothing is created — no process row, no step executions. An unidentified caller is refused by any requirement at all, and a definition that requires nothing is open to everyone. |
| AUTHZ-FLOW-05 | **Off is off.** Nothing is enforced while the flag is down. |
| AUTHZ-FLOW-06 | **What the engine starts for itself is not judged against a caller.** Cron says so with `SYSTEM`, a PROCESS step says so by naming the parent step execution. Re-judging either would mean a scheduled definition could never run (the scheduler holds no scopes) and a modelled child could never be spawned — breakage, not authorization. |
| AUTHZ-TASK-01..02 | **What a person is shown** (`TaskAuthorizationTest`). The list is narrowed to the forms whose requirements they hold; an unidentified person sees the unrestricted work and only that. Narrowed **in the query**, or a page of fifty would come back holding however many of those fifty they may see, which is a shorter list rather than a page. |
| AUTHZ-TASK-03..05 | **Claiming and completing are refused on their own account**, naming what was missing and what was attempted. Requires-all: one of two held is not enough. A form that requires nothing refuses nobody, exactly as before it could declare anything. *The listing filter is not the boundary* — a task id travels in a URL, a log line, a pasted link — so these check again rather than trusting where the id came from. |
| AUTHZ-TASK-06 | A task naming a **form that is gone from the catalogue** is not refused here: a form that is not there cannot state a requirement. Nothing is granted by that — the submission path refuses such a task on its own account, and for its own reasons (HARD-SUB-08). |
| AUTHZ-TASK-07..08 | Off is off here too. And **a completion the form forbids reaches neither the engine nor the row** — checked in the use case rather than in the page, because completion also arrives from the MCP tool, and because the reply is the one thing that cannot be taken back: a USER_TASK step that has been told it is done is done. |
| AUTHZ-TASK-09 | **What is not shown is not changed either** (`TaskSubmissionDoorsTest`). A task of another namespace, or of a form that asks for a role the caller lacks, cannot be claimed, released, completed, reassigned, edited or deleted by its id, over REST or from any console page — not even by the person who holds it, nor by a task admin of another namespace — and the MCP tools, which change no task, do not show it. |
| AUTHZ-FORM-01..03 | **A form file may say who its work is for** (`FormAuthorizationTest`). Both halves matter for the import path: the schema is `additionalProperties: false`, so without it knowing these keys a form declaring them would be refused outright; and without the record defaulting them, every form written before today would come back requiring nothing — which is the answer that has to survive. |

## 9. Process tracing (`ProcessTraceE2eTest`, `RecordProcessTraceServiceTest`, `ProcessTraceTest`)

A trace of a workflow should read the way the workflow ran. That cannot come from instrumenting the
running code — a span is started and ended by one object on one thread, and a step starts in the
transaction that dispatched it and ends wherever the worker's reply lands, days later and across a
broker — so the engine builds the trace from what it durably recorded instead. See
`doc/.../reference/observability.md`.

| ID | Spec |
|----|------|
| TRACE-01 | **One process is one trace.** Nothing about a process is emitted outside its own trace, and the trace id is the one derived from the process id. |
| TRACE-02 | **The process is the root and its steps are its children** — not nested under whichever dispatch happened to run them. |
| TRACE-03 | **A span covers when the step ran**, to the recorded instant, rather than when it was written out. |
| TRACE-04 | **Sequence reads as sequence**: consecutive steps do not overlap. |
| TRACE-05 | **The branches of a fork are siblings** under the process. Only the shape is asserted end to end: the embedded harness runs its worker on the calling thread, so there is no concurrency to observe there. |
| TRACE-06 | **The live engine spans join the process trace** instead of starting one each — which is what makes a process visible while it is still running, before its own span exists. |
| TRACE-07 | **Steps that overlapped produce spans that overlap** (unit, with timestamps that overlap by construction — the claim TRACE-05 cannot make in an embedded harness). |
| TRACE-08..10 | The process span covers the whole run and carries the process tags; steps that never ran draw nothing; spans are emitted in the order the steps ran. |
| TRACE-11 | **A failure while tracing is swallowed.** A description of the work must never fail the work. |
| TRACE-12..15 | **The anchor is derived, well-formed and stable.** The same process always yields the same W3C traceparent and two processes never share one, so every pod computes the same trace with nothing propagated and nothing stored — which is what survives a rebalance, a restart, a dead-letter replay or a `TIMER` that waits a week. |
| TRACE-16..17 | **The configured sampling probability governs process traces too.** The trap this pins is a live one and was caught here before it shipped: Boot's sampler is `ParentBased(TraceIdRatioBased(p))`, which honours a remote parent's decision and only consults the ratio when there is no parent — so an anchor that claims to be sampled exports every process trace whatever `management.tracing.sampling.probability` says, while the property goes on governing the auto-instrumented HTTP and JDBC traces exactly as documented, and therefore looks as though it works. Nothing at 0, everything at 1, and the rate within three points of 0.1 / 0.25 / 0.5 / 0.9 over ten thousand ids. |
| TRACE-18..19 | **All or nothing per process**, which matters more than the rate: the decision comes from the trace id, so every pod reaches the same one for the whole life of the process. Sampling per span would give a tenth of the dispatches of a tenth of the processes — fragments, never a whole process. And the trace id itself does not move with the setting, or turning sampling up would scatter a running process across two traces. |
| TRACE-20..21 | **And the effect, end to end** (`ProcessTraceSamplingE2eTest`, its own context at probability zero): a process the sampler declined emits no span at all — not the process and step spans, not the live dispatch ones — and runs exactly as it would have. Tracing describes the work; a decision not to describe it must not change it. |

## How to run

```bash
# Everything that CI runs (unit + e2e):
mvn -B -ntp verify

# Only the e2e suite:
mvn -pl modules/workflow-e2e -am verify

# Distributed suite (needs Docker; PostgreSQL + Kafka via Testcontainers):
mvn -Pdist-e2e -pl modules/workflow-dist-e2e -am verify

# Browser suite (downloads a Chromium on first run):
mvn -Pui-e2e -pl modules/workflow-ui-e2e -am verify
```

### Trying the UI by hand

Nothing above opens a browser, and some things are only visible there — the graph on a live
process, the Errors tab, pause/resume, retry from failure. `testbench/workflow-embedded` is the
app for that: the engine, its UI and a couple of workflows, in one command and with nothing to
install.

```bash
mvn -f testbench/workflow-embedded spring-boot:run
# http://localhost:8095 → Workflow → Processes → View
```

Cron keeps a process in flight so there is always something to look at: `slow-saga` reserves a
room, waits a minute in a TIMER and then fails its charge, so the detail shows a live graph, a
compensation drawn amber, an Errors tab with a reason in it and a process that ends
`Compensated (100%)`. Turn `workflow.cron-enabled` off to keep the list still.

It runs `embedded` + **`jpa`** (H2, in memory) rather than `memory` persistence, and has to: the
UI reads the JPA entity repositories directly — the home dashboard's counts, the process detail's
steps, messages, errors and resources — so with `workflow.persistence=memory` the context does not
start at all (`NoClassDefFoundError: JpaRepository`).

## How to run — details

The e2e suite configures fast polling (`workflow.outbox-poll-interval-ms`,
`workflow.timeout-scan-interval-ms`, `workflow.cron-scan-interval-ms`) so the whole suite
stays in the tens of seconds. Cron starts are disabled suite-wide
(`workflow.cron-enabled=false`) and re-enabled only in `CronStartE2eTest`'s own context,
so the every-second `cron.json` definition does not spawn processes in unrelated tests.
