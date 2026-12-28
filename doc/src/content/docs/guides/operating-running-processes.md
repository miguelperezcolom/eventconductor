---
title: Operating running processes
description: Change a live process by hand — set its variables, complete a step, run it again from a step — and work through incidents, with every operation authorized and audited.
---

Retry, restart, pause, resume and cancel act on a process as a whole. Sometimes an operator needs to reach inside one: a worker wrote a wrong value, a payment was taken by phone so the step that charges the card must not run, a downstream system was fixed and the run should resume a few steps back. EventConductor has three **manual operations** for that — the instance modification of Camunda Operate, the reset of Temporal — and an **Incidents** view that groups the failures waiting for someone.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/wU97PnUQ204" title="EventConductor · 11. Operating running processes" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;">Chapter 11 of <em>EventConductor in N minutes</em> (2:26) · English, with English and Spanish subtitles</p>
</div>

| Operation | What it does | Allowed on |
|---|---|---|
| **Set variables** | Writes `set`, deletes `remove` | a `RUNNING`, `PAUSED` or `ERROR` process |
| **Complete step** | Marks one step execution `COMPLETED` with the output variables you give, as if its worker had answered, and lets the flow carry on | a `PENDING`, `RUNNING`, `AWAITING_RETRY`, `ERROR` or `TIMEOUT` step of a `RUNNING`, `PAUSED` or `ERROR` process |
| **Retry from step** | Reopens a step and every step downstream of it; the flow runs again from there | a step the process has already reached, of a `RUNNING`, `PAUSED` or `ERROR` process |

To move a process onto another version of its definition instead, see [Migrating running processes](/guides/migrating-running-processes/).

