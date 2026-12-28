---
title: HTTP worker API
description: The long-poll protocol a worker in any language uses to serve EventConductor tasks over HTTP — endpoints, leases, attempts, statuses and reason codes.
---

The engine's side of [workers over HTTP](/guides/http-workers/). All endpoints are `POST`, take
and return JSON, and live under `/workflow/api/workers`. Enabled with
`workflow.workers.http.enabled=true`; see [Configuration](/reference/configuration/#workers-over-http-workflowworkershttp).

## Authentication

`X-Api-Key: <key>` where the key is one of `workflow.workers.http.api-keys` (a worker credential:
it opens this API only) or the engine's `workflow.message-api.api-key`. With no key configured the
request needs the application's Spring Security or `workflow.message-api.allow-anonymous=true`;
otherwise `401`.

## `POST /activate`

Long-polls for tasks and leases them to the caller.

```json
{ "workerId": "py-1", "topics": ["payments"], "maxTasks": 4, "leaseMs": 60000, "waitMs": 20000 }
```

| Field | Default | |
|---|---|---|
| `workerId` | required | Who is asking (≤ 255 chars); recorded on the lease and, since 2.49, on the step it is working on (shown in the console and the API). |
| `topics` | required | Step topics this worker serves. |
| `maxTasks` | `1` | At most this many tasks (capped by `max-tasks`). Ask for as many as you have free slots. |
| `leaseMs` | `default-lease` | How long the tasks are yours without a heartbeat (1 s … `max-lease`). |
| `waitMs` | `0` | How long to wait when there is nothing (capped by `max-wait`); `0` answers at once. |

Answer `200`, possibly with no tasks when the wait ran out:

```jsonc
{ "tasks": [ {
    "id": "6f1c…",                     // the task (the step execution) — stable across redeliveries
    "processId": "a41e…", "workflowDefinitionId": "order", "stepId": "charge",
    "taskId": "charge@2",              // the task contract, when the step references one
    "topic": "payments",
    "variables": { "amount": "42", "currency": "EUR" },
    "attempt": 1,                      // echo it on every reply
    "delivery": 1,                     // how many times it was handed out; > 1 = redelivered
    "leaseToken": "c0d3…",             // echo it on every reply and heartbeat
    "deadline": "2026-10-18T10:01:00Z", // when the lease expires
    "initiator": {                     // who the process runs for; absent when it has none
      "type": "user", "subject": "ana", "roles": ["agent"], "scopes": [], "claims": {"tenant": "acme"}
    },
    "assertion": "eyJraWQiOi…",        // the engine's signature over this task, signed at the lease
    "initiatorToken": "eyJraWQiOi…"    // who the process runs for, to exchange for a token; with initiator-tokens enabled
} ] }
```

`POST /workflow/api/workers/token-exchange` `{assertion, audience, scopes}` → `{accessToken, expiresIn}`: the engine
gets a token for `audience` on behalf of the user the presented task runs for (`workflow.security.token-exchange.*`).
401 the assertion does not verify, 403 the audience is not allowed, 409 `TASK_FINISHED` the task has already ended
(an assertion outlives its task; a token is only given while the task runs), 422 `NO_INITIATOR`, 502 the identity
provider refused. Same credentials as the rest of this API.

`assertion` is a compact JWS the engine signs when it leases the task (`workflow.security.task-assertions.enabled`,
on by default): verify it against `GET /workflow/.well-known/jwks.json` to know the task is one the engine
dispatched, for your topic, unchanged. Its claims and the check are in
[Workers › Is this task real?](/guides/workers/#is-this-task-real).

Variables are the engine's strings; a structured value is its JSON text.

Each task handed out is reported to the engine as started (2.49): its step goes `RUNNING` and the
step execution's `workerId` becomes the activation's `workerId` — what the console and the processes
API show. When `delivery` > 1 the process log first gets *Task redelivered to worker … (delivery n)*.
The report changes nothing in this API: the answer, the lease and every reply's checks are as before,
and an activation is answered even if the engine cannot take the report at that moment (the step then
shows `PENDING` until the worker replies). An expired lease leaves the step `RUNNING` with its last
holder until the task is taken again — see [Leases](/guides/http-workers/#how-it-behaves).

## `GET /stream` (SSE, 2.50)

The same activation, pushed: `GET /stream?workerId=…&topics=a,b&maxTasks=4&leaseMs=60000` with
`Accept: text/event-stream` answers `text/event-stream`:

| Event | `data` |
|---|---|
| `open` | `{"streamId", "maxTasks", "keepaliveMs"}`, once, first |
| `task` | one element of `/activate`'s `tasks` (the event `id` is the task id) |
| `ping` | empty; every `workflow.workers.http.sse.keepalive` while idle |

Leasing, `attempt`, `leaseToken` and `delivery` are `/activate`'s. The stream never holds more than `maxTasks`
(default 1, capped by `max-tasks`) tasks leased and unanswered; a task stops counting when it is completed,
failed, its cancellation heard, or its lease expires. Answer with the endpoints below. Before the stream starts:
`400`, `401`, `429` (`sse.max-streams` reached, `Retry-After`), `503` (shutting down). The engine ends a stream
after `sse.max-duration`; reconnect. See [Workers over HTTP → Task streams](/guides/http-workers/#task-streams-sse).

## `POST /tasks/{id}/complete`

```json
{ "leaseToken": "c0d3…", "attempt": 1, "variables": { "chargeId": "ch-1", "total": 42.5, "lines": [ { "sku": "A" } ] } }
```

Every reply — this one and the ones below — says which hold of the task it comes from: the `leaseToken` and the
`attempt` of the activation. **Since 2.55 the `leaseToken` is required** (`400` without it), and one that is not the
task's current one is refused with `409 LEASE_LOST`: the lease expired and another worker has the task, or the
caller never had it. A task's `id` and `attempt` are shown by the processes API, so they prove nothing; the token is
only given to the worker that leased the task. A lease that expired and that nobody has taken since is still yours.

Output variables may be any JSON: strings are kept as they are, anything else is stored as its JSON
text (what a Java worker's output becomes). `204`.

An output over the engine's [input limits](/reference/configuration/#input-limits) — a value over
1 MiB, more than 500 variables, more than 8 MiB in all — can never be accepted, so it is not answered
"retry": the engine **fails the task itself** with the reason (`WORKER_REPLY_REJECTED: …`, a final
failure: the step's `retries` are not spent, since the handler would produce the same output), removes it
from the queue and answers `422 REJECTED`. Do not send it again; there is nothing left to report.

## `POST /tasks/{id}/fail`

```json
{ "leaseToken": "c0d3…", "attempt": 1, "code": "CARD_DECLINED", "message": "insufficient funds", "retryable": true }
```

The reason `CARD_DECLINED: insufficient funds` is logged on the process. `retryable` (default
`true`) spends the step's `retries`; `false` fails the step at once. `204`. A reason longer than the
engine keeps in one value (1 MiB) is cut, not refused.

## `POST /deactivate` (2.51)

The worker is stopping. Call it before you close a long-poll or a task stream:

```json
{ "workerId": "py-1" }
```

The worker's activations waiting on the engine answer at once, with no tasks. Answer `200`
`{"ended": 1}`, with how many ended; `400` without a `workerId`. Its [task streams](/guides/http-workers/#task-streams-sse)
on that node end too: read what was already on the way to the end, and give back what you will not run.

**Why:** a servlet container does not notice that a caller hung up while it holds the request. Without this
call, the engine leases the next task to the stopped worker's request until its `waitMs` runs out. Nobody reads
that request, so the task waits for its lease to expire (`leaseMs`) before another worker gets it. A
`receive` under way may still bring tasks leased in the same instant: run them, or give them back.

## `POST /tasks/{id}/release` (2.51)

Gives back a task the worker will not run, for example one that arrived while it was stopping:

```json
{ "leaseToken": "c0d3…" }
```

The lease ends now and the next worker that asks gets the task, with `delivery` + 1. A `leaseToken` that is no
longer the task's (the lease expired and was taken again) changes nothing. `204` either way; `400` without a
`leaseToken`.

## `POST /tasks/{id}/heartbeat`

```json
{ "leaseToken": "c0d3…", "extendMs": 60000 }
```

Extends the lease to now + `extendMs` (capped by `max-lease`). Answer `200`:

```json
{ "cancelled": false, "deadline": "2026-10-18T10:02:00Z" }
```

`{"cancelled": true}` means the engine cancelled the task: stop, report nothing. Heartbeat every
third of the lease or so; a lease that expires hands the task to another worker.

## `POST /tasks/{id}/inject`

For DYNAMIC steps: add steps to the process, then `complete` the task.

```json
{ "leaseToken": "c0d3…", "attempt": 1, "steps": [ { "id": "ship-a", "type": "ACTION", "topic": "shipping", "preconditionStepId": "plan" } ] }
```

The batch is validated engine-side; a rejected batch fails the DYNAMIC step with the reason. See
[Dynamic workflows](/guides/dynamic-workflows/). `204`.

## Reporting while the task runs (2.50)

While it holds a task, a worker can tell the engine more than "done" or "failed". Each call echoes the
`leaseToken` and the `attempt`, is checked like `complete` (an unknown task `404`, a replaced attempt
`409 STALE_ATTEMPT`, a lease that is not yours `409 LEASE_LOST`, a cancelled task `409 CANCELLED`, the engine unavailable `503`), answers `204`, and leaves the task the
worker's to complete or fail afterwards. They are visibility, not the outcome: a worker that cannot
send one should log it and carry on.

### `POST /tasks/{id}/log`

```json
{ "leaseToken": "c0d3…", "attempt": 1, "level": "Warning", "message": "the gateway answered in 9 s" }
```

A line in the step's log, beside the engine's own: the process's *Messages* tab (`Info`, `Warning`) or
*Errors* tab (`Error`), and `GET /workflow/api/processes/{id}/logs`. `level` is `Info` (default),
`Warning` or `Error`, case-insensitive. An `Error` line does not fail the task — use `/fail` for that.
Lines longer than 8 192 characters are cut; a sensitive variable's value is masked as in every log line.

### `POST /tasks/{id}/resources`

```json
{ "leaseToken": "c0d3…", "attempt": 1, "name": "Receipt", "url": "https://pay.example.com/receipts/ch-1" }
```

A named link on the process — its *Resources* tab and `GET /workflow/api/processes/{id}/resources` — for
a document the task produced, a ticket it opened, a dashboard. `url` must be an absolute `http` or
`https` URL (`400` otherwise); `name` is required, at most 255 characters.

### `POST /tasks/{id}/variables`

```json
{ "leaseToken": "c0d3…", "attempt": 1, "variables": { "progress": 50, "stage": "authorised" } }
```

Merged into the process now, while the step still runs (the *Variables* tab and the API show them),
values taken as `complete` takes them. The completion still reports the task's outputs. Not applied
for a step that declares an `output` mapping — only its mapped outputs may reach the process — the
engine logs a warning on the step instead; for a forEach iteration they stay on the iteration, as its
outputs do.

### Limits

Per task attempt: 500 log lines, 50 resources, 200 variable updates; past them a call is `400`. The
counts are kept by the engine node the worker calls; the system properties
`eventconductor.task-report.max-log-lines`, `.max-resources`, `.max-variable-updates`, `.max-log-length`
and `.max-url-length` raise them. The input limits of every event (500 variables, 1 MB a value) apply
as well.

## Errors

Errors are RFC 9457 problem details with a `reason`:

| Status | `reason` | Meaning | Worker should |
|---|---|---|---|
| `400` | `INVALID` | Malformed request (missing `attempt`, `leaseToken`, `steps`, …), a resource URL that is not http(s), a reporting limit reached, or a mid-task report or injected document over the input limits. | Fix the call. Never retry it as it is; if you cannot complete the task, `fail` it. |
| `401` | — | Missing or wrong `X-Api-Key`. | Fix the credential. |
| `404` | `NOT_FOUND` | No such task waiting for a reply: answered already (by another worker after a redelivery), cancelled and dropped, or never served over HTTP. | Drop the task. |
| `409` | `STALE_ATTEMPT` | The step ran again; this reply is for an attempt the engine abandoned. | Drop the task. |
| `409` | `LEASE_LOST` | The `leaseToken` is not the task's current one: the lease expired and the task was given to another worker, or it was never yours. | Stop; drop the task. |
| `409` | `CANCELLED` | The engine cancelled the task; the reply is not wanted. | Drop the task. |
| `422` | `REJECTED` | `complete`: the output is over the engine's input limits. The engine failed the task with that reason and removed it. | Drop the task. |
| `429` | `OVERLOADED` | Too many activations waiting on this node. `Retry-After: 1`. | Retry after a second. |
| `503` | `UNAVAILABLE` | The engine could not take the reply right now. `Retry-After: 1`. | Retry with back-off — the task stays yours. |

## Guarantees

- **At least once.** A task is redelivered when its lease expires; a worker must be idempotent.
- **Not for ever.** A task leased `workflow.workers.http.max-deliveries` times (default `100`) and never
  answered — every worker that took it crashed, lost the engine or could not report — is failed with
  `TASK_DELIVERY_LIMIT` (a final failure) instead of being handed out again. A step `timeout` bounds
  it sooner. Answer every task you take: a result you cannot send is a `fail`, not silence.
- **Visible.** A leased task's step is `RUNNING` on the worker that holds it; a redelivery names the
  new holder and is logged on the process.
- **No lost replies.** A reply the engine cannot take right now answers `503` and the task stays queued.
  A reply it will never take is not answered `503`: see `422` and `400` above.
- **No late or foreign replies.** A reply for an abandoned attempt, or from anyone but the holder of the task's
  lease, never reaches the process; the engine logs it. The same reply sent twice is taken once (the second gets a
  `404`).
- **No lost tasks.** A task stays queued until it is answered, cancelled, or its step no longer waits for
  it — never for its age alone: a step may wait as long as it takes for a worker, and a worker may hold a
  task, heartbeating, as long as it needs. A cancellation takes the dispatch it names (or an earlier one),
  so one that arrives after the step was retried leaves the retry queued.
- **No duplicate leases.** Concurrent activations — on any number of nodes — never get the same
  task while its lease runs (`SELECT … FOR UPDATE SKIP LOCKED` on the shared queue).
