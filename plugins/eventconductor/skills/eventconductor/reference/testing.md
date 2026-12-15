# Validating and testing definitions

Two layers, both in the normal Maven build: the **Maven plugin** checks every definition statically;
the **`workflow-test` kit** runs your definitions in JUnit 5 with the real engine in memory and a
clock you move. Canonical: `doc/src/content/docs/guides/testing-workflows.md`,
`reference/maven-plugin.md`.

## Validate: `workflow-maven-plugin`

```xml
<plugin>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>workflow-maven-plugin</artifactId>
  <version>${eventconductor.version}</version>
  <executions>
    <execution><goals><goal>validate</goal></goals></execution>
  </executions>
</plugin>
```

- `mvn eventconductor:validate` on demand (prints `N definition(s) validated successfully` — not with `-q`); bound to `process-resources`, so `mvn test`/`verify` run it.
- Reads `src/main/resources/{workflows,forms,rules,tasks}/**` (`.ec .ecform .ecrule .ectask .json .yaml .yml`),
  plus `workflows/cron.yaml` and `workflows/events.yaml`. `forms/` is validated only — forms ship via
  `forms.directory-import` / `forms.git-import`, never the classpath (`formsDirectory` can point elsewhere).
- Checks: the JSON schema (unknown keys are errors — a typo like `retires` fails), roots/START rule,
  dangling ids, cycles, JEXL parseability, loops, HTTP/LLM blocks, triggers, schedules,
  retention, sensitive-variable rules, task contracts. Warnings (never fail): JOIN on a guarded step,
  CHOICE without a default, message fields on HTTP_CALL/PUBLISH_EVENT outside `awaitReply`.
- Only at engine load: TIMER `duration: 0`, blank `messageName`/`correlationExpression`, missing
  encryption keys.