All three are reached from the process detail page (**Set variables**, **Complete step**, **Retry from step** — each opens a dialog that asks for the reason), the [processes REST API](/reference/processes-rest-api/#manual-operations) and the [MCP tools](/guides/mcp-overview/). A **reason is mandatory**.

## How an operation runs

Like the other operator commands, the door that takes the request — UI, REST, MCP — does not carry it out. It checks what it can answer at once (the process exists, its status and the step's allow the operation, the caller may do it) and publishes a request event (`set-process-variables-requested`, `complete-step-manually-requested`, `retry-from-step-requested` on `upstream`). The node that owns the process carries it out, **under the process lock**, reading the process again and checking again — it may have moved on in between. A request that is refused at that point is not lost silently: the refusal is written to the process log with the reason.

The operations emit the normal domain events, so step-over, the [process index](/guides/process-index/) and the analytics read model stay consistent in every mode (embedded + memory, embedded + JPA, Kafka). A request delivered twice is harmless: writing a value that is already there changes nothing, completing a step that is already `COMPLETED` does nothing, and a retry from a step simply reopens it again.

## Set variables

```http
POST /workflow/api/processes/{id}/variables
{"set": {"checkIn": "2026-11-02"}, "remove": ["tempQuote"], "reason": "Guest moved the stay by phone"}
```

Names starting with `__` are the engine's own (`__task`, `__escalations`, a group's `__group.<id>.startedAt` …) and cannot be set or removed: the request is refused with `400`, and so is a *complete step* whose `variables` name one, or a batch that would.

What the variables feed follows them, exactly as when a worker writes them: a `WAIT_FOR_MESSAGE` step's correlation key, and a `TIMER` or `deadline` computed from a variable (`until: checkIn - 3d`), are re-armed. On a `RUNNING` process, a step held by a [link guard](/guides/workflow-definitions/) that now holds is released. A `PAUSED` process keeps its successors held until it is resumed; an `ERROR` process stays failed — fix the data, then retry.

## Complete step

```http
POST /workflow/api/processes/{id}/steps/{stepExecutionId}/complete
{"variables": {"paymentRef": "PHONE-8812"}, "reason": "Paid by phone"}
```

- A step still at a worker is told to stop (`TaskCancellationRequested`), as a cancel does. If the worker answers anyway, the answer is dropped: the step is terminal. A `PROCESS` step's running child process is cancelled.
- The output variables are written onto the process like a worker's reply.
- The step goes to `COMPLETED` through the ordinary status pipeline and its successors start. A failed process whose **last** blocking failure this was goes back to `RUNNING` — `finished` is cleared, so the analytics retract its failure; with another failure still standing it stays `ERROR`.
- `LOCK` and `UNLOCK` steps are refused (completing a `LOCK` without the lock would enter a critical section unprotected), and so are compensation steps, which only the saga rollback runs.

**Compensation.** A step completed by hand *is* completed: if the saga fails later, its compensation runs like any other completed step's. That is what saying it completed means.

## Retry from step

```http
POST /workflow/api/processes/{id}/retry-from/{stepId}
{"reason": "Partner API fixed"}
```

`stepId` is the definition's step id. That step and, transitively, every step that depends on it go back to the state they were created in: steps whose preconditions name it (links, a `JOIN`'s branches, a `CHOICE`'s outgoing edges) and its on-timeout route. Everything else — upstream steps, parallel branches that do not depend on it — is left exactly as it is.

- **JOIN.** A `JOIN` downstream waits again for the reopened branch; its other branches stay completed and are not re-run.
- **CHOICE.** A `CHOICE` downstream decides again, from the variables as they are now: its latch is released together with its branches. To change the route, set the variable, then retry from a step at or before the `CHOICE`. Retrying from one branch of a `CHOICE` re-runs that branch only if the `CHOICE` would still pick it.
- **Late replies.** Each reopened step gets a new dispatch number (the attempt number every task carries), so a worker still answering for the abandoned attempt is ignored rather than taken for the re-run's result. A step still at a worker is told to stop; a `PROCESS` step's running child is cancelled.
- **The process.** A failed process goes back to `RUNNING` with `finished` cleared, as with retry and restart. A `PAUSED` process stays paused; the reopened steps wait for the resume.

It is refused when:

- the step has not run yet — there is nothing to run again from it;
- another failed step is **not** downstream of it: the process would fail again at once. Retry from a step both depend on, or deal with the other failure first. A failure the flow has already handled, by its group's `onError` route, does not count;
- a step to reopen is queued for a lock (`WAITING_ON_LOCK`) on a live process;
- the step is a compensation.

### Locks

The definition's `processLock` is taken again the way a [restart](/guides/starting-a-process/) takes it: a failed process gave it up when it failed, and as soon as the process is `RUNNING` again the step-over gate re-acquires it — or queues the process until it is free.

A step-level critical section (`LOCK` … `UNLOCK`) is different, because the `LOCK` step that opened it is upstream and is not re-run. When the reopened steps include work inside a section the process no longer holds (its `UNLOCK` is reopened too, or there is none), the lock is taken again, without queueing. If another process holds it by now, the retry point **moves back to the section's `LOCK` step**, which re-runs and queues for the lock like any `LOCK`. The audit line says which happened. The re-run never enters a critical section without its lock. When there is a `processLock` too, it comes first: if the process has to queue for it, the retry point moves back to the `LOCK` step as well.

When the retry reopens several `LOCK` steps, the process gives their locks back and takes each one when the flow gets to it. With a later one in hand while it queued for an earlier one, it could be what the holder of that one waits for. A restart does the same.

A parallel branch that the retry does not reopen, but that is inside a section, waits for the lock too. So does a process brought back by the other operations: **retry** (the process, one of its steps, or many at once in a batch) and **complete step**, when it reopens a failed process. Nothing moves back there. The section's `LOCK` step goes to `WAITING_ON_LOCK`, takes its place in the queue, and says "Waiting to take its lock again: the process gave it up when it stopped". The steps of the section start once it has the lock; the ones already completed are not run again, and steps outside the section do not wait. Several locks are taken in the order of the flow. A process that never let its locks go (`PAUSED`, or `ERROR` with `processLock.holdOnError`) goes on with them.

## Loops and forEach

The operations see a process the way the orchestrator runs it: one **current** execution per step. A loop's earlier passes (`repeat`, `loopBack`) are history, and a forEach is one step whose iterations its container drives.

| Target | Complete step | Retry from step |
|---|---|---|
| A loop step's **current pass** | Completes it as if its worker had answered; its `until`/`while` is then decided | Reopens it (and what follows); it runs again as the same pass and decides again — no new pass is added |
| An **earlier, superseded pass** | Refused: it is history | Not a target: a retry is planned over current executions |
| A forEach **iteration** | Allowed while its container is still running it. The outputs are recorded on the iteration, never on the process, and the container collects them into its `output` | Not a target — retry from the forEach step |
| A forEach **container** (the step) | Stops its iterations (those in flight are told to), completes the step; the outputs go onto the process. Its `output` collection is not produced — pass it as an output variable if what follows needs it | Discards its iterations (those in flight told to stop) and evaluates `items` afresh when it runs again. To re-run only the failed iterations, retry the step instead |

A failure on one branch also stops a forEach at work on another: its step shows `CANCELLED`. When the process goes on, by a retry, a retry from another step or a step completed by hand, that forEach goes on too, with the iterations it had not completed.

An iteration of a forEach that has already failed is refused ("complete or retry the forEach step itself"). Earlier passes kept as history still count against the loop's caps (`maxIterations`, `maxSuccessfulExecutions`); restart the process to start a loop's count over. Incidents list the current executions too: a failed forEach is one incident on its step, not one per iteration.

## Compensations and terminal processes

None of the operations applies to a finished process: `COMPLETED`, `CANCELLED` (use retry or restart, which revive what the cancel stopped), `COMPENSATED` and `COMPENSATION_FAILED`. A failed process whose **saga rollback is under way** — a compensation is about to run, is running or is waiting out a retry — is refused for complete-step and retry-from-step: the rollback is undoing exactly what they would build on. Once it ends the process is `COMPENSATED` or `COMPENSATION_FAILED`, finished either way. Setting variables is allowed during a rollback; it moves no step.

The process commands follow the same rule. **Retry, restart and step retry** are refused (`409`; skipped as *not applicable* by a batch or an incident's "Retry all") while the rollback is under way and after it ran — a cancel in between does not make the process retryable again. **Cancel** is refused on a `COMPENSATED` or `COMPENSATION_FAILED` process; on one that is still rolling back it stops the compensations that have not run and leaves the process `COMPENSATION_FAILED`, with what was and was not undone readable on its steps. Two more stopped processes are not revived: one whose business key a later run took (`businessKeyPolicy`), and a child process its parent [no longer waits for](#a-failed-child-process). And a step retry is refused for a failure the flow already handled — the step's group routed it through `onError`/`onTimeout` — since running the step again would open a second path beside the route.

### A failed child process

When a child process fails, so does the `PROCESS` step that started it, and usually its parent. There are two ways on:

- **Retry the parent.** Its step starts a **new** child process.
- **Retry the child** — or restart it, retry or complete its failed step, or retry it from a step. The parent goes on with it: its `PROCESS` step goes back to waiting for that child, with its whole `timeout` ahead, and the parent goes back to `RUNNING`, and so do the processes above it. When the child completes, the step completes with its output, as if the child had never failed. If another step of the parent failed too, the parent stays in `ERROR` until that one is dealt with; if the `PROCESS` step has a compensation, the child is refused instead, because its work would be undone as soon as it was done.

A parent that went on without the child is left alone, and the child is picked up by itself: one that completed, or whose `forEach` goes on with the other items (`onIterationFailure: continue`).

With [namespaces or flow authorization](/guides/security/) on, getting the parent going is operating it: whoever picks the child up has to be allowed to operate the parent, and every process above that would go on. If they are not, the child is refused, and somebody who is has to do it. The log of each process that goes on says who picked the child up.

A request that is refused says why, in the console too. One that was accepted and could not be carried out, or that came from the console, is also in the log of the child (*Operations* tab). With namespaces or flow authorization on, that line does not say what became of the parent: more people may read the child than the parent.

Do one or the other. When both are retried, in a batch or an incident's "Retry all", the first one does it and the second is refused, so the work is not done twice.

The child is refused (`409`, with the reason) when its parent no longer waits for it:

| The parent… | What to do |
|---|---|
| was rolled back, or is rolling back | nothing: the child's work would be for nobody. Start a new process |
| was cancelled | retry the parent |
| went on another way: the step's `onTimeoutStepId`, its group's route, or completed by hand | nothing |
| has started another child, or is starting it | operate on that one |
| ran the child for an item of a `forEach` that failed | retry the parent: it runs the failed items again |
| has another failed step, and this one has a compensation | retry the parent. Or retry that step first and then this process: that step does not run until this process is picked up too |
| failed and gave up a lock it needs (its `processLock`, or a section it is inside) | retry the parent: it takes the lock first. With `holdOnError` the lock is still its own, and the child can be retried |

## AGENT invocations

An [`AGENT` step](/guides/workflow-agents/)'s invocation has effects outside the engine, and only its runtime can say
how it ended. While any invocation of the process is **under review** (`REVIEW_REQUIRED`, the process `PAUSED`),
complete-step, retry-from-step and [migration](/guides/migrating-running-processes/) are refused (`409`): only the
runtime's correlated reconciliation releases the hold. Resume, retry and restart wait for it too. Setting variables
is allowed (it moves no step; the agent's request was rendered before dispatch), and updates wait because the process
is paused.

An invocation **in flight** (`PENDING`, `RUNNING`) is not completed, reset or re-dispatched by hand. Completing it,
completing the forEach it is an iteration of, a retry-from that would reopen it, migrating and restarting are all
refused, because its outcome would be unknown and a second invocation would run beside it. Cancel the process to
stop it: the cancellation holds the invocation until the runtime confirms. Once an invocation has a known outcome
(`ERROR`, `TIMEOUT`), the step is operated on like any other.

## Incidents

An **incident** is a failure an operator can act on: a step execution in `ERROR` (or in a `TIMEOUT` with no on-timeout route) of a process that is `ERROR`. The **Incidents** page groups them by **workflow, step and error family**, most failures first, with how many steps and processes each group holds and when it was first and last seen.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/ALT07Mw9DuU" title="EventConductor deep dive · Incidents: when a run needs you" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 7 (2:18) · English, with English and Spanish subtitles</p>
</div>

The error family is the step's last error line with what varies between occurrences taken out — ids and UUIDs become `<id>`, numbers `#`, quoted values `'…'` — so *Payment 4711 declined for 'ACME'* and *Payment 4712 declined for 'Initech'* are one incident, while a timeout of the same step is another. Opening a group lists its processes (each a link to the process) and offers **Retry all**, which asks for a reason and retries every failed step of the group, each exactly like a step retry from the console and each recorded in its process's audit trail.

```http
GET  /workflow/api/incidents?definitionId=orders
GET  /workflow/api/incidents/{key}/processes
POST /workflow/api/incidents/{key}/retry   {"reason": "Gateway back up"}
```

The grouping reads at most `workflow.incidents.scan-limit` failed steps (default 10000, the most recent first) and says when it stopped there (`truncated`). A group retry is a `RETRY` [batch operation](/guides/searching-and-bulk-operations/#batch-operations) over the incident (2.30): it answers at once with the batch's id, and the batch runner retries each member process's failed steps of the incident in the background — throttled, one node at a time, resumable and cancellable, each recorded in the process's audit trail with the operator who asked and the reason (followed by the batch id). The UI's *Retry all*, `POST /workflow/api/incidents/{key}/retry` (whose `Location` names the batch) and the `retryIncident` MCP tool all create it; follow it on the Batch operations page. On JPA the query is two indexed reads — failed processes joined to their failed steps, then the error lines of just those processes — in plain JPQL, the same on PostgreSQL, H2, MariaDB and Oracle; the grouping into families happens in the engine, identically for every store.

## Audit

Every manual operation leaves a line in the process's own log:

```
[retry-from-step] by alice: ran the process again from step b; reopened b (was COMPLETED), c (was ERROR); the process is running again — reason: Partner API fixed
```

- **Who** — the line's `workerId` is `operator:<subject>`, the caller as identified at the door (`operator:anonymous` when nobody was);
- **when** — its timestamp;
- **what changed** — old and new values for variables, the step and its previous status, the reopened steps, the locks re-taken;
- **why** — the reason.

The process detail page lists these lines in its **Operations** tab; they also come back from `GET /workflow/api/processes/{id}/logs` and the `getProcessLogs` MCP tool. Each operation counts on the `eventconductor.processes.operations` counter, tagged `operation` (`set-variables`, `complete-step`, `retry-from-step`, `retry-incident`) and `workflowDefinitionId` — see [Observability](/reference/observability/).

## Authorization

These are admin operations. Two gates apply, at every door (UI, REST, MCP, the incident retry):

1. With `workflow.security.flow-authorization.enabled=true`, the definition's `requiredScopes` / `requiredRoles` — as for every other command on its processes.
2. `workflow.security.operations.required-roles` — roles the caller must **all** hold for any manual operation, whether or not flow authorization is on. Empty by default: the manual operations are then gated exactly like the other commands.

```properties
workflow.security.operations.required-roles=workflow-admin
```

A caller who lacks something gets `403` naming it (the UI and MCP say it). The caller is resolved by the same `CallerResolver` as everywhere else — see [Configuration](/reference/configuration/).

## Over many processes at once

Changing variables and retrying from a step are also [batch operation](/guides/searching-and-bulk-operations/#batch-operations) types: `SET_VARIABLES` (variables to set and to remove) and `RETRY_FROM_STEP` (a step id) apply the operation to every process a filter matches, each through the same use case, authorization and audit as a single one — the batch's creator is the operator each audit line names, with the batch's reason (mandatory) and its id.
