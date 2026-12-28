---
title: Retries, Timeouts & Compensation
description: Handling failures, timeouts, and saga compensation in EventConductor.
---

EventConductor provides built-in support for retries, timeouts, and compensation (saga pattern) — all configured declaratively in the workflow definition JSON.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/hp2AEy1vulI" title="EventConductor · 4. When a room can't be booked: the guest decides" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;">Chapter 4 of <em>EventConductor in N minutes</em> (4:23) · English, with English and Spanish subtitles</p>
</div>

## Retries

Set the `retries` field on a step to automatically re-dispatch the task when it reports an `ERROR` or times out.

```json
{
  "id": "charge-payment",
  "type": "ACTION",
  "name": "Charge Payment",
  "topic": "payment-service",
  "retries": 3
}
```

When a step fails:
1. The orchestrator checks the retry count
2. If retries remain, the step is parked in `AWAITING_RETRY` for a **backoff delay**, then
   re-dispatched with a new `TaskExecutionRequested` once the delay elapses
3. The attempt count is incremented
4. If all retries are exhausted, the step transitions to `ERROR` and the process to `ERROR`

### Backoff

Retries are **not** re-dispatched immediately — a worker that fails fast (bad config, a downstream
`500`) would otherwise burn the entire retry budget in milliseconds and hammer the failing
dependency in a tight loop, which defeats the purpose of retrying at all. Instead a failed step
waits out an exponentially growing, jittered delay in `AWAITING_RETRY`, and the timeout scheduler
re-dispatches it when the delay expires. Tune it globally:

| Property | Default | Meaning |
|---|---|---|
| `workflow.retry.backoff-base-ms` | `1000` | Delay before the first retry |
| `workflow.retry.backoff-multiplier` | `2.0` | Per-attempt growth (`1.0` = fixed delay) |
| `workflow.retry.backoff-max-ms` | `60000` | Cap on the delay |
| `workflow.retry.backoff-jitter` | `0.2` | ±fraction of randomness, so a fleet that failed together does not retry in lockstep |

A **manual** retry (below) resets straight to `CREATED` with no backoff.

### A retry policy per step, or per group

One partner answers in seconds, another needs minutes to recover, and a payment gateway must not be asked again
within the same minute. A step can say how it is retried, and a [step group](/guides/step-groups/) can say it for
all its steps:

```yaml
id: rate-sync
name: Synchronise rates with the partners
groups:
  - id: partner-calls
    name: Partner calls
    retryPolicy: { retries: 5, backoff: PT10S, multiplier: 2, max: PT5M }   # the default of its steps
steps:
  - { id: start, type: START, name: Start }
  - { id: fetch-rates, type: ACTION, name: Fetch the rates, topic: rates, group: partner-calls,
      preconditionStepId: start }
  - id: charge-fee
    type: ACTION
    name: Charge the sync fee
    topic: payments
    retryPolicy: { retries: 2, backoff: PT1M, multiplier: 1 }                # a fixed minute between tries
    preconditionStepId: fetch-rates
  - { id: end, type: END, name: End, preconditionStepId: charge-fee }
```

| Field | | Default |
|---|---|---|
| `retries` | attempts after the first (0–1000) | the step's `retries` |
| `backoff` | the wait before the first retry (ISO-8601) | `workflow.retry.backoff-base-ms` |
| `multiplier` | each wait is this many times the one before; `1` for a fixed wait | `workflow.retry.backoff-multiplier` |
| `max` | the longest wait (ISO-8601) — may be longer than the engine's cap | `workflow.retry.backoff-max-ms` |

Each field is taken from the first that declares it: the step's `retryPolicy`, the step's `retries` (for the
count), its group's `retryPolicy`, the engine's settings. The jitter is always the engine's. A failure the worker
declares non-retryable is not retried whatever the policy says, and an `AGENT` step takes no retries. The policy
is part of the definition version: a running step is retried as the version it started with says.

## Timeouts

Set the `timeout` field to limit how long a step can run. Accepts an **ISO 8601 duration string** or an integer in milliseconds (legacy):