- Properties: `eventconductor.validate.skip`, `.failOnError`, `.failOnMissing`, `.workflows|forms|rules|tasks`.
- Before shipping a new version of a running workflow:
  `mvn eventconductor:check-migration -Dfrom=<git ref|path|current> [-Dto=...] [-Dmapping=migration.yaml] [-Dworkflow=<id>]`
  fails when a step a process can be waiting in has no counterpart (see [operations.md](operations.md#migration)).
- One goal for CI: `eventconductor:verify` (bound to `verify`, after the tests) = `validate` + `check-migration`
  (when `-Deventconductor.migration.from=<ref>`) + coverage floors (`minStepCoverage`, `minBranchCoverage`,
  or `-Deventconductor.coverage.minSteps|minBranches`, read from `target/eventconductor-coverage/coverage.json`).
  With `validate` also bound earlier, give the `verify` execution `<skipValidation>true</skipValidation>`.
  CI then runs `mvn -B verify -Deventconductor.migration.from=origin/main`.

Output on failure:
```
EventConductor definition validation found 1 problem(s):
src/main/resources/workflows/order.ec.yaml:
  - Step 's1' references unknown precondition step 'nope'.
```

## Try one step: `POST /workflow/api/try/step`

On a development engine with `workflow.try.enabled=true` (caller needs `workflow.try.required-roles`), render a
step of a definition that is not imported yet — the HTTP request (credential headers redacted), the LLM prompt,
the event, the TRANSFORM result, the rule inputs — or execute an HTTP_CALL / LLM_CALL / TRANSFORM / RULE through
its real handler, outside any process: `{definition: "<the .ec.yaml text>", stepId, variables, mode: render|execute}`
→ `{outcome: RENDERED|COMPLETED|FAILED, rendered, request, response, variables, error, durationMs}`. The IDE
plugins' ▶ on a step does this with samples from `<name>.ec.samples.yaml`. Connector operations are expanded
first. `POST /workflow/api/try/poll {definition, triggerId, cursor, mode}` does the same for a polling trigger's
call (answers the items it would find and the next cursor; nothing is marked seen) — the plugins' ▶ on a `poll:`
trigger, with a sample `cursor`. Use it to iterate on one call;
use `workflow-test` to pin the flow down.

## Test: `workflow-test`

```xml
<dependency>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>workflow-test</artifactId>
  <version>${eventconductor.version}</version>
  <scope>test</scope>   <!-- brings the engine, JUnit 5, Spring test, AssertJ -->
</dependency>
```

`@EventConductorTest` (package `io.mateu.workflow.test`) is a `@SpringBootTest` booting the engine
embedded + memory with a test clock, schedulers driven by the kit, every task answered on the calling
thread (nothing to await). Definitions load from `classpath:/workflows/` (`src/main/resources/workflows`
or `src/test/resources/workflows`), plus `@EventConductorTest(definitions = {"src/test/flows"})` or
`runtime.deploy(...)`. Inject `WorkflowTestRuntime` as a test-method parameter.

### Saga with a timer

For the `booking-saga` definition of [patterns.md](patterns.md#1-saga-with-a-timer-and-compensation):

```java
package com.example;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

@EventConductorTest
class BookingSagaTest {

    @Test
    void capturesAfterTheCoolingOffPeriod(WorkflowTestRuntime runtime) {
        runtime.whenTask("reserve-room").thenComplete(Map.of("roomId", "R-12"));
        runtime.whenTask("charge-card").thenComplete(Map.of("chargeId", "ch_1"));
        runtime.whenTask("capture-payment").thenComplete();

        var booking = runtime.start("booking-saga", "B-1", Map.of("amount", 120));
        assertThat(booking).isWaitingAt("cooling-off").hasVariable("chargeId", "ch_1");

        runtime.advanceTime(Duration.ofDays(3));                  // milliseconds of wall time
        assertThat(booking).isCompleted()
                .hasPassedSteps("reserve", "charge", "cooling-off", "capture");
    }

    @Test
    void compensatesWhenTheCaptureFails(WorkflowTestRuntime runtime) {
        runtime.whenTask("reserve-room").thenComplete();
        runtime.whenTask("charge-card").thenComplete(Map.of("chargeId", "ch_2"));
        runtime.whenTask("capture-payment").thenFail("CARD_EXPIRED", false);   // final: no retries
        runtime.whenTask("refund").thenComplete();
        runtime.whenTask("release-room").thenComplete();

        var booking = runtime.start("booking-saga", "B-2", Map.of("amount", 120));
        runtime.advanceTime(Duration.ofDays(3));

        assertThat(booking).isCompensated()
                .hasPassedSteps("reserve", "charge", "refund", "release")
                .hasNotPassedSteps("capture");
        assertThat(runtime.invocationsOf("refund").getFirst().variable("chargeId")).isEqualTo("ch_2");
    }
}
```

Use a different business key per test (or `null` for a generated one): keys are unique per engine and
the Spring context (and its processes) is shared across tests.

### Mocks

| Call | Matches / does |
|---|---|
| `whenStep("charge")` | that step id (wins over everything) |
| `whenTask("charge-card")` | a step whose `task` is `charge-card`, else whose id or `topic` is `charge-card` (a USER_TASK / HTTP_CALL names no task: `whenTask("approve")` matches it by id) |
| `.thenComplete()` / `.thenComplete(Map)` | completes, writing variables (non-text as JSON) |
| `.thenFail(code)` / `.thenFail(code, retryable)` | fails; retryable spends `retries`, final fails at once |
| `.thenTimeout()` | never answers; the step's `timeout` fires under `advanceTime` |
| `.thenAnswer(inv -> TaskOutcome.complete(...))` | decide from `inv.variable("x")`, `inv.attempt()` |
| chain `.thenFail("X").thenComplete()` | consecutive answers; the last repeats. Counted per stub across ALL processes and forEach iterations (not per item); calling `whenStep(id)` again APPENDS answers, it does not replace them |
| `whenHttpCall("step").thenRespond(status, body)` / `.thenIoError()` | stubs HTTP_CALL (`body` a JSON/text `String`; unstubbed calls fail); `.lastRequest()`. No `worker-http`/`worker-embedded` or `workflow.http.connections` needed in tests — those are runtime-only |
| `whenHttpCall("step").whenIteration(1)` / `.whenItemHas("number", "102")` / `.whenItem(pred)` / `.whenRequest(pred)` | a scoped stub with its own answers for one forEach iteration / item / request; others get the stub's own answers |
| `whenLlmCall("step").thenAnswer(text)` | stubs LLM_CALL; the answer is validated against `responseSchema` — a refused stub fails the test (`LLM_STUB_INVALID`). `.thenInvalidAnswer(text)` = a bad model answer on purpose (`LLM_INVALID_OUTPUT`, retried) |
| `whenAgent("step").thenOutput(json)` / `.thenReviewRequired()` / `.thenFail(code, msg)` / `.thenCancelled()` / `.thenNoReply()` | stubs AGENT (one answer per invocation; a forEach has one per item); every reference is taken as published, no catalogue is contacted; `resolveAgentReview(process, step)` reconciles a held invocation with the next answer; `.lastRequest()` |

Unmocked tasks wait. Answer them by hand: `completeTask(process, stepId, vars)`, `failTask(process, stepId, code,
retryable)`, `completeUserTask(process, stepId, values)` — always the **step id** (`"review"`), never the
`formId`; a USER_TASK always waits unless mocked or answered (no forms-engine needed). `waitingTasks(process)`
lists what is parked.

### The scaffold's `greeting` workflow, mocked

```java
package com.example.tests;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

@EventConductorTest
class GreetingTest {

    WorkflowTestRuntime runtime;

    @BeforeEach
    void mocks(WorkflowTestRuntime runtime) {
        this.runtime = runtime;
        runtime.whenTask("record").thenComplete(Map.of("count", 1));
        runtime.whenTask("unrecord").thenComplete(Map.of("count", 0));
        runtime.whenHttpCall("check-mailbox").thenRespond(200, "{\"attempts\": 1}");
    }

    @Test
    void anApprovedGreetingIsSent() {
        runtime.whenTask("send").thenComplete(Map.of("sentAt", "10:00"));

        var p = runtime.start("greeting", "greet-ana", Map.of("name", "Ana"));
        assertThat(p).isWaitingAt("review").hasVariable("greeting", "Hello, Ana.");

        runtime.completeUserTask(p, "review", Map.of("approved", true));   // the step id, not the formId
        runtime.advanceTime(Duration.ofSeconds(10));                       // the TIMER fires

        assertThat(p).isCompleted().hasPassedSteps("wait", "check-mailbox", "record", "send");
    }

    @Test
    void aRejectedGreetingEndsThere() {
        var p = runtime.start("greeting", "greet-bob", Map.of("name", "Bob"));
        runtime.completeUserTask(p, "review", Map.of("approved", false));

        assertThat(p).isCompleted().hasPassedSteps("rejected").hasNotPassedSteps("record", "send");
    }

    @Test
    void aSendThatFailsForGoodUndoesTheRecord() {
        runtime.whenTask("send").thenFail("NO_MAILBOX", false);           // final: no retries

        var p = runtime.start("greeting", "greet-err", Map.of("name", "Err"));
        runtime.completeUserTask(p, "review", Map.of("approved", true));
        runtime.advanceTime(Duration.ofSeconds(10));

        assertThat(p).isCompensated().hasCompensated("record").hasPassedSteps("unrecord");
    }
}
```

### Real handlers (`classes = …`)

The default context is the engine alone (`WorkflowTestApplication`, no application beans). To have your
`TaskHandler`s answer every task no mock answers, add their configuration next to it — the test classpath needs
`worker-embedded` (the app usually has it as a compile dependency):

```java
package com.example.tests;

import com.example.tasks.Ledger;
import com.example.tasks.SendGreeting;
import com.example.tasks.Tasks;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestApplication;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

@EventConductorTest(classes = {WorkflowTestApplication.class, Tasks.class, SendGreeting.class, Ledger.class})
class GreetingWithRealTasksTest {

    @Autowired Ledger ledger;                       // the real bean the handlers wrote to

    @Test
    void theRealHandlersRecordAndSend(WorkflowTestRuntime runtime) {
        runtime.whenHttpCall("check-mailbox").thenRespond(200, "{\"attempts\": 1}");   // only the HTTP call is mocked

        var p = runtime.start("greeting", "greet-eva", Map.of("name", "Eva"));
        runtime.completeUserTask(p, "review", Map.of("approved", true));             // the step id
        runtime.advanceTime(Duration.ofSeconds(10));                                 // past the TIMER

        assertThat(p).isCompleted().hasPassedSteps("record", "send");
    }
}
```

- `classes` lists the `@Configuration` with the `TaskRegistration`s **and** the `@Component` handlers it injects
  (nothing is component-scanned from your packages) — or name your own `@WorkflowEmbeddedApplication` instead.
- **Mocks win**: precedence per task is HTTP/LLM/AGENT stub (an unstubbed built-in call fails) → `whenStep(id)` →
  `whenTask(taskId | stepId)` → topic → **your real handler** → parked. Mock one step and let the others run for real.
- `@Autowired` works on fields of the test class (the context is Spring's); `WorkflowTestRuntime` comes as a
  test-method (or `@BeforeEach`) parameter.
- Unit-test handlers without any of this: they are plain classes (`new SendGreeting().handle(in, null)`).

### Time, messages, events, updates

- **Clock**: the engine reads a test clock only the test moves; nothing waits in real time. `advanceTime(Duration)`
  / `advanceTimeTo(LocalDateTime)` stop at every TIMER, timeout (+1 ms: a 1 h timeout has fired after 61 min, not
  at 60), retry backoff, repeat/loopBack delay, escalation, cron occurrence, flow-control window, and let the
  engine act there. `now()`, `clock()`, `nextDueMoment()`, `runUntilIdle()`. Time only moves forward and the clock
  carries on across tests sharing a context — assert on durations, not absolute dates. A retried step needs
  `advanceTime` to pass its backoff (`workflow.retry.backoff-*`, 1 s, 2 s, 4 s … capped at 60 s, ±20 % jitter).
- `sendMessage(name, correlationKey, vars)`, `publishEvent(destination, type, data)` (starts triggers,
  resumes `onEvent` waits / `awaitReply`), `publishedEvents(process)`, `cancel(process)`.
- `update(process, name, payload)` → `UpdateOutcome`; `updateWithStart(defId, key, vars, name, payload)`.
- `process(businessKey)`, `processes(definitionId)` — processes the test did not start (triggers, cron, children).
- `invocations()`, `invocationsOf(stepId)` — every dispatch, with variables, attempt and engine time `at()`.

### Assertions (`WorkflowAssertions.assertThat(process)`)

`isCompleted()` `isCompensated()` `isCompensationFailed()` `isFailed()` `isCancelled()` `isRunning()`
`hasStatus(s)` · `hasPassedSteps(...)` `hasNotPassedSteps(...)` · `isWaitingAt(step)` ·
`hasStepStatus(step, StepExecutionStatus.TIMEOUT)` · `stepExecutions(step).hasSize(n)` ·
`hasVariable(name, value)` `hasVariables(map)` `doesNotHaveVariable(name)` · `hasReplied(json)` ·
`hasPublishedEvent(type)` · `hasAppliedUpdates(...)` · `hasCompensated(steps...)` `hasNotCompensated(...)`
`hasCompensatedInOrder("charge", "reserve")` (compensated step ids, newest first) `hasNoCompensations()` ·
`hasEscalated(step[, levels])` `hasNotEscalated(step)` (USER_TASK escalation) ·
`iterations(step)` → `hasSize(n)` `allCompleted()` `hasCompleted(...)` `hasFailed(...)` `hasOnlyFailed(...)`
`hasNoFailures()` `hasCompensated(...)` `hasCompensatedInOrder(...)` `hasNoneCompensated()` `iteration(ref)` →
`isCompleted()` `isFailed()` `hasOutput(name, v)` `hasItem(item)` `wasCompensated()`; an iteration ref is its index
(`Integer`), its `forEach.label` text (`"Room 102"`) or its item. Messages name iterations `#2 "Room 900"`. On an `UpdateOutcome`: `isCompleted()`,
`isRefusedWith(text)`, `hasResult(json)`…

### Scenarios as data, coverage

- A scenario file (YAML/JSON) is a test case without Java: `workflow`, `variables`, answers by `tasks` (task id /
  topic), `steps` (step id), `http`, `llm`, `agents`; `then` actions (`advanceTime: P3D`, `sendMessage`,
  `completeUserTask: {step, values}`, `completeTask`, `failTask`, `publishEvent`, `update`, `cancel`); `expect`
  (`status`, `passedSteps`, `notPassedSteps`, `waitingAt`, `variables`, `missingVariables`, `publishedEvents`,
  `reply`, `invocations: {step: n}`). Answers: `{complete: {...}}` (`${…}` from the task's variables),
  `{fail: CODE, retryable: false}`, `{timeout: true}`; a list is in order, unless answers carry `when: <JEXL>`
  (first match). File-level keys are defaults; `scenarios:` lists the cases.
- Run them: `@ParameterizedTest(name = "{0}") @ScenarioSource("src/test/scenarios") void s(Scenario s,
  WorkflowTestRuntime runtime) { runtime.run(s); }` — or `@TestFactory` returning `runtime.scenarios(dir)`.
- From a local run: `java -jar eventconductor-runner-<v>.jar flow.ec.yaml --save-scenario src/test/scenarios/x.yaml`
  writes what you answered at the console as a scenario (calls that went out for real are listed to be stubbed).
- From a real process (2.50): `GET /workflow/api/processes/{id}/scenario` (MCP `exportProcessScenario`, console
  "Export as test") exports any process — e.g. one that failed in production — as a scenario that replays its answers,
  retries and waits; save it under `src/test/scenarios`. Sensitive values come out as placeholders (header lists them).
- Coverage is recorded by every kit test, written to `target/eventconductor-coverage/coverage.{json,txt}`:
  steps run, and branches taken (CHOICE branches, guards, timeout routes, compensations, loop-backs).
  `WorkflowCoverage.current().report()` in a test; `eventconductor:verify` enforces floors.

### Rules of the kit

- Do not run kit tests in parallel in one JVM (one engine clock per JVM); use Surefire `forkCount`.
- Useful properties: `@EventConductorTest(properties = "workflow.retry.backoff-jitter=0.0")` for exact
  retry moments; `workflow.cron-enabled=false`.
- A retried step is ONE step execution with several attempts: count dispatches with `invocationsOf`.
