# Plan: remote worker transports — one task gateway, several front doors (2.49+)

> Status: **HTTP long-polling IMPLEMENTED** (2.49, `worker-remote`, branch `feat/worker-remote`).
> **SSE IMPLEMENTED** (2.50): shipped simpler than §3.4 — `GET /workflow/api/workers/stream?workerId&topics&maxTasks&leaseMs`
> (no side-channel credits: the engine counts the stream's unanswered tasks against `maxTasks` itself), events
> `open` / `task` / `ping`; client `eventconductor.worker.remote.delivery=sse` (`transport=sse` is an alias). No
> `cancelled` push yet (cancellation still arrives on the heartbeat).
> **WebSocket and gRPC: DESIGN ONLY** — `eventconductor.worker.remote.transport=websocket|grpc` fails at startup
> with a pointer to this file.

## 1. Goal

A Java worker writes its `TaskHandler`s once (worker-api) and picks how it reaches the engine **by
configuration**: embedded (`worker-embedded`), Kafka (`worker-kafka`), or remote over the network
(`worker-remote`). For the remote case, one engine-side **task gateway** — the HTTP worker queue that
exists since 2.30 — gets several **front doors**, each a different wire for the same model:

| Front door | Delivery | Replies | Status |
|---|---|---|---|
| HTTP long-poll | worker pulls (`POST /activate`, held up to `waitMs`) | `POST /tasks/{id}/complete\|fail\|heartbeat` | exists (2.30), Java client 2.49 |
| SSE | engine pushes activations on `text/event-stream` | the same POSTs | planned |
| WebSocket | both ways on one connection | frames on the same socket | planned |
| gRPC | server-streaming activations with credit-based flow control | unary RPCs | planned |

Non-goals: a new queue or lease model (every door is a view of the one that exists); push to workers
the engine dials (webhooks to workers — the worker always connects out, so NAT, laptops and ingresses
keep working); replacing Kafka for high-volume internal workers.

## 2. What exists (findings)

- **The queue.** `HttpTaskQueue` (`InMemoryHttpTaskQueue` for memory, `JdbcHttpTaskQueue` over
  `http_task`, Flyway V50, shared by all nodes) holds one row per task owed a worker: lease holder,
  token, expiry, deliveries, `cancelled`. Claims are `SELECT … FOR UPDATE SKIP LOCKED`; enqueue is an
  upsert by step-execution id (a new attempt replaces the row). `HttpWorkerRouter` decorates the
  `DownstreamEventPublisher` so routed topics (`workflow.workers.http.topics`) land there.
- **The service.** `HttpTaskService` — `claim`, `release`, `complete`, `fail`, `inject`, `heartbeat` —
  turns replies into the same upstream events a Kafka worker sends (`TaskStatusChanged`,
  `TaskLogEmitted`, `StepsInjected`), checking the attempt (`STALE_ATTEMPT`), the lease
  (`LEASE_LOST`) and cancellation (`CANCELLED`). Transport-neutral already.
- **Waiting.** `HttpTaskWaiters` parks activations (`CompletableFuture`), wakes them when a task is
  queued on this node, polls every `poll-interval` for tasks queued elsewhere or leases expired, and
  caps waiters per node (`max-waiting`, 429). `WorkerApiController` is the only door, a
  `DeferredResult` per long-poll; tasks handed to a request that is already over are released.
- **Auth.** `X-Api-Key` from `workflow.workers.http.api-keys` (opens the worker API only) or whatever
  opens the engine API (`EngineApiAccess`: the engine api-key, Spring Security, allow-anonymous).
- **SSE precedent.** `SyncInvocationController` already streams progress as `text/event-stream`
  (`SseEmitter`) under the same `max-waiting`-style admission.
- **Client side (2.49).** `worker-remote`: `RemoteWorker` owns concurrency (slots), heartbeats, reply
  retries, back-off, cancellation (`Cancellations` over lease status) and graceful shutdown, and runs
  every task through worker-api's `TaskDispatcher`. The wire is a small SPI, `RemoteTaskTransport`:

  ```java
  void start(CancellationListener cancellations);             // push doors report cancellations here
  List<RemoteTask> receive(List<String> topics, int max, Duration lease, Duration wait);
  ReplyOutcome complete(RemoteTask task, List<Variable> variables);   // ACCEPTED | GONE
  ReplyOutcome fail(RemoteTask task, String reason);                  // FailureMarkers → retryable flag
  LeaseStatus extend(RemoteTask task, Duration extension);            // ACTIVE | CANCELLED | LOST
  String describe(); void close();
  ```

  `receive(max)` is the **credit**: the worker never holds more tasks than free slots. A pull door
  turns it into one request; a push door into a credit grant on its stream, buffering at most `max`.

## 3. Design

### 3.1 Engine: the remote task gateway

Extract from `WorkerApiController` + `HttpTaskWaiters` a transport-neutral **`RemoteTaskGateway`**
(application layer, no servlet types):

```java
Subscription subscribe(WorkerIdentity who, Set<String> topics, Duration lease, TaskSink sink); // push doors
CompletableFuture<List<HttpTask>> activate(WorkerIdentity who, Set<String> topics, int max,
                                           Duration lease, Duration wait);                     // long-poll
void complete(...); void fail(...); Heartbeat heartbeat(...); void inject(...);               // = HttpTaskService
interface Subscription { void grant(int credits); void close(); }   // close() releases undelivered tasks
interface TaskSink { boolean offer(HttpTask task); void cancelled(String taskId); void closed(Reason r); }
```

- A **subscription** is a standing waiter with a credit counter: `grant(n)` adds credits; while
  credits > 0 the gateway claims tasks for it exactly as an activation would (same claim SQL, same
  lease), decrementing per task. `offer` returning false (the connection is gone) releases the task
  at once. The existing waiter wake-up (local enqueue → signal; `poll-interval` for other nodes)
  drives subscriptions too, so a push door has the long-poll's latency profile, not better — a
  `LISTEN/NOTIFY` wake-up (as the sync-invocation path does on PostgreSQL) is a follow-up that helps
  every door.
- **Cancellation push.** When `HttpWorkerRouter` flags a leased task cancelled, the gateway tells the
  holding subscription (`TaskSink.cancelled`) if it is on this node; otherwise the worker learns on its
  next heartbeat, as today. Push is an optimisation, never the only path: heartbeats stay mandatory.
- **Admission.** Subscriptions count against `max-waiting` like activations, plus a per-door
  `max-connections` (default 200). A refused subscription is a 429 / `RESOURCE_EXHAUSTED` with retry-after.
- `WorkerApiController` becomes the long-poll door over the gateway; behaviour unchanged (its
  MVC and over-the-wire tests are the regression net).

### 3.2 Delivery guarantees — a requirement on every transport

These hold for long-poll today and are **acceptance criteria** for SSE, WebSocket and gRPC: a door that
cannot meet one of them does not ship.

1. **The durable queue is the source of truth.** A task exists in `http_task` (memory: the in-heap queue)
   from the moment the step is dispatched until a worker's reply removes it. No door keeps its own copy:
   a push door pushes a task the gateway has **already leased** to that connection (same claim, same
   `lease_until`, same `lease_token`), exactly as `/activate` returns one.
2. **Only a reply removes a task.** `complete`/`fail` for the current attempt deletes the row (the
   engine turns it into the step's outcome); delivering, acknowledging a frame, a TCP ACK or an HTTP/2
   window update mean nothing. Heartbeats only move `lease_until`.
3. **A dropped connection is a lease expiry.** If the stream (or the worker) dies, nothing is reported:
   the lease runs out and the task is redelivered (`delivery` + 1, same `attempt`) to whichever worker
   asks next. The gateway may release tasks it *knows* it never got onto the wire (a failed `offer`),
   which only shortens the wait; it never completes or fails anything on a worker's behalf.
4. **At least once, idempotent by task id.** Because of 3, a task can run twice (a worker paused past its
   lease and then finished). Handlers key side effects by the task `id` (the step-execution id, stable
   across redeliveries and retries). The engine protects the process: **the first reply of an attempt
   wins** — a second one finds the task gone (`404 NOT_FOUND`); a reply for an attempt the engine has
   replaced (retry, timeout, restart) is refused (`409 STALE_ATTEMPT`); for a cancelled task
   `409 CANCELLED`; a heartbeat after the task was re-leased `409 LEASE_LOST`. Every door maps these to
   the same outcomes (`GONE`, `LOST`, `CANCELLED`) and the worker drops the task without retrying.
5. **Credit-based flow control.** A worker holds at most the tasks it granted credits for — its free slots.
   A door never pushes beyond the credit, so leased tasks do not pile up behind a slow worker where no
   other worker can take them; whatever is not leased stays in the queue for everybody.
6. **Graceful shutdown never acknowledges unfinished work.** A stopping worker stops granting credits,
   lets running tasks finish within its grace and replies for those; a task interrupted past the grace
   sends **nothing** (not even a failure, which would spend one of the step's retries) and is left to its
   lease, exactly like a crash. (`worker-remote` 2.49 implements this for HTTP.)

**No worker connected.** Nothing is lost and nothing fails by itself: the task waits in the queue and its
step stays `PENDING`. The step's `timeout`, if it has one, still runs end to end and fails (and retries)
the step as with any transport — a queued task does not stop the clock. Visible in
`eventconductor.workers.http.*` (queue size and age, waiting activations/subscriptions, enqueued vs.
activated) and, for steps without a timeout, in the stalled-step report `eventconductor.steps.stalled`.
When a worker connects, it gets the oldest tasks first.

**Several workers on one topic.** They are competing consumers on the same queue, over any mix of doors:
each task is leased to **one** worker at a time (`FOR UPDATE SKIP LOCKED`; no duplicate leases across
nodes), so work is spread by who asks (or has credit) first. Scale out by adding worker instances; each
asks only for its free slots, so a busy worker does not starve an idle one. Redelivery after a lease
expiry may go to a different worker — another reason for idempotency (4).

### 3.3 Shared semantics (every door)

- **One lease model.** A task is leased on delivery for the requested lease (capped by `max-lease`);
  heartbeats extend it; expiry redelivers it (`delivery` + 1, same `attempt`). Replies carry the
  attempt; the first reply of an attempt wins; `404`/`409` mean "drop it" on every wire.
- **No ordering promise** beyond today's: oldest first across the subscribed topics, by priority
  (`TaskExecutionRequested.priority`), first come first served among waiters. A stream does not make
  delivery ordered per process; a worker that needs that must not run tasks concurrently.
- **At least once.** A push that dies mid-frame is a task leased to nobody listening: the lease
  expires and it is redelivered. The gateway releases what it knows it could not deliver.
- **Flow control = credits.** No door pushes more than the worker granted; the Java client grants
  exactly its free slots (the `receive(max)` contract). A door never buffers tasks engine-side for a
  worker beyond its credits — buffered tasks would be leased and invisible to other workers.
- **Cancellation**: `cancelled` pushed when possible, always reported on heartbeat; the client flags
  the task (`TaskContext.isCancelled()`) and sends nothing.
- **Shutdown** (see 3.2, point 6): the client stops granting, lets running tasks finish (`shutdown-grace`), and closes
  the subscription — which releases any task delivered but not started. (Long-poll today: nothing is
  delivered unstarted, because the client only asks for free slots; tasks still running after the
  grace are left to their leases. An explicit `POST /tasks/{id}/release` would hand them back at once —
  small, backward compatible, see rollout step 6.)

### 3.4 SSE

```
POST /workflow/api/workers/stream          Accept: text/event-stream
     {workerId, topics[], leaseMs, credits}
←    event: task       data: {ActivatedTask JSON, as /activate returns}
←    event: cancelled  data: {"id": "…"}
←    : keep-alive      (comment every 15 s)
POST /workflow/api/workers/stream/{streamId}/credits   {credits: n}
POST /workflow/api/workers/tasks/{id}/complete|fail|heartbeat|inject        (unchanged)
```

- The first event is `event: open data: {"streamId": "…"}`; credits are granted on a side POST
  (SSE is one-way). `POST` rather than `GET` for the stream so the topics travel in a body and the key
  never in a URL (proxies log URLs).
- Replies are the existing endpoints: a worker can move between long-poll and SSE without the engine
  caring. The stream can be closed by either side; the engine closes it at `max-stream-age` (default
  1 h) so connections rebalance across nodes, and the client reconnects (with its back-off).
- Servlet: `SseEmitter` with a timeout of `max-stream-age`; one thread is not held per stream.

### 3.5 WebSocket

```
GET /workflow/api/workers/ws   (Upgrade: websocket; X-Api-Key on the handshake)
→ {"type":"subscribe","workerId":"…","topics":[…],"leaseMs":60000,"credits":4}
← {"type":"task", …ActivatedTask}         ← {"type":"cancelled","id":"…"}
→ {"type":"credits","n":1}
→ {"type":"complete","id":"…","attempt":1,"variables":{…},"ref":"r-17"}
→ {"type":"fail","id":"…","attempt":1,"code":"…","message":"…","retryable":true,"ref":"r-18"}
→ {"type":"heartbeat","id":"…","leaseToken":"…","extendMs":60000,"ref":"r-19"}
← {"type":"ack","ref":"r-17","status":204}        ← {"type":"ack","ref":"r-19","status":200,"cancelled":false}
← {"type":"error","ref":"r-18","status":409,"reason":"STALE_ATTEMPT"}
```

- Same JSON shapes as the HTTP API, with a `ref` for correlation and the HTTP status/reason codes in
  acks, so the client's outcome mapping is shared. Ping/pong every 20 s; idle timeout 60 s.
- Spring WebSocket (servlet, `spring-websocket`, optional dependency of the engine) — only loaded
  when the door is enabled. One socket multiplexes all of a worker's traffic: fewer connections
  than long-poll + POSTs, at the cost of sticky connections (rebalance by `max-stream-age`).

### 3.6 gRPC

```proto
syntax = "proto3";
package eventconductor.workers.v1;

service TaskGateway {
  // Server-streaming activations. The client grants credits on the request stream; the server sends at
  // most that many tasks (and cancellations, which cost no credit).
  rpc Subscribe(stream SubscribeRequest) returns (stream SubscribeResponse);
  rpc Complete(CompleteRequest) returns (ReplyAck);
  rpc Fail(FailRequest) returns (ReplyAck);
  rpc Heartbeat(HeartbeatRequest) returns (HeartbeatResponse);
  rpc Inject(InjectRequest) returns (ReplyAck);
}

message SubscribeRequest {
  oneof kind {
    Open open = 1;          // first message
    uint32 credits = 2;     // later: more credits
  }
  message Open { string worker_id = 1; repeated string topics = 2; uint64 lease_ms = 3; uint32 credits = 4; }
}
message SubscribeResponse {
  oneof kind { Task task = 1; string cancelled_task_id = 2; }
}
message Task {
  string id = 1; string process_id = 2; string workflow_definition_id = 3; string step_id = 4;
  string task_id = 5; string topic = 6; map<string, string> variables = 7; optional int32 attempt = 8;
  int32 delivery = 9; string lease_token = 10; string deadline = 11;          // RFC 3339
  map<string, string> trace_context = 12;                                       // traceparent, tracestate, baggage
}
message CompleteRequest { string id = 1; optional int32 attempt = 2; map<string, string> variables = 3; }
message FailRequest { string id = 1; optional int32 attempt = 2; string code = 3; string message = 4;
                      bool retryable = 5; map<string, string> variables = 6; }
message HeartbeatRequest { string id = 1; string lease_token = 2; uint64 extend_ms = 3; }
message HeartbeatResponse { bool cancelled = 1; string deadline = 2; }
message InjectRequest { string id = 1; optional int32 attempt = 2; string steps_json = 3; }
message ReplyAck {}
```

- Status mapping: `NOT_FOUND` (404), `FAILED_PRECONDITION` with `reason` in error details
  (`STALE_ATTEMPT`, `LEASE_LOST`, `CANCELLED` — 409), `RESOURCE_EXHAUSTED` (429), `UNAVAILABLE`
  (503), `UNAUTHENTICATED` (401). The client's `ReplyOutcome`/`LeaseStatus` mapping is the same table.
- Variables stay `map<string,string>` — the engine's representation — so nothing is lost or retyped.
- Credit-based flow control is explicit (gRPC/HTTP2 window flow control protects bytes, not leases).
- Server: grpc-java on its own port (`workflow.workers.grpc.port`, default off), Netty shaded, an
  optional dependency loaded only when enabled. Not in the servlet container.
- The proto doubles as the contract for non-JVM SDKs (Go, Python via grpcio), which get streaming
  for free.

### 3.7 Authentication, per door

- **Same credentials everywhere.** The worker API keys (`workflow.workers.http.api-keys`, plain or
  `{sha256}`) or what opens the engine API. HTTP/SSE: `X-Api-Key` header (configurable name client
  side, for gateways). WebSocket: the key on the **handshake** request header, never as a query
  parameter; browsers are not a target, so no cookie/ticket scheme. gRPC: `x-api-key` call metadata,
  checked by a `ServerInterceptor` on every call, `Subscribe` included.
- **Topic scoping (new, all doors).** Today a worker key opens every routed topic. Add optional
  `workflow.workers.http.key-topics.<key-name>=reservas-ana,...` (glob): activate/subscribe for other
  topics is 403, replies for tasks of other topics 404. Backward compatible (absent = all topics).
  Multi-tenant setups, which today must put a facade of their own in front of the worker API to keep
  tenants to their topics, can then expose it directly.
- **mTLS option.** For HTTP/SSE/WebSocket, terminated at the ingress or service mesh, with the client
  identity forwarded (`X-Forwarded-Client-Cert`) and optionally mapped to a key name. For gRPC, either
  the mesh, or the server's own TLS with `client-auth=require` and a trust store
  (`workflow.workers.grpc.tls.*`); with server TLS but no client certificates, the API key is still
  required. The gRPC door refuses to start in plaintext unless `workflow.workers.grpc.plaintext=true` is
  set explicitly (for a mesh that already does mTLS), and it is never on by default.
- Client side, `worker-remote` gets `eventconductor.worker.remote.tls.*` (trust store, key store) for
  every door; HTTP uses the JDK client's `SSLContext`.

### 3.8 Ingress and HTTP/2

- **Long-poll**: proxies' read timeout must exceed `wait` (the client default is 20 s; nginx
  ingress's default `proxy-read-timeout` is 60 s). Already documented.
- **SSE**: disable proxy buffering (`X-Accel-Buffering: no` from the engine, `proxy-buffering off` on
  nginx), read timeout above the keep-alive interval, and `max-stream-age` below the ingress's hard
  limit. Works over HTTP/1.1; over HTTP/2 many streams share one connection.
- **WebSocket**: the ingress must allow Upgrade (nginx ingress does; set `proxy-read-timeout` above
  the ping interval). Sticky by nature; rebalanced by `max-stream-age`.
- **gRPC**: needs end-to-end HTTP/2 — nginx ingress `backend-protocol: GRPC` (TLS: `GRPCS`), a
  dedicated host or port, and the ingress's stream timeouts raised for `Subscribe`. Plain HTTP/1.1
  proxies (many corporate ones) break it; long-poll remains the fallback everywhere.

### 3.9 Client: transport selection in worker-remote

- `eventconductor.worker.remote.transport=http|sse|websocket|grpc` picks the `RemoteTaskTransport`;
  `RemoteWorker` is unchanged. URL stays the engine root (gRPC: `grpc-url`, e.g. `dns:///engine:9443`).
- Push transports implement `receive(max)` over a local buffer: on first call they open the stream and
  grant `max`; later calls grant the difference between `max` and what is buffered, then block up to
  `wait` for a task. `start(listener)` receives pushed cancellations. Disconnects surface as
  `RemoteTransportException(retryable)` so the worker's back-off and "lost/reached the engine" logging
  apply unchanged; tasks buffered when a stream drops are discarded (their leases expire — or the
  engine releases them on disconnect).
- Optional `transport=auto`: try gRPC → WebSocket → SSE → HTTP on startup and stay with the first that
  works (logged). Off by default: explicit is easier to operate.
- New transports are separate artifacts (`worker-remote-grpc` with the stubs; SSE and WebSocket on the
  JDK `HttpClient`/`WebSocket` inside `worker-remote`), so a plain HTTP worker carries no gRPC.

## 4. Rollout

1. **2.49 (done):** `worker-remote` with the HTTP long-poll transport and the SPI; docs; example; this plan.
2. Engine: extract `RemoteTaskGateway` behind `WorkerApiController`; no behaviour change (existing
   MVC, over-the-wire and queue contract tests must pass untouched).
3. Engine: subscriptions with credits and cancellation push in the gateway; topic-scoped keys.
4. SSE door (smallest step: replies are the existing POSTs) + `transport=sse` client.
5. WebSocket door + client.
6. `POST /tasks/{id}/release` (hand a task back at once on shutdown), and an optional `variables` on
   `fail` (so `TaskFailure.reporting(...)`, e.g. `__usage`, reaches the engine over HTTP as it does
   over Kafka) — both small and backward compatible; the long-poll client uses them when present.
7. gRPC door (`workflow.workers.grpc.*`, off by default, TLS required unless explicitly plaintext) +
   `worker-remote-grpc`.
8. Trace context on every door (`traceparent` in the activation), so a remote handler joins the
   engine's trace as a Kafka one does.

Each step ships on its own, behind its own property, defaulting off.

## 5. Tests

- **Gateway contract test** (like `HttpTaskQueueContract`), run against memory and JDBC: credits never
  exceeded; a closed subscription releases undelivered tasks; a failed `offer` releases at once;
  cancellation reaches the holder; leases, attempts and redelivery identical to activations.
- **Per door**: MVC/WebTestClient tests for statuses and shapes; an over-the-wire e2e per door in
  `workflow-e2e` (as `HttpWorkerOverTheWireE2eTest` / `RemoteWorkerE2eTest`): complete, retryable
  failure + retry, non-retryable failure, cancellation mid-task, lease loss, engine restart mid-stream,
  401 without a key, 403 for a topic the key does not open.
- **Client**: each `RemoteTaskTransport` against a fake door (JDK `HttpServer` / in-process gRPC server):
  outcome mapping, credits, reconnect with back-off, buffered tasks dropped on disconnect;
  `RemoteWorkerTest` stays transport-agnostic (fake transport).
- **Ingress smoke** (manual, per release while doors are new): long-poll, SSE and gRPC through the
  nginx ingress of the test cluster with the documented annotations.
- **Load**: `workflow-benchmark` scenario with 50 remote workers × 4 slots per door; compare latency and
  connections against long-poll.
