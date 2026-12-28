---
title: Workers over HTTP (any language)
description: Serve ACTION steps from a worker in any language — Python, Go, Node, a shell script — by long-polling the engine over HTTP, without Kafka.
---

A worker does not have to be a JVM process or speak Kafka. With **workers over HTTP** the engine
holds the tasks of the topics you choose in a durable queue, and a worker in any language
**long-polls** for them, runs its business logic, heartbeats while it works and answers — over
plain HTTP and JSON. It is the same model as Zeebe job workers or Conductor polling workers, and it
runs side by side with [embedded and Kafka workers](/guides/workers/): only the topics you list are
served over HTTP.

What you keep from the other transports: at-least-once delivery, the `attempt` check that keeps a
late reply from corrupting a retried step, cancellation, declared non-retryable failures, and
DYNAMIC step injection.

## 1. Turn it on in the engine

```yaml
workflow:
  workers:
    http:
      enabled: true
      topics: [payments]            # the step topics served over HTTP; "*" = every topic
      api-keys:                     # worker credentials (X-Api-Key), good for the worker API only
        python-payments: ${PAYMENTS_WORKER_KEY}
```

- It works in every mode: **embedded + memory** (tests), **embedded + JPA** and **Kafka + JPA**.
  With JPA the queue is the `http_task` table (Flyway `V50`), shared by every node, so a worker may
  call any node of a cluster.
- `topics` lists step topics. A step with no `topic` is on `downstream`. `*` serves every topic
  *except* the built-in tasks (USER_TASK, RULE, HTTP_CALL, LLM_CALL, PUBLISH_EVENT), which keep their own
  runtimes unless you name their topic explicitly.
- Every other topic still goes to the embedded or Kafka workers.
- With [sharding](/guides/sharding/), each shard has its own database and so its own queue: point
  a worker (or one worker instance per shard) at each shard.

A step served over HTTP is an ordinary ACTION (or DYNAMIC) step:

```json
{ "id": "charge", "type": "ACTION", "topic": "payments", "retries": 3, "timeout": 120000,
  "preconditionStepId": "start" }
```

## 2. Write the worker

### Python

