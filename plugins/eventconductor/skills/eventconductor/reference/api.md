# Java API (in-process)

Spring beans of the engine; inject them anywhere. For HTTP/MCP see [operations.md](operations.md).

## Start, cancel, retry, pause

```java
import io.mateu.workflow.dtos.Variable;                                  // events use dtos.Variable
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;

// inject ProcessUpstreamEventUseCase (a controller, a listener, an ApplicationRunner, a @Scheduled…)
processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
    new ProcessCreationRequested("order-processing", "order-123",
        List.of(new Variable("amount", "99.90")))));
```

Package `io.mateu.workflow.application.usecases.process.*` — each `handle(command)`:

| Use case | Command | Effect |
|---|---|---|
| `cancel.CancelProcessUseCase` | `CancelProcessCommand(processId)` | steps and process → `CANCELLED`; children cascade (cancelled, never rolled back) |
| `retry.RetryProcessUseCase` | `RetryProcessCommand(processId)` | rerun the failed steps of an `ERROR`/`CANCELLED` process |
| `restart.RestartProcessUseCase` | `RestartProcessCommand(processId)` | rerun from the top with the original variables |
| `pause.PauseProcessUseCase` / `resume.ResumeProcessUseCase` | `PauseProcessCommand` / `ResumeProcessCommand` | hold the frontier; in-flight work still lands; clocks freeze |

`io.mateu.workflow.application.usecases.lifecycle.PauseWorkflowUseCase.handle(definitionId)` /
`ResumeWorkflowUseCase` pause a whole definition (new instances are born `PAUSED`; use `DISABLED` to refuse them).

Live-process operations (`application.usecases.process.operate`): `SetProcessVariablesUseCase`,
`CompleteStepManuallyUseCase`, `RetryFromStepUseCase`, `MigrateProcessUseCase` — each command carries a
`reason` and `requestedBy`. Higher level: `io.mateu.workflow.application.services.ProcessOperationsService`
(what REST/MCP use; `start(...)` honours `startPolicy`/`businessKeyPolicy`).

## User tasks without forms-engine

Embedded without `forms-engine`, a `USER_TASK` dispatches task `complete-form` that no handler takes, so it stays
`PENDING` (the `No task handler registered for task 'complete-form'` warning is expected). Your own inbox lists and
completes it — by **step execution id**, with the command's (domain) `Variable`:

```java
package com.example.greetings;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.process.operate.CompleteStepManuallyCommand;
import io.mateu.workflow.application.usecases.process.operate.CompleteStepManuallyUseCase;
import io.mateu.workflow.domain.aggregates.Variable;      // NOT io.mateu.workflow.dtos.Variable
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
class Inbox {
    private final StepExecutionRepository steps;
    private final CompleteStepManuallyUseCase complete;

    Inbox(StepExecutionRepository steps, CompleteStepManuallyUseCase complete) {
        this.steps = steps;
        this.complete = complete;
    }

    @GetMapping("/tasks")
    List<Map<String, String>> tasks() {
        return steps.findPendingOrRunning().stream()
                .filter(s -> "review".equals(s.getStepId()))                  // your USER_TASK step ids
                .map(s -> Map.of("id", s.getId(), "process", s.getProcessId(), "step", s.getStepId()))
                .toList();
    }

    @PostMapping("/tasks/{id}")
    String answer(@PathVariable String id, @RequestParam boolean approved) {
        var step = steps.findById(id).orElseThrow();
        complete.handle(new CompleteStepManuallyCommand(step.getProcessId(), id,
                List.of(new Variable("approved", String.valueOf(approved))), "answered in the inbox", "inbox"));
        return "done";
    }
}
```
REST equivalent: `POST /workflow/api/processes/{id}/steps/{stepExecutionId}/complete {variables, reason}` ([operations.md](operations.md)). With forms-engine its task inbox does this.

Synchronous invocation in code: `SyncInvocationService.start(...)` / `.await(...)`.
Inbound domain events (embedded): `InboundEventService.receive(...)` or publish a Spring `InboundEvent`.

## Reporting worker results

```java
updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(
    taskExecutionId,                                   // from TaskExecutionRequested
    List.of(new io.mateu.workflow.domain.aggregates.Variable("result", "ok")),
    "optional log line",
    StepExecutionStatus.COMPLETED));                   // RUNNING | COMPLETED | ERROR
// 5th arg `nonRetryable` (boolean): fail without spending retries
```

Two `Variable` records exist: `io.mateu.workflow.dtos.Variable` (events: `TaskExecutionRequested`,
`TaskStatusChanged`, `ProcessCreationRequested`) and `io.mateu.workflow.domain.aggregates.Variable`
(`UpdateStepExecutionCommand`, `CompleteStepManuallyCommand`). Mixing them does not compile.

## Reading state

`ProcessRepository.findById(id)` / `findByBusinessKey(key)` → `Optional<Process>` (the run holding the
key now), `countByStatus(status)`; `StepExecutionRepository.findByProcess(process)`,
`findPendingOrRunning()`; `WorkflowDefinitionRepository` (CrudStore). No `findByStatus`. For listings
use `ProcessListingService` / REST `GET /workflow/api/processes`. Analytics: `ProcessAnalyticsService`.

Selected fields — `Process`: `id`, `workflowDefinitionId`, `workflowDefinitionVersion`, `businessKey`,
`variables`, `status`, `created/started/finished`, `parentStepExecutionId`. `StepExecution`: `id` (= the
`taskExecutionId`), `stepId`, `status`, `attemptCount`, `startedAt`, `finishedAt`.

## Statuses

- **Process**: `PENDING`, `RUNNING`, `PAUSED`, `COMPLETED`, `ERROR`, `CANCELLED`, `COMPENSATED`
  (saga rolled back cleanly), `COMPENSATION_FAILED` (rollback halted — alert on it). `ERROR` and
  `CANCELLED` can be retried/restarted.
- **Step**: `CREATED → PENDING → RUNNING → COMPLETED | ERROR | TIMEOUT`, plus `AWAITING_RETRY`
  (backoff before the next attempt), `WAITING_ON_LOCK`, `CANCELLED`. No `SKIPPED`: a branch not taken
  ends `CANCELLED` when the process completes.

## Kafka topics (mode: kafka)

`upstream` (in: `ProcessCreationRequested`, `TaskStatusChanged`, `MessageReceived` as
`{"type":"message-received","messageName":"…","correlationKey":"…","variables":[{"name":"k","value":"v"}]}`,
operations commands), `downstream` (out: `TaskExecutionRequested`, cancellations; or the step's
`topic`), `outbox` (internal), `http-calls`, `llm-calls`, `event-publications` (PUBLISH_EVENT; these three served by the orchestrator's built-in workers), `agent-calls` (AGENT → IA runtime), `dead-letter`, `human-tasks`. Canonical:
`doc/src/content/docs/reference/kafka-topics.md`.
