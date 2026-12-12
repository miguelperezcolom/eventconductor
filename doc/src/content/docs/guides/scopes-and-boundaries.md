---
title: Scopes and Boundary Events
description: Put a deadline, a reminder, an outside cancellation or an error handler on a group of steps — and roll back only that group — with boundary handlers on a PROCESS step.
---

Some rules apply to a **group of steps**, not to one:

- *"If the supplier has not confirmed the booking within two hours, release the room and tell the guest."*
- *"Every 30 minutes while we wait, remind the supplier."*
- *"If the guest cancels while we are still booking, stop and undo what was booked."*
- *"No availability is a business outcome: offer alternatives instead of failing."*

A step's own `timeout` covers one step. A **scope** covers a group of them: it is a `PROCESS`
step — its child process is the group — with `boundary:` handlers, BPMN's boundary events on an
embedded sub-process.

```yaml
- id: reservar
  type: PROCESS
  name: Book with the supplier
  preconditionStepId: start
  steps:                                   # the scope: written in line (or childWorkflowDefinitionId)
    - { id: start, type: START }
    - { id: bloquear, type: ACTION, topic: bloquear-hab, preconditionStepId: start,
        compensable: true, compensationStepId: liberar }
    - { id: liberar, type: ACTION, topic: liberar-hab }
    - { id: confirmar, type: ACTION, topic: confirmar-proveedor, preconditionStepId: bloquear }
    - { id: end, type: END, preconditionStepId: confirmar }
  boundary:
    - { id: plazo, timer: PT2H, compensate: true, goTo: avisar-retraso }
    - { id: recordatorio, timer: PT30M, interrupting: false, repeat: true, goTo: recordar }
    - { id: anulada, message: { name: anular-reserva }, compensate: true, goTo: anular }
    - id: cierre
      onEvent: { destination: hotel-events, type: room.closed, correlationKey: "${data.bookingId}" }
      message: { correlation: bookingId }
      goTo: alternativas
    - { id: sin-disponibilidad, error: [SIN_DISPONIBILIDAD, HTTP_409], goTo: alternativas }
- { id: avisar-retraso, type: ACTION, topic: avisar-retraso }   # no preconditions: a boundary starts it
- { id: recordar, type: ACTION, topic: recordar-proveedor }
- { id: anular, type: ACTION, topic: confirmar-anulacion }
- { id: alternativas, type: ACTION, topic: ofrecer-alternativas }
- { id: confirmada, type: ACTION, topic: confirmar-huesped, preconditionStepId: reservar }
- { id: end, type: END, preconditionStepId: confirmada }
```

No step here cancels a guest's booking by itself: a boundary stops *the engine's own work in
progress* (blocking a room, waiting for a supplier) and hands over to a step that notifies or offers
alternatives.

## The handlers

Each handler has exactly **one trigger** and a **`goTo`** — the step the flow continues at.

| Trigger | Fires when | Interrupting by default |
|---|---|---|
| `timer: PT2H` (or milliseconds) | that long after the scope started | yes |
| `until: { date: "${checkIn}", offset: -P1D }` | at a moment (see [Scheduling and Deadlines](/guides/scheduling-and-deadlines/)) | yes |
| `message: { name, correlation }` | a message arrives — `POST /workflow/api/messages`, a `SEND_MESSAGE` | yes |
| `onEvent: { destination, type, correlationKey, filter }` | a domain event arrives (see [Domain Events](/guides/domain-event-triggers/)) | yes |
| `error: CODE` or `[CODE, …]` or `"*"` | the scope fails with that business error code | always |

- **Interrupting** (`interrupting: true`, the default): the scope is cut short. Its child process —
  and every process under it — is cancelled; the scope step ends `CANCELLED`; the flow goes on at
  `goTo` instead of after the scope. What came after the scope (`confirmada` above) does not run.
- **Non-interrupting** (`interrupting: false`, timers, messages and events): `goTo` runs *beside*
  the scope, which keeps going. With `repeat: true` a timer fires again every `timer` while the
  scope runs. A side path that runs again re-runs its `goTo` step; one still running from last time
  is not started twice.
- **`compensate: true`** (interrupting timers, messages and events): the scope is **rolled back**
  rather than only cancelled — its child's completed compensable steps are undone, newest first,
  by the child's own saga. For a `forEach` scope, the iterations that had already completed are
  undone by the step's `compensationStepId`, once each. Nothing outside the scope is compensated.