| Format | Example | Meaning |
|---|---|---|
| ISO 8601 string | `"PT30S"` | 30 seconds |
| ISO 8601 string | `"PT5M"` | 5 minutes |
| ISO 8601 string | `"PT1H30M"` | 1 hour 30 minutes |
| Integer (ms) | `30000` | 30 seconds (legacy, still supported) |

```json
{
  "id": "external-api-call",
  "type": "ACTION",
  "name": "Call External API",
  "topic": "api-service",
  "timeout": "PT30S",
  "retries": 2
}
```

When a step times out:
1. The step transitions to `TIMEOUT`
2. If retries are configured, it is re-dispatched
3. If no retries remain, it transitions to `ERROR`

`timeout: 0` (or omitting it) means no timeout.

:::note[The clock starts when the task reaches a worker]
The timeout measures **execution**, not the wait before it. The engine starts it when the task
actually leaves for a worker — after the dispatch has been relayed out of the outbox — not when the
orchestrator decided the step was ready to run.

That matters under load. A queue that grows is capacity, not failure: if queueing counted against
the timeout, a backlog deeper than the timeout would expire steps before any worker had seen them,
take their retries with them, and roll back their sagas — turning latency into business state left
half-undone. A step waiting for capacity simply waits, and if it waits too long it shows up in
`eventconductor.steps.stalled`, which is the signal built for exactly that.

So `timeout` is a promise about your worker: how long it may take once it has the task. It is not a
deadline on the process as a whole.
:::

## On-timeout routing

By default a timeout, once retries are exhausted, is a **failure**: the step ends `TIMEOUT` and the
process errors (and any *already-succeeded* compensable steps roll back). But a timeout is often not
an error to abort on — it is an *outcome to route on*. A payment-verification task nobody actions in
30 seconds should **cancel the booking**, not fail the process.

Set `onTimeoutStepId` to route forward on timeout instead of failing:

```json
{
  "id": "verify-payment",
  "type": "USER_TASK",
  "formId": "verify-payment",
  "timeout": "PT30S",
  "onTimeoutStepId": "cancel-booking",
  "preconditionStepId": "start"
},
{
  "id": "cancel-booking",
  "type": "ACTION",
  "topic": "booking",
  "preconditions": [ { "stepId": "verify-payment", "expression": "paymentReceived == false" } ]
}
```

When `verify-payment` times out (after any retries), the flow moves to `cancel-booking`; the timed-out
step ends `TIMEOUT` but is **not** counted as a process failure — so nothing is compensated either: the
saga carries on down the on-timeout route (before 2.21.0 a routed timeout also rolled the completed
compensable steps back, and the process both compensated and reached its `END`). Here `cancel-booking` is reached two
ways — a human rejection (its precondition guard) or the timeout (`onTimeoutStepId`) — so both paths
converge on the same step. The pending task is cancelled when the process moves on (it disappears from
the worker/forms inbox).

The on-timeout step needs **no precondition of its own**: the engine starts it when the step that
names it times out, whatever its preconditions say. A step reached *only* through the timeout can
therefore be written without any (a link under an `expression: "false"` guard, the older way of
writing it, still works). The step named must be one that can still run at that moment: it must
exist, and it cannot be the timed-out step itself, the `START`, or a step the timed-out one waits
for — that one has already run. The same goes for two on-timeout routes that point at each other (`a`
times out to `b`, `b` back to `a`): when `b` times out, `a` already has. Such a definition is refused on import and by the
[Maven plugin](/reference/maven-plugin/); it used to be accepted, and the timeout then ran nothing
and the process ended `COMPLETED`.

**On-timeout vs compensation.** They are duals. Compensation runs the undo of steps that already
*succeeded*, in reverse, when a process fails — it rolls **backward**. On-timeout routes **forward**
to a step of your choosing, because a step that timed out never succeeded, so there is nothing of *its*
to compensate. Reach for `onTimeoutStepId` when a deadline has a defined next move (cancel, escalate,
take the default); reach for compensation when a failure must unwind committed work. A step can carry
both a `timeout` and a `compensationStepId` for the steps *before* it.

**A worker that finishes late.** A timeout says the engine stopped waiting, not that the work was not done. When a
step with a `compensationStepId` reports `COMPLETED` after its timeout failed the process, the engine keeps the
report and compensates that step too, even if the rollback had already ended. Not when the step, or its group,
routed the timeout: the flow went on from it, so what to do about a late answer is that route's business.