The [Python SDK](https://github.com/miguelperezcolom/eventconductor/tree/main/sdks/python/eventconductor-worker)
(`sdks/python/eventconductor-worker`, standard library only) handles polling, concurrency,
heartbeats, retries and shutdown:

```python
from eventconductor_worker import Worker, TaskError

worker = Worker("http://localhost:8080", api_key="my-worker-key", concurrency=4)

@worker.task("payments")
def charge(task):
    if task.variables["amount"] == "0":
        raise TaskError("ZERO_AMOUNT", "nothing to charge", retryable=False)
    return {"chargeId": f"ch-{task.process_id}"}

worker.run()
```

### Java: `worker-remote`

A Java worker does not need to speak the protocol by hand: write ordinary `TaskHandler`s (or implement a
[generated task contract](/guides/workers/#generating-a-worker-from-a-task-contract)) and add `worker-remote` —
the same handlers that run embedded or over Kafka:

```properties
eventconductor.worker.remote.url=http://localhost:8080
eventconductor.worker.remote.api-key=my-worker-key
# eventconductor.worker.remote.topics=payments      (default: the topics of your TaskRegistrations)
# eventconductor.worker.remote.headers.X-Gateway-Key=...   (a proxy's own credential, if one is in front)
```

It long-polls with as many `maxTasks` as it has free slots, heartbeats running tasks, retries replies on `503`,
backs off while the engine is down and lets running tasks finish on shutdown. With
`eventconductor.worker.remote.delivery=sse` (2.50) it holds a [task stream](#task-streams-sse) instead of
long-polling; everything else is the same. See
[Remote worker](/guides/workers/#remote-worker-worker-remote) for every property, and `examples/remote-worker`.
To start a new one, generate it — Spring Boot, plain Java, Micronaut or Quarkus — with the
[worker archetype](/guides/new-worker-service/).

### Anything else

The protocol is five POSTs; a minimal worker with `curl`:

```bash
KEY=my-worker-key; ENGINE=http://localhost:8080/workflow/api/workers

# Wait up to 20 s for one task of topic "payments", leased for 60 s.
TASK=$(curl -s -X POST $ENGINE/activate -H "X-Api-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{"workerId":"sh-1","topics":["payments"],"maxTasks":1,"leaseMs":60000,"waitMs":20000}' | jq '.tasks[0]')

ID=$(echo "$TASK" | jq -r .id); ATTEMPT=$(echo "$TASK" | jq .attempt)
LEASE=$(echo "$TASK" | jq -r .leaseToken)

# ... do the work ...

curl -s -X POST $ENGINE/tasks/$ID/complete -H "X-Api-Key: $KEY" -H 'Content-Type: application/json' \
  -d "{\"leaseToken\": \"$LEASE\", \"attempt\": $ATTEMPT, \"variables\": {\"chargeId\": \"ch-1\"}}"
```

The full contract — every field, status and reason code — is in the
[HTTP worker API reference](/reference/http-worker-api/).

## How it behaves

**Long-polling.** An activation waits (up to `waitMs`, capped by `workflow.workers.http.max-wait`)
until there is a task for one of its topics. A task queued on the node a worker is waiting on is
handed over at once; a task queued on another node is picked up within `poll-interval`. Waiting
workers are served first come, first served, and tasks oldest first across topics. Each node caps
waiting activations (`max-waiting`); past it, a `429` asks the worker to come back in a second.

**Task streams (SSE).** Instead of long-polling, a worker can hold a stream open and be pushed its
tasks — see [Task streams (SSE)](#task-streams-sse) below.

**Leases.** An activated task is the worker's until its lease (`leaseMs`) expires. A worker that
needs longer **heartbeats**, which extends the lease. A lease that expires — the worker crashed,
paused or lost the network — makes the task available again, and another worker gets it
(`delivery` counts the hand-outs).

**Stopping.** A worker that stops while a long-poll is open calls
[`POST /deactivate`](/reference/http-worker-api/#post-deactivate-251) first (2.51). The engine then stops holding
that request, so it cannot lease a new task to it after the worker is gone; without the call, that task waits
for its lease to expire. A task that arrives anyway goes back with
[`POST /tasks/{id}/release`](/reference/http-worker-api/#post-tasksidrelease-251), and another worker gets it at
once. `worker-remote` and the Python SDK do both, `worker-remote` over SSE and gRPC too.

What the console and the API show (2.49):

| Moment | Step status | Worker | Process log |
|---|---|---|---|
| Queued, nobody has it yet | `PENDING` | — | — |
| Activated by `py-1` | `RUNNING` | `py-1` | *Running on worker py-1* |
| `py-1`'s lease expired, not yet taken again | `RUNNING` | `py-1` (the last holder) | — |
| Redelivered to `py-2` | `RUNNING` | `py-2` | *Task redelivered to worker py-2 (delivery 2): …*, then *Running on worker py-2* |
| `py-2` completes | `COMPLETED` | `py-2` (who ran it) | *Task status changed to COMPLETED* |

The activation is reported exactly as a Kafka worker reports that it started — a `RUNNING` status
change carrying the dispatch's `attempt`, through the same path a reply takes — so the engine drops it
for an attempt it has replaced or a step that already ended, and nothing about the step's outcome
depends on it. A lease that expires does **not** take the step back to `PENDING`: the engine does not
watch for the moment a lease runs out (the task simply becomes available again), and `PENDING` and
`RUNNING` are the same to everything that decides — the step's timeout counts from when the step
started, not from the activation, and cancellation and the stalled-step report take both. So the step
stays `RUNNING` with its last holder until another worker takes it (which logs the redelivery and
names the new holder) or the step ends. The *Worker* is the step execution's `workerId` in the
processes API (`GET /workflow/api/processes/{id}/steps`), the MCP tools and the process graph's
hover card (*Running on worker py-1*).

**Idempotency.** Delivery is therefore *at least once*: two workers may run the same task. Make the
work idempotent — key side effects by the task `id`, which stays the same across redeliveries and
retries. The engine protects itself:

- every reply carries the `attempt` it was handed. When a step runs again (a retry after a failure
  or a timeout, a restarted process) it gets a new attempt, and a reply for the old one is refused
  with `409 STALE_ATTEMPT` — it never reaches the process;
- every reply carries the `leaseToken` it was handed (required since 2.55). Within one attempt only the worker that
  holds the lease can answer: one whose lease expired and whose task another worker has taken gets
  `409 LEASE_LOST`, so **a task that takes longer than its lease has to heartbeat**, or ask for a longer `leaseMs`;
- the same reply sent twice is taken once; the second finds the task gone (`404`).

**Upgrading to 2.55.** `worker-remote`, the gRPC worker and the Python SDK send the `leaseToken` since 2.55. An
older one, or a worker of your own that does not send it on `complete` and `fail`, gets `400 INVALID`: upgrade the
workers first (a 2.55 worker works with an older engine), or set `workflow.workers.accept-unbound-replies=true` on
the engine until they are. gRPC workers of any version keep working: their stream says which tasks they hold.

**Cancellation.** When the engine gives up on a task — the step timed out, the process was
cancelled, a saga rolled back, an operator [completed the step by hand or retried from an earlier
step](/guides/operating-running-processes/) — a task nobody holds is dropped, and a held one is flagged: the
worker's next heartbeat answers `{"cancelled": true}`. Stop and report nothing: a reply sent anyway
is refused (`409 CANCELLED`, or `404` once the heartbeat has dropped the task) and never reaches the process.

**Failures.** `fail` with `retryable: true` spends the step's `retries` (with their back-off); with
`retryable: false` the step fails at once and compensation, if any, runs. The `code` and `message`
land on the process's Errors tab.

**Timeouts.** A step `timeout` bounds the task end to end — heartbeats extend the lease, not the
step's deadline.

**forEach.** Each iteration of a [`forEach`](/guides/loops-and-multi-instance/) step is its own task
(its own `id`), so a worker activating with `maxTasks: 10` may get several items of one step at once,
and answers each independently.

The full request/response schemas are also in the engine's
[OpenAPI description](/openapi/eventconductor-api.yaml) (tag `Workers`).

## Task streams (SSE)

Since 2.50 a worker can receive its tasks over **Server-Sent Events** instead of long-polling: one
connection held open, tasks pushed the moment they are leased, no request per wait. Replies — `complete`,
`fail`, `heartbeat`, `inject` — are the same POSTs as ever, so a worker can switch between the two without the
engine caring.

```bash
curl -N "$ENGINE/stream?workerId=sh-1&topics=payments,refunds&maxTasks=4&leaseMs=60000" \
     -H "X-Api-Key: $KEY" -H 'Accept: text/event-stream'
```

```text
event:open
data:{"streamId":"s-7","maxTasks":4,"keepaliveMs":15000}

event:task
id:4f1c…
data:{"id":"4f1c…","processId":"…","stepId":"charge","topic":"payments","variables":{…},"attempt":1,"delivery":1,"leaseToken":"…","deadline":"2026-12-14T10:15:00Z"}

event:ping
data:
```

- **`GET /workflow/api/workers/stream`**, query parameters `workerId`, `topics` (comma-separated or
  repeated), `maxTasks` (default 1, capped by `max-tasks`) and `leaseMs` (as `/activate`). Same credentials as
  every worker endpoint.
  A client of your own must not send a `User-Agent` that starts with `Mozilla/`: the standalone apps refuse a
  browser's request for the stream unless it is provably same-origin (`HEAD` answers `405`). See
  [Security defaults](/guides/security-defaults/#requests-a-browser-sends-for-another-site).
- **`event: task`**'s `data` is exactly one element of `/activate`'s `tasks`: same leasing, `attempt`,
  `leaseToken`, `delivery`, `deadline`, the same `RUNNING` report. A stream is an activation that keeps going —
  it uses the same queue, the same fairness between workers, and while it waits it takes one of the node's
  `max-waiting` slots like a long-poll.
- **Flow control.** A stream never holds more than `maxTasks` tasks leased and unanswered. A task stops
  counting when it is completed, failed, its cancellation heard on a heartbeat, or its lease expires
  (re-leased to someone else). An answer on the node holding the stream frees the slot at once; one that lands
  on another node, or an expired lease, within `sse.verify-interval` (1 s). Set `maxTasks` to the tasks the
  worker can run at once: it is pushed nothing it cannot start.
- **`event: ping`** every `sse.keepalive` (15 s) while nothing else is sent, so proxies and load balancers
  do not cut an idle stream; a client that hears nothing for a few keepalives should reconnect.
- **Disconnects.** When the worker goes away the engine stops leasing to it (noticed at the latest on the
  next ping). Tasks already pushed keep their leases: answered by the worker if it comes back in time, or
  redelivered when the lease expires — at least once, as with long-polling. The engine ends a stream after
  `sse.max-duration` (30 min) so connections rebalance across nodes; reconnect.
- **Refusals** before the stream starts: `400` (no `workerId`/`topics`), `401`, `429` past `sse.max-streams`
  streams on the node (`Retry-After`), `503` while it shuts down. `404`: an engine before 2.50, or
  `workflow.workers.http.sse.enabled=false`.

```properties
# engine — defaults shown; on whenever workflow.workers.http.enabled=true
workflow.workers.http.sse.enabled=true
workflow.workers.http.sse.keepalive=15s
workflow.workers.http.sse.max-streams=100
workflow.workers.http.sse.max-duration=30m
workflow.workers.http.sse.verify-interval=1s
```

Keep `keepalive` below every proxy's idle timeout, and make sure nothing in front of the engine buffers
responses (`X-Accel-Buffering: no`, `proxy_buffering off` in nginx).

With `worker-remote`, `eventconductor.worker.remote.delivery=sse` does all of this: it opens the stream with
`maxTasks` = its free slots, sends `api-key` and every `headers.*` as the long-poll does, runs pushed tasks
through the same dispatcher, heartbeats and replies, reconnects with its usual back-off when the stream breaks,
and at once when the engine rotates it.

## gRPC workers (2.50)

The same queue, leases and keys are also served over **gRPC, both directions on one bidirectional
stream**: the engine pushes tasks as soon as they are leased, and the worker sends completions,
failures, heartbeats, log lines, resources and variable updates back on the same stream. Nothing is
held open per task and no long-poll is re-issued, which suits many small tasks and workers in languages
with good gRPC support. The contract is `worker.proto` (artifact `io.mateu.workflow:worker-grpc-api`,
service `eventconductor.workers.v1.WorkerStream`, rpc `Connect`).

**Engine.** Add `io.mateu.workflow:worker-grpc-server` next to `workflow-engine` and turn it on beside
the HTTP queue it serves:

```properties
workflow.workers.http.enabled=true                 # required: gRPC serves this queue
workflow.workers.http.topics=payments
workflow.workers.http.api-keys.payments-worker=${PAYMENTS_WORKER_KEY}
workflow.workers.grpc.enabled=true
workflow.workers.grpc.port=9095                    # default
workflow.workers.grpc.max-streams=100              # default; past it RESOURCE_EXHAUSTED
# workflow.workers.grpc.tls.enabled=true           # off by default (plaintext: a mesh or a trusted network)
# workflow.workers.grpc.tls.cert-chain=/etc/tls/tls.crt
# workflow.workers.grpc.tls.private-key=/etc/tls/tls.key
```

Also: `max-inbound-message-size` (`16MB`), `permit-keep-alive-time` (`20s`), and `keep-alive-time` and
`keep-alive-timeout` (`10s` each): a connection silent for the first is pinged, and its stream ended when the
answer takes longer than the second, so a worker lost without closing its connection is noticed within 20 seconds.
`keep-alive-time=0` does not ping. A proxy in between answers for the worker: set its own idle timeout. Behind one that drops or refuses pings, an idle
worker reconnects every 10 to 20 seconds, without losing tasks: use `0` there. gRPC needs HTTP/2 end
to end: behind nginx ingress use `backend-protocol: GRPC` (or `GRPCS`) on a host or port of its own, with
stream timeouts above the life of a worker.

**Java worker.** `worker-remote` plus `io.mateu.workflow:worker-grpc-api` on the classpath (import
`io.grpc:grpc-bom:1.86.0` if your build otherwise takes the older grpc-java the Spring Boot BOM manages):

```properties
eventconductor.worker.remote.delivery=grpc         # polling (default) | sse | grpc
eventconductor.worker.remote.grpc.target=engine.example.com:9095
eventconductor.worker.remote.grpc.tls=true         # default false
# eventconductor.worker.remote.grpc.max-message-size=16MB   # default; the engine's max-inbound-message-size
eventconductor.worker.remote.api-key=${PAYMENTS_WORKER_KEY}
```

Handlers, concurrency, lease, heartbeats, shutdown and the delivery guarantees are the polling
worker's; `url` is not needed. A broken stream is reopened with the same back-off.

**The protocol**, for a worker in another language:

- **Credentials**: `x-api-key` call metadata — one of `workflow.workers.http.api-keys` or the engine's
  `workflow.message-api.api-key`, checked on every stream. The application's Spring Security does not
  cover the gRPC port, so it lets nobody in there; only `allow-anonymous=true` without an engine key does.
  Otherwise the stream ends with `UNAUTHENTICATED`.
- **Hello first**: `{worker_id, topics[], max_tasks, lease_ms}`, answered with `Ack{kind: "hello"}`.
- **Flow control**: the engine leases tasks for the stream exactly as `/activate` does (same claim,
  lease, `lease_token`, `attempt`, redelivery and *RUNNING on worker …* report) and never holds more than
  `max_tasks` leased and unanswered (capped by `max-tasks`). A task frees its slot when it is completed
  or failed, when a reply or heartbeat for it is refused as gone, or when its lease runs out without a
  heartbeat. A lease that runs out with nothing heard from the worker since it was given pauses the stream: no
  more tasks until the worker sends any message, or 20 seconds have shown that its connection is alive.
- **Stopping**: `Stopping{}` asks for no more tasks, and the stream stays open for the answers of the ones you are
  running. `Release{task_id, lease_token}` gives back one you will not run, such as one that was on its way. An engine
  that does not know them yet answers `Error{INVALID, kind: "unknown"}`.
- **Calls**: `Complete{task_id, attempt, variables_json}`, `Fail{task_id, attempt, code, message, retryable}`,
  `Heartbeat{task_id, lease_token, extend_ms}`, `Log{task_id, attempt, level, message}`,
  `Resource{task_id, attempt, name, url}`, `Variables{task_id, attempt, variables_json}`. Set a non-zero
  `request_id` on each: the engine echoes it in `Ack`, in `Error{code, message}` (codes as the HTTP
  reasons: `NOT_FOUND`, `STALE_ATTEMPT`, `LEASE_LOST`, `CANCELLED` mean drop the task; `INVALID`;
  `UNAVAILABLE` means send it again) or, for a heartbeat on a cancelled task, in `Cancelled`.
- **Stream end**: nothing is reported for the tasks the worker holds. Their leases expire and they are
  redelivered (at least once, as over HTTP). On shutdown the engine ends every stream with `UNAVAILABLE`.

## Security

Every call needs a credential: an `X-Api-Key` listed in `workflow.workers.http.api-keys` (it opens
the worker API and nothing else), or whatever opens the rest of the engine API — the engine's
`workflow.message-api.api-key`, the application's Spring Security, or
`workflow.message-api.allow-anonymous=true` on an isolated deployment. If Spring Security protects
the application and your workers use worker keys, permit `/workflow/api/workers/**` in the filter
chain so the key reaches the engine.

## Observing it

`eventconductor.workers.http.*` meters count enqueued, activated, redelivered and cancelled tasks and
replies by outcome, and gauge the waiting activations and the queue — see
[Observability](/reference/observability/#workers-over-http). A task waiting in the queue keeps its
step `PENDING`, and an activated one shows it `RUNNING` on its worker; the stalled-step report
(`eventconductor.steps.stalled`) counts both alike, so it still counts steps that have no timeout and
that nobody finishes — including one whose worker vanished and whose task nobody took again.

See also: [Configuration](/reference/configuration/#workers-over-http-workflowworkershttp).