- **Error handlers** catch a failure that escapes the scope (its child process failed, after the
  step's own retries). The process does **not** fail and nothing outside the scope is rolled back;
  the child, as any failed process, has already undone its own completed steps. The flow goes on at
  `goTo`.

A boundary's `goTo` step needs no preconditions — the boundary starts it, the way an
`onTimeoutStepId` route does. It may have them, too: then it also runs when they are met.

### Cancelling a block from outside

A message boundary is the API for it. Correlation is the process's business key unless
`message.correlation` says otherwise:

```bash
curl -X POST "$EC/workflow/api/messages" -H 'Content-Type: application/json' \
     -d '{"messageName": "anular-reserva", "correlationKey": "booking-4711"}'
```

A domain event works the same way (`onEvent`), and so does a `SEND_MESSAGE` step in another
process. A message that arrives when the scope is not running — before it started, after it
finished — does nothing.

### Error codes

An error handler matches the **business error code** the scope failed with:

| Code | Where it comes from |
|---|---|
| a worker's code | `throw new TaskFailure("SIN_DISPONIBILIDAD", "…", false)` (Java), `{"code": …}` (HTTP workers) |
| `HTTP_ERROR`, `HTTP_409`, a named error | an `HTTP_CALL`'s failure (see [HTTP Calls](/guides/http-calls/)) |
| `TIMEOUT` | a step that ran out of time (`timeout`, `deadline`) without an `onTimeoutStepId` |
| `COMPENSATED` | the scope undid itself on purpose: an `END` with `compensate: true` inside it |
| `CANCELLED` | the scope's child was cancelled (an operator, a parent) |
| `*` | anything, including a failure without a code |

The code travels up: a nested scope that fails with `SIN_DISPONIBILIDAD` fails its parent `PROCESS`
step with `SIN_DISPONIBILIDAD` too, so an outer scope's handler can catch what an inner one did not.
The console shows the code on the failed step.

### Compensating only a sub-scope

Three ways, all limited to the scope:

1. **On interrupt** — `compensate: true` on a timer, message or event handler.
2. **On error** — automatic: the failed child rolls itself back; an error handler then decides
   where the parent goes.
3. **Explicitly** — an `END` with `compensate: true` *inside* the scope rolls the scope back on
   purpose; catch it with `error: COMPENSATED` to carry on:

```yaml
- id: reservar
  type: PROCESS
  steps:
    - { id: start, type: START }
    - { id: bloquear, type: ACTION, topic: bloquear-hab, preconditionStepId: start,
        compensable: true, compensationStepId: liberar, outputVariables: [precio] }
    - { id: liberar, type: ACTION, topic: liberar-hab }
    - { id: precio, type: CHOICE, preconditionStepId: bloquear }
    - { id: aceptar, type: END, preconditions: [{ stepId: precio, expression: "precio <= 200" }] }
    - { id: deshacer, type: END, compensate: true, preconditions: [{ stepId: precio, expression: "precio > 200" }] }
  boundary:
    - { error: COMPENSATED, goTo: otra-tarifa }
```

## Nesting and forEach

- **Nested scopes** work as nested processes do: an inner scope's handlers act inside its parent's
  child; an outer interrupting handler cancels (or rolls back) the whole tree, inner scopes included.
- **`forEach` + scope**: the boundary is on the whole multi-instance step. An interrupting timer
  stops every iteration; with `compensate` the running ones roll back in their children and the
  completed ones are undone by `compensationStepId`. An error handler catches the failure of the
  `forEach` (with `onIterationFailure: failFast`, the first failing item's code).

## In the console and the editor

The graph draws a scope with a second frame and one marker per handler on its bottom border — a
clock, an envelope, a bolt or a cross; a solid ring interrupts, a dashed one runs beside — and an
orange line to each `goTo`, labelled with its trigger. The step panel of a `PROCESS` step edits the
handlers. In a process view the markers come alive: *armed* while the scope runs, *fired*,
*interrupted* or *caught* when they did something (the line is drawn bold), *void* when they went
off after the scope had finished, and a repeating timer shows how many times it fired.

## Testing

The test kit has assertions for each outcome:

```java
runtime.advanceTime(Duration.ofHours(2));
assertThat(booking).isCompleted()
        .hasInterruptedScope("reservar", "plazo")
        .hasCompensatedScope("reservar")
        .hasFiredBoundary("reservar", "recordatorio", 3)
        .hasPassedSteps("avisar-retraso");

assertThat(other).hasCaughtScopeError("reservar", "sin-disponibilidad");
assertThat(runtime.childrenOf(booking, "reservar")).extracting(TestProcess::status)
        .containsExactly(ProcessStatus.COMPENSATED);
```

## Rules checked on import and at build

- `boundary` only on `PROCESS` steps; each handler has exactly one trigger and a `goTo` naming
  another step of the same workflow; `id`s are letters, digits, `-` and `_`, unique in the scope.
- `repeat` needs a non-interrupting `timer`; `compensate` an interrupting timer, message or event
  handler; an error handler is always interrupting and takes neither.
- Error codes are upper case (`SIN_DISPONIBILIDAD`, `HTTP_409`) or `*`; a message handler names its
  message; an event handler its destination and type.

## Design

*Why a scope is a PROCESS step, and how the engine runs its boundaries.*

### Choice: build on PROCESS, not a new in-process grouping

Two ways were open: a new grouping construct inside one process (a `SCOPE` block whose steps live
in the parent's own step list), or the `PROCESS` step with an inline body that already exists.

**We built on `PROCESS`.** Every hard part of a scope is already a property of a child process:

- **Isolation and the cancel cascade.** A `PROCESS` step that ends `CANCELLED` already cancels its
  live child and every grandchild; rolled back instead when the engine is undoing that branch. An
  interrupting boundary is "cancel the scope step" — one line in the orchestrator, with the cascade,
  the late-completion handling and the worker task cancellation all reused.
- **A saga of its own.** "Compensate only this group" is what a child process's rollback does: it
  undoes the child's completed steps, newest first, and nothing in the parent. A grouping inside
  one process would need a second, partial saga next to the process-wide one.
- **Error containment.** A child that fails already compensates itself and fails its parent step;
  catching is "this failed step is handled", the same rule as an `onTimeoutStepId` route.
- **Already there**: nesting, `forEach` over a body, explicit `input`/`output`, versioning with
  the parent, the graph's rendering of inline bodies and their lanes, the test kit's child handles.

The cost is that a scope's steps run in a child process (with its own variables, mapped with
`input`/`output` or `outputVariables`) rather than in the parent's. That is the boundary BPMN draws
too, and an inline body keeps it in one file.

### Runtime

- **Watchers.** For each timer, message and event handler the engine adds a step to the *process*
  — not to the definition, so files and the editor stay clean — with id `<scope>~<boundary>`: a
  `TIMER` for a timer, a `WAIT_FOR_MESSAGE` for a message or an event. They are the engine's own
  timers, message correlation and event delivery, so they are durable, survive restarts, route
  across shards and are swept by the same deadline scheduler. Each is marked `watches: {scope,
  boundary}` in its step JSON.
- **Lifecycle**, decided in the orchestrator's pass: a watcher starts in the same pass as its scope
  and is cancelled when the scope ends however it ends. One that went off is decided once: while
  the scope runs it **fires** (`boundaryOutcome: fired`) — an interrupting one cancels the scope
  (`interrupted:<id>`) and the step-over's child cascade cancels or rolls back the child; a
  repeating one is re-armed as a fresh pass — and after the scope ended it is **void**.
- **Handlers' targets** run regardless of their preconditions once a boundary for them fired,
  interrupted or caught.
- **Error codes.** Step executions record the business error code they failed with
  (`failureCode`, parsed off the reason `CODE` / `CODE: message`, `[non-retryable] ` stripped).
  A child's failure carries the code of its failing step up to the parent `PROCESS` step;
  `TIMEOUT`, `CANCELLED` and `COMPENSATED` are derived from the outcome.
- **A caught failure is handled** everywhere the engine asks "did the process fail?": the
  orchestrator's blocking check, the process status, the saga, synchronous replies and the
  operator rules all read one rule (`ScopeBoundaries.isHandledFailure`), the same that already
  covered a routed timeout.
- **Persistence**: two nullable columns on `step_execution_entity` (`failure_code`,
  `boundary_outcome`, migration V64).

### Limits

- A migration carries the watchers of the scopes it keeps as they are; a scope the migration adds
  comes with its watchers. Changing a running scope's boundaries needs it to start again.
- Timers count from when the scope first started: a scope waiting out a retry (the step's
  `retries`) is still running, and its timers keep counting.
- Two boundaries due at the same instant (a deadline and a repeating reminder both at 2:00) go off
  in no guaranteed order.