In the graph editor, draw an on-timeout line with **shift+alt+drag** from the timing-out step to its
target (it renders amber with a ⏱ clock chip showing the timeout).

## Compensation (Saga pattern)

For distributed transactions, use `compensable` + `compensationStepId` to define compensation logic:

```json
{
  "steps": [
    {
      "id": "start",
      "type": "START",
      "name": "Start"
    },
    {
      "id": "reserve-hotel",
      "type": "ACTION",
      "name": "Reserve Hotel",
      "topic": "hotel-service",
      "preconditionStepId": "start",
      "compensable": true,
      "compensationStepId": "cancel-hotel",
      "retries": 2
    },
    {
      "id": "reserve-flight",
      "type": "ACTION",
      "name": "Reserve Flight",
      "topic": "flight-service",
      "preconditionStepId": "reserve-hotel",
      "compensable": true,
      "compensationStepId": "cancel-flight"
    },
    {
      "id": "cancel-hotel",
      "type": "ACTION",
      "name": "Cancel Hotel",
      "topic": "hotel-service"
    },
    {
      "id": "cancel-flight",
      "type": "ACTION",
      "name": "Cancel Flight",
      "topic": "flight-service"
    }
  ]
}
```

**A compensation step declares no preconditions.** It is named by the step it undoes, and the
rollback pipeline starts it directly, so it needs no way in of its own — and a step with nothing
to wait for never starts by itself (only a `START`, or a `WAIT_FOR_MESSAGE` that begins a flow,
does). Validation knows this: a compensation step is reachable because something names it.

:::note[Written the old way]
Before compensation steps could stand on their own, every step needed a precondition, so they were
anchored to the step they compensate and guarded with `"preconditionExpression": "false"` to keep
the dataflow from starting them. Definitions written that way still work exactly as they did — the
guard is false, so the anchor never fires. The reason to stop writing them is that the anchor had
to be correct every time: an anchor whose guard is missing or misspelled is not a compensation, it
is a live branch of the happy path that fires the moment the step it "compensates" succeeds.
:::

**How it works:** compensation is a **whole-process saga rollback**, not a per-step undo. When
any step fails after exhausting its retries:

1. The process enters `ERROR` and the normal flow is blocked (no new steps start).
2. The engine collects every step that **completed** and is `compensable` with a
   `compensationStepId`, and runs their compensations **sequentially, in reverse completion
   order** — the latest-completed step is undone first. The step that failed is **never**
   compensated: its work did not succeed, so there is nothing of its own to undo. In the example,
   if `reserve-flight` fails, only `cancel-hotel` runs; if both reservations completed and a later
   step fails, `cancel-flight` runs first, then `cancel-hotel`.
3. Each compensation starts only once the previous one has completed, so the order is strict.
4. When the whole chain completes, the process transitions to the terminal **`COMPENSATED`**
   state (a clean rollback — distinct from a raw `ERROR`). If a compensation step itself fails
   after its own retries, the chain halts and the process reaches the distinct terminal
   **`COMPENSATION_FAILED`** — it is left **partially rolled back**, so it is *not* masked back into
   a plain `ERROR`. This is the most dangerous saga outcome and is never silent: it increments the
   `eventconductor.compensations.failed` metric (the one compensation metric to alert on) and logs
   loudly, so an operator can find the process and resolve the inconsistent state by hand.

If nothing compensable had completed when the step failed (for instance `reserve-hotel` itself
fails), there is nothing to roll back: no compensation runs and the process stays in plain `ERROR`.

**Each compensation sees what its own step reported.** A compensable step's output is kept on its
run, and its compensation reads it from there — so when two steps write the same variable, or one
step runs several times in a loop (`repeat`, `loopBack`), every compensation gets the `bookingId` of
the run it undoes, not whatever the process variable holds by then. A looped step is compensated
once per completed pass, newest first. **Several steps may name the same `compensationStepId`**:
that step then runs once per step it undoes (once per pass or iteration of each), in the same
reverse order.

The reverse order is of the runs, not of the steps: a loop that booked a room, a car, a room and a car
is undone car, room, car, room. A step group that recovers and a branch that is abandoned are undone in
the same order.

