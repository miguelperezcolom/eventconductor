# Chapter 26 (deep dive 9, Workers II — connecting one) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| The handler is worker-api code; nothing in it says how the task arrives | `examples/video-series/door-tasks/.../DoorTasks.java` (filmed); `guides/workers.md` §Choose the transport ("The host decides the transport; the handler does not change") |
| `programmedBy` is the hosting process's `spring.application.name` | `DoorTasks.java`; filmed: `video-series` (embedded), `door-worker` (remote) |
| Embedded: worker-embedded runs the handler in the engine's JVM, nothing to deploy, scales with the engine | `guides/workers.md` §Choosing a transport (table rows "Where the handler runs", "What it needs", "Scaling"); the series app has `builtin-workers` (which brings worker-embedded, `guides/architecture.md` §Built-in workers) |
| `workflow.workers.http.enabled` + `topics=doors` queue that topic's tasks for HTTP workers, before the embedded publisher sees them; every other topic unchanged | `HttpWorkerRouter` javadoc ("Takes the tasks of the HTTP-served topics before the mode's own publisher … the embedded and Kafka workers keep serving the rest"); `HttpWorkersProperties.topics`; filmed: DOOR-2 `text-the-guest` served by the engine |
| A worker key (`workflow.workers.http.api-keys.<name>`) grants the worker API and nothing else | `HttpWorkersProperties.apiKeys` javadoc ("They grant the worker API (/workflow/api/workers/**) and nothing else") |
| No worker running: the task waits in the queue, the step stays PENDING, nothing fails | `guides/workers.md` §Delivery guarantees ("No worker running. Tasks wait in the queue and their steps stay `PENDING`; nothing fails by itself"); filmed (DOOR-2 `activate-door-card` PENDING) |
| door-worker: worker-remote, the same source folder (compiler plugin `../door-tasks/src/main/java`), no engine; `eventconductor.worker.remote.url` / `api-key` | `examples/video-series/door-worker/pom.xml`, `application.properties`; `guides/workers.md` §Remote worker ("Setting it … is what turns the remote worker on") |
| The remote worker only calls out (outbound), so the engine needs no way in | `guides/workers.md` table ("The worker to the engine (outbound HTTPS: works behind NAT…)") |
| `eventconductor.worker.task-assertions.mode=enforce`: only tasks the engine signed, for its topic, unchanged; a remote worker's JWKS defaults to its engine's | `guides/workers.md` §Is this task real?; `workflow.security.task-assertions.enabled` default true (`SecurityContextConfiguration`, `reference/configuration.md`); filmed: DOOR-2 completed with enforce on |
| The log lines filmed: "EventConductor remote worker 'door-worker-1' started: topics [doors] via HTTP long-polling …" | `RemoteWorker.java` l. 146; worker-id set in `application.properties` |
| Kafka: a separate service, both to a shared broker, scales with the task topic's partitions | `guides/workers.md` table |
| HTTP long-poll: add instances to scale (competing consumers) | `guides/workers.md` table and §Delivery guarantees ("Several workers on one topic are competing consumers") |
| SSE: `delivery=sse` (or `transport=sse`) — a task stream the engine pushes tasks on; gRPC: `delivery=grpc`, one bidirectional stream (worker-grpc-api; engine worker-grpc-server) | `guides/workers.md` remote properties table; `guides/http-workers.md` §gRPC workers (2.50); `SseTaskTransport.java`, `WorkerStreamController.java` |
| Python workers: the HTTP worker API, standard library only, no JVM | `sdks/python/eventconductor-worker/README.md` |
| Built-in workers for HTTP_CALL, LLM_CALL, PUBLISH_EVENT: embedded in the app's process; in Kafka mode in the orchestrator image (topics http-calls, llm-calls, event-publications) | `guides/architecture.md` §Built-in workers |
| Task assertion: a JWS per task, `aud` the topic, `sub` the task execution id, `ec_dig` over variables and initiator | `guides/workers.md` §Is this task real? (claims table) |
| `ctx.tokenFor(audience, scopes…)`: RFC 8693 token exchange on behalf of the process's user; `eventconductor.worker.token-exchange.mode=direct` or `engine` | `TaskContext.tokenFor` (worker-api l. 117); `WorkerProperties.taskTokens` (`direct`, `engine`); `guides/workers.md` §Calling another service as the user |

Not claimed: WebSocket workers (planned; `transport=websocket` fails at startup). The "second engine" is the same series app started with
the remote-doors profile — said on screen and in the description.

Doc nit seen (not fixed here): `guides/workers.md`'s transport table still lists "SSE / WebSocket **planned**" in its last column, while the
remote-worker properties table (same page) documents `delivery=sse` as available since 2.50; and §Move a handler says HTTP workers "do not
run Java `TaskHandler`s", which worker-remote now does.