What a compensation reports goes to the process variables when it undoes the one run of a step. When it
undoes several runs (a loop's passes, a `forEach`'s iterations, a compensation several steps share), each
run keeps its own report and the process variables do not change.

**The rollback is the process's outcome.** While it runs, and once it has run, retry, restart and
step retry are refused; cancelling a rollback leaves the process `COMPENSATION_FAILED`. See
[Compensations and terminal processes](/guides/operating-running-processes/#compensations-and-terminal-processes).

### Compensation on a business decision

**Compensation is the mechanism; who decides to trigger it is your business rule.** Everything above
triggers it automatically, on a failure. That is right when the steps are one technical
all-or-nothing unit — charging the card and reserving the stock for one request: half of it is worth
nothing, and nobody needs to be asked.

It is wrong when undoing is a decision somebody should make. A hotel that cannot book one room of
three does not silently cancel the other two: it tells the guest, proposes another room, and cancels
only if the guest says so. Write that as a flow, and let the cancel branch end with an `END` that
compensates:

```yaml
id: booking-the-guest-decides
name: Booking where the guest decides
steps:
  - { id: start, type: START, name: Start }
  - id: rooms
    type: ACTION
    name: Book a room
    preconditionStepId: start
    compensable: true
    compensationStepId: cancel-room
    forEach:
      items: rooms
      as: room
      onIterationFailure: continue      # keep what was booked; the step completes anyway
      output: roomBookings
  - { id: ask-guest, type: ACTION, name: Ask the guest, preconditionStepId: rooms }
  - { id: guest-decision, type: CHOICE, name: What did the guest say, preconditionStepId: ask-guest }
  - id: cancelled-by-guest
    type: END
    name: Cancelled by the guest
    compensate: true                    # undo what was booked, because the guest decided so
    preconditions:
      - { stepId: guest-decision, expression: "decision == 'cancel'" }
  - { id: confirm, type: ACTION, name: Confirm the booking, preconditionStepId: guest-decision }
  - { id: done, type: END, name: Booked, preconditionStepId: confirm }
  - { id: cancel-room, type: ACTION, name: Cancel the room }
```

Reaching `cancelled-by-guest` cancels whatever is still in flight and runs the compensations of every
compensable step that completed, newest first — one per room that was booked, none for the room that
was not — and the process ends `COMPENSATED`. It is the same rollback a failure starts, with three
differences: nothing failed, so no step is `ERROR` and the process is not counted as failed; the
reason is recorded on the process (`rollbackReason`) and in the `END`'s log; and it is written where
the decision is, so it reads as one. In a child process it fails the parent's `PROCESS` step, which
may roll the parent back in turn. See [`END` → `compensate`](/reference/step-types/#compensate).

Don't get the same effect by failing a step on purpose: that is an incident in the Errors tab, a
failed process in the metrics, and a flow that says the opposite of what happened.

### A cancelled step whose work completes anyway

The engine cancels steps that are still running: at the end of a rollback (a sibling branch failed),
when another branch reaches `END`, and when an `XOR` join with `compensateLosers` goes on without
them. Cancelling races with the work. A worker that had already made the booking, or a child process
that had already completed, reports `COMPLETED` after the cancellation — and that report used to be
dropped as stale, leaving the booking behind with nothing to undo it.

When the step declares a compensation, that late `COMPLETED` is now kept as a completed run, with what
it reported (on the run, not in the process variables — the compensation sees it), and undone:

- **In a failed process** the rollback picks it up. If the rollback had already finished, the process
  goes back to `ERROR`, runs a new pass of the compensation over just that run, and ends `COMPENSATED`
  again.
- **In a process that did not fail** (`END` reached, or an `XOR` join with `compensateLosers`) it is
  compensated as a *cleanup* — see below.

A late answer for a step without a compensation is still ignored, and so is one for a process an
operator cancelled: cancelling a process is not a rollback. Workers should still be idempotent, and a
compensation must tolerate undoing work that completed late.

### A child process cut short

A `PROCESS` step whose child is still running when the engine cancels the step leaves that child
half done: it may have held the room and not yet confirmed it. What happens to the child depends on
why the step was cancelled.

| The parent step was cancelled because… | The child |
|---|---|
| the parent is **rolling back** (a step failed and there is something to compensate), a `forEach` over `PROCESS` **failed fast**, the step's [group](#step-groups-handle-a-failure-in-one-part-of-the-flow) **failed**, an `XOR` join with `compensateLosers` abandoned its branch, or an `END` with `compensateAbandoned` cut its branch | is **rolled back**: what it has in flight is cancelled and its completed compensable steps are compensated, newest first. It ends `COMPENSATED` (`COMPENSATION_FAILED` if a compensation fails), also when it had nothing to undo. Its own children still running are rolled back the same way. |
| an **operator cancelled** the parent, an `END` without `compensateAbandoned` cut its branch, a `forEach` completed early (`completion: any` or a condition), or the parent failed with nothing to compensate | is **cancelled**, as before — nothing is undone. |

A child is undone **once, by one side**:

- **Child already `COMPLETED`** → the parent's compensation of its `PROCESS` step (`compensationStepId`)
  undoes it, as for any completed step — even when the completion is reported after the step was
  cancelled ([above](#a-cancelled-step-whose-work-completes-anyway)). The child itself is left alone.
- **Child still running** → the child undoes its own steps. The parent's `PROCESS` step stays
  `CANCELLED`, so its `compensationStepId` does not run.

A parent that is rolling back waits for the children it rolled back: it ends `COMPENSATED` only once
they have, and `COMPENSATION_FAILED` if one of them could not finish undoing. Cancelling a process
from the console, REST or MCP is still not a rollback, for it or for its children.

### Branches the flow abandons

Two things end a branch without failing the process: another branch reaching `END`, and an `XOR`
join going on with another branch. What those branches completed **in time** stands by default —
that is how they have always behaved. Two opt-ins undo it:

| Where | Field | What it compensates |
|---|---|---|
| an `XOR` `JOIN` | `compensateLosers: true` | The losing branches are cancelled as the join fires, and their completed compensable steps are compensated. Exactly one branch wins — the first whose link step completed (ties: the first listed in `preconditionStepIds`) — so a branch that completed too before the join was evaluated still loses, and is compensated. Inside a loop the join decides once per pass, and each pass's losers are its own: what a branch completed in a pass it won is kept, whatever a later pass decides. |
| an `END` | `compensateAbandoned: true` | The completed compensable steps of the branches this `END` cut short (not on the way to it, with a step after them it cancelled). |

Work that completed **late** — after the cancellation — is compensated with or without them.

With `compensateLosers`, a losing branch's outputs are **discarded**: once another branch has reached
the join, what a step of a losing branch reports is kept on its own run (its compensation sees it — the
booking id to cancel) and is not written to the process variables, so it never overwrites the
winner's. Without `compensateLosers` a losing branch runs on and its outputs are written as always.

These compensations are a **cleanup beside the flow**, not a rollback:

- They run one at a time, newest first, each over the runs it undoes.
- They do not change the process status: an `XOR` cleanup runs while the process carries on, an
  `END` cleanup runs after it is `COMPLETED`. Reaching `END` never cancels a cleanup in progress.
- If one fails after its retries, it is an **incident** — the failed compensation shows in the Errors
  tab for an operator — and the process neither fails nor rolls back because of it. A rollback that
  starts later for another reason does not halt on it either; it undoes the rest.
- A run a cleanup undid counts as undone: a later rollback does not undo it twice.

## Step groups: handle a failure in one part of the flow

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/NQPm-XgdSrI" title="EventConductor 2.52 · Step groups: when one part of the flow fails" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor in N minutes</em> · What's new in 2.52 (2:09) · English, with English and Spanish subtitles</p>
</div>

A whole-process rollback is right when a failure means the process cannot go on. Often only **a part**
of it failed: the room could not be held, but the guest can still be offered something else. A **step
group** scopes the failure to that part: its steps fail, are compensated and route on **as one**, and
the process carries on.

Declare the group in the top-level `groups`, and put steps in it with `group`:

```yaml
id: reserve-stay
name: Reserve a stay
groups:
  - id: reserve
    name: Reserve the stay
    timeout: PT10M               # optional: the group's own time limit
    onError: offer-alternatives  # where the flow goes on after a failure
    onTimeout: ask-front-desk    # …and after the group's timeout (defaults to onError)
steps:
  - { id: start, type: START, name: Start }
  - id: hold-room
    type: ACTION
    name: Hold the room
    topic: rooms
    preconditionStepId: start
    group: reserve
    compensable: true
    compensationStepId: release-room
  - id: charge-deposit
    type: ACTION
    name: Charge the deposit
    topic: payments
    preconditionStepId: hold-room
    group: reserve
    compensable: true
    compensationStepId: refund-deposit
  - id: confirm
    type: ACTION
    name: Confirm with the hotel
    topic: rooms
    preconditionStepId: charge-deposit
    group: reserve
  - { id: reserved, type: END, name: Reserved, preconditionStepId: confirm }
  - { id: offer-alternatives, type: USER_TASK, name: Offer the guest alternatives, formId: offer-alternatives }
  - { id: alternatives-offered, type: END, name: Alternatives offered, preconditionStepId: offer-alternatives }
  - { id: ask-front-desk, type: USER_TASK, name: Ask the front desk, formId: supplier-silent }
  - { id: front-desk-asked, type: END, name: Front desk asked, preconditionStepId: ask-front-desk }
  - { id: release-room, type: ACTION, name: Release the room, topic: rooms }
  - { id: refund-deposit, type: ACTION, name: Refund the deposit, topic: payments }
```

**When a group fails.** One of its steps fails for good — `ERROR` once its retries are spent, or a
`TIMEOUT` the step does not route with its own `onTimeoutStepId` — or the group's `timeout` elapses,
counted from the start of its first step.

**What the engine does then:**

1. It cancels what of the group is still running or waiting (a cancellation to the worker for a
   step at one), and no other step of the group starts.
2. It compensates the group's steps that **completed** and declare a compensation, one at a time,
   **newest first** — exactly as a rollback would, but only these. The step that failed is not
   compensated: it committed nothing.
3. Once nothing of the group is left, the flow goes on at `onError` — or at `onTimeout` when the
   group's own timeout fired (`onError` when the group has no `onTimeout`). That step runs whatever
   its own preconditions say, like an on-timeout step.

The failure is **handled** there: the process does not enter `ERROR`, the step that failed keeps its
`ERROR`/`TIMEOUT` as the record of what happened, and the process ends wherever the route takes it.
A group with no route for what happened — no `onError`, or a timeout with neither route — fails the
process exactly as its step would have, and the whole-process rollback undoes everything, the group
included.

If another branch reaches an `END` while a failed group is still undoing its work, the undoing goes on:
the compensation (or fallback) that is running finishes, and what of the group is left to undo is
compensated after it, as the cleanup of an abandoned branch. A `forEach` member that runs out of the
group's time takes the group's `onTimeout`, whatever its `onIterationFailure`.

**The group's timeout** is a business limit, not a per-attempt budget: when it fires, the step of the
group that is running times out **without spending its retries**, and the step's own
`onTimeoutStepId`, if it has one, is not taken — the group's route is. A `TIMER` inside a group is not
cut short by it.

Rules the validation enforces:

- A step names a group the definition declares; every group has at least one step; group ids are unique.
- `onError` and `onTimeout` name steps **outside** the group, and not compensations.
- They do not name the `START`, nor a step every step of the group waits for: that step has already run
  when the group fails. And groups do not route into each other (`a` to a step of `b`, `b` back to a step
  of `a`, directly or through other groups): the second failure would reach a group that has already failed.
- `START`, `END` and `CONTINUE_AS_NEW` are not members, nor is a compensation or a fallback (the
  recovery runs those, not the flow).
- No `loopBack` re-runs part of a group: a group fails and recovers once per process.
- Groups are for the top-level steps; the steps of an inline `PROCESS` body cannot name one.

On the diagram a group is drawn as a box around its steps, which you can collapse to a single node.

### When a compensation fails: `onErrorStepId`

A compensation can fail too — the hotel's system is down, the refund is refused. Without a plan B the
rollback stops there and the process reaches `COMPENSATION_FAILED`. Give the compensation an
`onErrorStepId` and the engine runs that step instead, then carries on:

```yaml
steps:
  - id: refund-deposit
    type: ACTION
    name: Refund the deposit
    topic: payments
    onErrorStepId: refund-by-hand   # runs if the refund fails after its retries
  - id: refund-by-hand
    type: USER_TASK
    name: Refund the deposit by hand
    formId: manual-refund
```

- When the compensation fails for good, its fallback starts; once the fallback **completes**, what that
  compensation should have undone counts as undone and the rollback goes on with the next compensation,
  newest first, as before. The process ends `COMPENSATED`.
- The fallback sees what the failed compensation saw: the `bookingId` it could not cancel, not the last
  one written to the process.
- If the fallback fails too, the rollback stops as it does today: `COMPENSATION_FAILED`.
- It applies wherever the compensation runs: a whole-process rollback, a compensating `END`, and the
  recovery of a step group.
- Only a compensation step may declare `onErrorStepId`, and the fallback has **no preconditions** — it is
  reached only through its compensation — and is not itself a compensation. For more than one step, make
  the fallback an inline `PROCESS`.

## Conditional skipping

Use `preconditionExpression` (a [JEXL](https://commons.apache.org/proper/commons-jexl/) expression) to skip steps based on process variables:

```json
{
  "id": "manual-review",
  "type": "USER_TASK",
  "name": "Manual Review Required",
  "formId": "review-form",
  "preconditionStepId": "validate",
  "preconditionExpression": "amount > 1000 && riskScore == 'HIGH'"
}
```

If the expression evaluates to `false`, the step does not run and the workflow carries on without
it: nothing else can start it, and the process finishes around it. (The step execution is left
`CANCELLED` rather than `COMPLETED` — see [Statuses](/reference/statuses/).)

### …and the other kind: a condition on one link

`preconditionExpression` gates the step **however it is reached**. When what you mean is "only by
this route", put the condition on the link instead:

```json
{
  "id": "ship",
  "type": "ACTION",
  "preconditions": [
    { "stepId": "pack" },
    { "stepId": "charge", "expression": "amount > 100" }
  ]
}
```

The two behave differently on purpose, and the difference is the whole reason both exist:

| | `preconditionExpression` (on the step) | `expression` (on a link) |
|---|---|---|
| Applies to | the step, by any route | that one incoming link |
| When false | the step is skipped and the process finishes | the link is unsatisfied and the step **waits** |
| Re-evaluated | every tick | every tick |

A step waiting on a false link condition is released as soon as what the condition reads changes.
If nothing ever changes it, the process waits indefinitely — see the caution in
[Step types](/reference/step-types/).

Available in JEXL expressions: all process variables by name.

## Running a stopped process again

A process that stopped — `ERROR`, or `CANCELLED` by an operator — can be put back to work in two
ways, from the process list, from the process detail, or through the MCP tools `retryProcess` and
`restartProcess`:

**Retry from failure** re-dispatches the steps that failed (in a cancelled process, the ones that
were cancelled) and leaves the ones that already succeeded alone. The right choice when the failure
was the environment.

**Restart from the beginning** puts every step back to the state it was created in and runs the
whole process again, the successful steps included, with the variables the process was created
with — re-running from the variables the failed run wrote would not be starting from the beginning.
The right choice when the run itself was wrong. Both re-run the same process instance, keeping its
id and business key, and both use the workflow definition as it was when that process was created.

Neither applies to a process whose saga is rolling back or has rolled back, to one whose business
key a later run has taken, or to a child process its parent step has replaced with another child —
see [Compensations and terminal processes](/guides/operating-running-processes/#compensations-and-terminal-processes).

Programmatically, publish the request rather than calling the use case, so it is carried out by the
node that owns the process:

```java
processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
    new RetryProcessRequested(processId)      // or: new RestartProcessRequested(processId)
));
```

Neither is accepted for a `COMPLETED` or `COMPENSATED` process, or for one still running.

## What this saves you

The three mechanisms on this page — a timeout and bounded retries per step, and compensation
declared as `compensable` plus `compensationStepId` — are fields of a step here because the engine
fixes how they behave. Expressing the same behaviour in a notation that assumes nothing costs a
great deal more: the
[comparison page](/guides/comparison/#what-the-diagram-costs-an-asynchronous-compensating-saga)
models this very saga in both, side by side, with both definitions downloadable.
