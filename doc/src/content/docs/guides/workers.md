---
title: Implementing Workers
description: How to implement workers that handle ACTION steps in your workflows.
---

A worker performs the business logic of an `ACTION` step: it is handed the process variables, does its work, and reports the outcome and any output variables back to the engine. Workers are **stateless** — the orchestrator handles retries, timeouts and error tracking.

Workers run embedded in the engine, consume a Kafka topic, or — in Java with `worker-remote`, or in any language — [long-poll the engine over HTTP](/guides/http-workers/). There are two ways to write a Java one. The **recommended** way is to declare a *task contract* and let EventConductor generate the typed interface you implement — you write only the business logic, and the same handler runs unchanged embedded in the engine, over Kafka, or as a remote worker over HTTP. Underneath it sits a **low-level protocol** (`WorkerReply`, `EmbeddedTaskExecutor`) that you can still use directly when you need to; it is documented in full further down.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/CYCEKhOBE7c" title="EventConductor deep dive · Workers I: writing one" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 8 (2:16) · English, with English and Spanish subtitles</p>
</div>

## Generating a worker from a task contract

### 1. Declare the contract

A task contract is a `.task.yaml` file under `src/main/resources/tasks/` (or in your definitions repository, next to the workflows). It is the shape an `ACTION` step commits to when it references the task by id:

```yaml
id: greet
version: 1
group: greetings
topic: sample-greetings
description: Greet a person by name.
input:
  name:
    type: string
    required: true
output:
  message:
    type: string
errors:
  - code: EMPTY_NAME
    description: the name was blank
```

A workflow step uses it with `task: greet` (pinned to the latest version at import) or `task: greet@1`. See [versioning](/reference/versioning/) for how versions and in-flight processes coexist, and [the task contract format](/reference/task-contracts/) for every field.

### 2. Generate the types

Run the `generate-worker-sources` goal of the [workflow-maven-plugin](/reference/maven-plugin/). The simplest projects inherit a parent that wires it for you:

- **`task-module-parent`** — a library you add to any Spring Boot service;
- **`task-service-parent`** — a runnable standalone Kafka service (the `@SpringBootApplication`, Actuator and image build are set up for you).

Either way the generated project is just a `pom` with the parent, coordinates and a few properties:

```xml
<parent>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>task-module-parent</artifactId>
  <version>...</version>
</parent>
<artifactId>greetings-tasks</artifactId>
<properties>
  <ec.group>greetings</ec.group>
  <ec.basePackage>com.example</ec.basePackage>
</properties>
```

For each contract version the generator writes, into `target/generated-sources` (never edited), a `GreetV1Input` and `GreetV1Output` record, a `GreetV1Task` interface, a `TaskFailure` subclass per declared error, and a per-group `@AutoConfiguration` that registers your handler.

### 3. Implement the handler

Implement the generated interface as a Spring bean. That is the entire worker:

```java
@Component
public class GreetHandler implements GreetV1Task {

    @Override
    public GreetV1Output handle(GreetV1Input input, TaskContext context) {
        if (input.name() == null || input.name().isBlank()) {
            throw new GreetV1Task.EmptyName("a name is required");   // a declared business error
        }
        return new GreetV1Output("Hello, " + input.name() + "!");
    }
}
```

Return normally to complete the step; throw a generated `TaskFailure` subclass (one per `errors` entry) to fail it with that business code; any other exception fails it with the exception's text and the engine retries it per the step's `retries` — an `Error` too (a class that does not load, a stack overflow, a failed `assert`): it is reported as a failure like an exception, on every transport, and a `VirtualMachineError` such as `OutOfMemoryError` is rethrown after the task is answered. `TaskContext` gives you the ids, `initiator()` (who the process runs for: subject, roles, scopes and allowed claims, or null; see [Security defaults](/guides/security-defaults/#who-a-process-runs-for-the-initiator)), `isCancelled()`, `progress(...)` and — while the task runs — `log`/`warn`/`error`, `resource(...)` and `variables(...)` (see [Reporting intermediate progress](#reporting-intermediate-progress)).

**Declaring a task obliges you to implement it**: if the handler bean is missing, the application fails to start with a message naming the interface — unless you opt out with `eventconductor.tasks.<id>.enabled=false`.

### 4. Choose the transport

The host decides the transport; the handler does not change:

- add **`worker-embedded`** to run the handler in-process inside an embedded engine;
- add **`worker-kafka`** for a service that talks to the engine over Kafka (the `consumeWorkerEvent` binding, the `upstream`/task topics and cancellation are wired automatically);
- add **`worker-remote`** for a separate service that talks to the engine over HTTP — no broker, nothing but a URL and a worker key (see [Remote worker](#remote-worker-worker-remote) below; [generate one](/guides/new-worker-service/) on Spring Boot, plain Java, Micronaut or Quarkus).

`worker-api`, which the generated code depends on, never puts Spring Cloud Stream on your classpath. The in-repo `modules/sample-worker` is a full Kafka example, `examples/greetings-tasks` is the minimal task module, and `examples/remote-worker` runs one set of handlers both embedded and as a remote worker.

#### Choosing a transport

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/zqTyLljHum4" title="EventConductor deep dive · Workers II: connecting one" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 9 (2:23) · English, with English and Spanish subtitles</p>
</div>

| | Embedded (`worker-embedded`) | Kafka (`worker-kafka`) | Remote over HTTP (`worker-remote`) | WebSocket |
|---|---|---|---|---|
| Where the handler runs | In the engine's JVM | A separate service | A separate service, anywhere that can reach the engine's URL | A separate service |
| What it needs | Nothing | A Kafka cluster shared with the engine | The engine's URL and a worker key (`workflow.workers.http.*` on the engine) | — |
| Who connects to whom | — | Both to the broker | The worker to the engine (outbound HTTPS: works behind NAT, from a laptop, through an ingress) | The worker to the engine |
| Scaling | With the engine | Partitions of the task topic | Add instances; each asks for as many tasks as it has free slots | — |
| Long tasks | The step's `timeout` | Within `max.poll.interval.ms`, or asynchronous | Heartbeats extend the lease while the handler runs | — |
| Cancellation | Engine-side | Over the task topic | On the next heartbeat | — |
| Status | Available | Available | **Available (2.49)**; tasks pushed over SSE (`delivery=sse`) or gRPC (`delivery=grpc`) since 2.50 | **Planned** — see `WORKER-TRANSPORTS-PLAN.md` |

The same `TaskHandler`s, `TaskFailure`s (retryable or not) and `TaskContext` work identically on all three: the
transports share one dispatcher (`TaskDispatcher` in `worker-api`), so a handler that throws is retried per the
step's `retries`, a `TaskFailure` fails it with its code, and a non-retryable one fails the step at once.

#### Remote worker (`worker-remote`)

A Spring Boot application with your task handlers and `worker-remote` serves them to an engine elsewhere over
the engine's [HTTP worker API](/reference/http-worker-api/). On the engine, serve the topics over HTTP and give
the worker a key:

```properties
# the engine
workflow.workers.http.enabled=true
workflow.workers.http.topics=payments
workflow.workers.http.api-keys.payments-worker=${PAYMENTS_WORKER_KEY}
```

In the worker, the dependency and the URL — nothing else changes from an embedded or Kafka worker:

```xml
<dependency>
    <groupId>io.mateu.workflow</groupId>
    <artifactId>worker-remote</artifactId>
    <version>${eventconductor.version}</version>
</dependency>
```

```properties
# the remote worker
spring.main.web-application-type=none
eventconductor.worker.remote.url=https://engine.example.com
eventconductor.worker.remote.api-key=${PAYMENTS_WORKER_KEY}
```

| Property (`eventconductor.worker.remote.`) | Default | |
|---|---|---|
| `url` | — | The engine's root URL. **Setting it (or `grpc.target`) is what turns the remote worker on.** |
| `transport` | `http` | `http`. `sse` is short for `http` + `delivery=sse`, `grpc` for `delivery=grpc`; `websocket` is planned and fails at startup today. |
| `delivery` | `polling` | How tasks arrive (2.50): `polling` long-polls `/activate`; `sse` holds a [task stream](/guides/http-workers/#task-streams-sse) the engine pushes tasks on (engine 2.50+). Replies, heartbeats and failures are the same HTTP calls either way, with the same `api-key` and `headers.*`. Or `grpc`: one bidirectional stream to `grpc.target` (2.50; add `worker-grpc-api`, see [gRPC workers](/guides/http-workers/#grpc-workers-250)). |
| `grpc.target` / `grpc.tls` | — / `false` | The engine's gRPC worker port (`host:port`) and whether to use TLS. With `delivery=grpc`, `url` is not needed. |
| `grpc.max-message-size` | `16MB` | The largest gRPC message the worker takes from the engine, and sends (bytes, or `KB`/`MB`/`GB`). Keep it equal to the engine's `workflow.workers.grpc.max-inbound-message-size`. gRPC's own default (4 MiB) is under what one task may carry (8 MiB of variables). |
| `api-key` | — | The worker credential: one of the engine's `workflow.workers.http.api-keys` (or its `workflow.message-api.api-key`). |
| `api-key-header` | `X-Api-Key` | The header the key travels in. |
| `headers.<name>` | — | Extra headers on every request — a gateway's or proxy's own key in front of the engine, say. |
| `api-path` | `/workflow/api/workers` | Where the worker API is under `url`, for a gateway that remaps it. |
| `topics` | the topics of the `TaskRegistration`s | The step topics to serve; required when no registration declares one. |
| `worker-id` | host name + random suffix | How the engine names this worker on leases and in logs. |
| `concurrency` | `4` | Tasks run at once; the worker only asks for as many as it has free. |
| `wait` | `20s` | How long one long-poll waits (capped by the engine's `max-wait`). Keep it under your proxies' read timeout. |
| `lease` | `60s` | How long a task is the worker's without a heartbeat (capped by `max-lease`). |
| `heartbeat-interval` | a third of `lease` | How often a running task's lease is extended. |
| `backoff-initial` / `backoff-max` | `500ms` / `30s` | Back-off, with jitter, while the engine cannot be reached. |
| `reply-attempts` | `10` | How many times a reply is sent while the engine answers `503` or cannot be reached. |
| `shutdown-grace` | `30s` | How long stopping waits for running tasks. |
| `connect-timeout` / `request-timeout` | `10s` / `30s` | HTTP timeouts, for the whole answer (the long-poll gets `wait` + `request-timeout`). |
| `enabled` | `true` | `false` keeps the configuration but does not start the worker. |

Delivery guarantees (the same for every remote transport; see the
[HTTP worker API](/reference/http-worker-api/#guarantees)):

- **The engine's queue is the source of truth.** A task stays in the engine's durable queue until this
  worker's `complete` or `fail` for the current attempt removes it; being handed out only *leases* it.
- **A lost worker is an expired lease.** If the worker dies, hangs or loses the network, nothing is
  reported: the lease runs out and the engine hands the task to the next worker that asks. Delivery is
  therefore **at least once** — make handlers idempotent, keyed by `TaskContext.taskExecutionId()`
  (stable across redeliveries and retries).
- **Only the holder answers.** A reply names the lease it comes from: one from a worker whose lease expired and
  whose task another worker took is refused (`409 LEASE_LOST`), and so is one for an attempt the engine replaced
  (retry, timeout, restart: `409 STALE_ATTEMPT`). A second reply finds the task gone (`404`). The worker drops
  them without retrying, and the process never sees them.
- **Flow control.** The worker only asks for as many tasks as it has free slots (`concurrency`), so tasks
  never pile up leased behind a busy worker: what it did not ask for stays available to the others.
- **No worker running.** Tasks wait in the queue and their steps stay `PENDING`; nothing fails by itself.
  A step `timeout` still applies end to end (and its `retries`). Watch `eventconductor.workers.http.*`
  (queue size and age, waiting activations) and `eventconductor.steps.stalled` for steps without a timeout.
- **Several workers on one topic** are competing consumers: each task is leased to one worker at a time,
  on any node of the engine. Scale by adding instances.
- **Shutdown never acknowledges unfinished work** (below): a task interrupted past the grace sends nothing,
  not even a failure, and is redelivered when its lease expires.
- **A result that cannot be reported fails the task; it is not delivered again.** An output over the engine's
  [input limits](/reference/configuration/#input-limits) (a value over 1 MiB, more than 500 variables, 8 MiB
  in all) is refused by the engine, which fails the task itself with `WORKER_REPLY_REJECTED` — a final
  failure, since the handler would return the same output again. A worker whose completion is refused for
  what it carries by an older engine, a gateway (`400`, `413`) or the gRPC message limit reports that failure
  itself. A failure reason over 1 MiB is cut to fit.
- **Redelivery is bounded.** A task leased `workflow.workers.http.max-deliveries` times (default `100`)
  without an answer is failed with `TASK_DELIVERY_LIMIT` instead of being handed out again.

How it behaves:

- **Concurrency and leases.** It asks for as many tasks as it has free slots, runs each through the shared
  dispatcher, and extends the lease of every running task every `heartbeat-interval`; `TaskContext.progress(...)`
  extends it at once.
- **Cancellation.** A heartbeat that finds the task cancelled (or its lease lost to another worker) flags it:
  `TaskContext.isCancelled()` turns true and nothing is reported for it.
- **The engine is down.** At startup or later, the worker keeps trying with exponential back-off and logs when it
  loses the engine and when it reaches it again; a reply the engine cannot take (`503`, a network error) is
  retried while the lease is kept alive, and one that never gets through is left to the lease, which expires and
  redelivers the task. Delivery is at least once: make handlers idempotent.
- **Shutdown.** Stopping the application stops asking for tasks (an engine that does not answer holds this up for
  less than 10 seconds, however many tasks it had sent), lets running ones finish for `shutdown-grace`
  (still heartbeating them and sending their replies), then interrupts the rest without reporting anything for
  them — their leases expire and another worker gets them, without spending a retry.
- **Sensitive variables** arrive sealed, as to a Kafka worker: with the engine's keys
  (`workflow.encryption.keys.*`) the worker opens them for the handler and seals its answer.
- **Not carried over HTTP:** the engine's trace context (the handler's span starts a new trace) and variables
  reported *with a failure* (`TaskFailure.reporting(...)`, e.g. `__usage`), which the HTTP `fail` call has no
  field for. Unhandled tasks follow `eventconductor.worker.strict` as elsewhere; with the default (`false`) a task
  of a served topic that no handler resolves is left to its lease and redelivered, so prefer `strict=true` here.

### Move a handler to a remote worker

Both transports build the same `TaskRegistry` from every `TaskRegistration` bean in the application — the ones the
generated auto-configuration declares for your contract handlers and the ones you declare by hand — and dispatch
through the same `TaskDispatcher`. So a handler written against `worker-api` alone (a generated `<Id>V<n>Task`, or a
`TaskHandler` plus its `TaskRegistration` in a configuration of its own) moves from the engine's application to a
worker service as is: copy the class (and its registration, or the contract) into a service with **`worker-kafka`**
instead of `worker-embedded`, and route the step's topic there. The IDE plugins' *Create implementation…* writes
handlers this way. The same holds for a service with **`worker-remote`**, which runs those `TaskHandler`s over
HTTP (long-poll, SSE or gRPC delivery); non-Java workers use their own SDK — [Python](/guides/http-workers/) today.

### What the runtime adds to your application

- **Beans, namespaced and backing off.** Every bean the SDK contributes has an `eventconductor…`
  name — `eventconductorTaskRegistry`, `eventconductorTaskDispatcher`, `eventconductorWorkerReplySink`,
  `eventconductorWorkerCancellations`, `eventconductorCancelledTasks`, `eventconductorTaskTracing`
  (Kafka), and `eventconductorEmbeddedReplySink`, `eventconductorEmbeddedCancellations`,
  `eventconductorEmbeddedTaskExecutor` (embedded) — so your own `taskDispatcher` or `taskRegistry`
  never clashes with them. Each backs off (`@ConditionalOnMissingBean` by type) when you define a
  bean of the same type, e.g. your own `TaskDispatcher`. The Kafka binding function keeps its name,
  `consumeWorkerEvent`.
- **No `ObjectMapper` bean.** Variables are bound with a Jackson mapper private to the SDK
  (JSR-310 enabled, unknown properties ignored). Your application's JSON configuration neither
  affects task binding nor is affected by having the SDK on the classpath.
- **Handler lookup** is by contract reference, with or without version, falling back to the step id
  only for an `ACTION` with no `task:` — see
  [how a worker finds the handler](/reference/task-contracts/#how-a-worker-finds-the-handler).
- **Typing** follows the contract's declared input types, not what a value looks like — a
  `string` attribute holding `12E45` arrives as `"12E45"` — see
  [binding variables](/reference/task-contracts/#binding-variables).
- **Commit semantics (Kafka): at least once.** The handler runs, and its reply is published
  synchronously, on the listener thread; the task's offset is committed after that, before the
  next task starts. A crash before the commit leaves the task to be redelivered — handlers must be
  idempotent —, and at most the one each consumer thread had in hand: those it had finished are not
  repeated (up to 2.60.0, every one finished since the last poll was). The rules worker does the same.
  It costs one round trip to the broker per task, which shows only with tasks of a millisecond or
  so; `eventconductor.worker.consumer.ack-mode=BATCH` goes back to one commit per poll. A reply the broker still refuses after the runtime's
  own retries is rethrown, and the task is redelivered with exponential back-off, without limit,
  until the reply goes out (`eventconductor.worker.consumer.retry.*`, see
  [Consumer redelivery](/reference/configuration/#consumer-redelivery-workflowconsumerretry)). Tasks run one at a time per consumer thread: raise
  `spring.cloud.stream.bindings.consumeWorkerEvent-in-0.consumer.concurrency` (up to the task
  topic's partition count) for parallelism, and keep a handler under the consumer's
  `max.poll.interval.ms` (5 minutes by default) — use an [asynchronous worker](#asynchronous-workers)
  for longer work. A cancellation is honoured mid-task only when it is consumed by another thread,
  so in-flight cancellation also needs a concurrency above one.

## The low-level worker protocol

Everything above is built on the protocol below. Use it directly when you are not generating from a contract, or to understand what the runtime does on your behalf.

## Kafka worker

### Receiving tasks

Subscribe to the `downstream` Kafka topic. The event payload:

```java
record TaskExecutionRequested(
    String taskExecutionId,   // unique ID for this execution
    String processId,          // parent process ID
    String workflowDefinitionId,
    String stepId,
    String taskId,
    List<Variable> variables,  // process variables at this point
    Integer attempt            // which dispatch of the step this is (since 2.28; null from older engines)
) {}
```

The `taskExecutionId` stays the same when a step runs again — a process restarted from the top, a step
retried after a timeout — so `attempt` is what tells one run of it from the next. Echo it back on your
reply (`WorkerReply` does it for you): the engine then drops a late reply from an attempt it has
abandoned instead of taking it for the current one's result. Since 2.55 a reply **without** it is only applied to a
step that was dispatched once: after a retry or a restart the engine could not tell it from a late one, so it is
ignored and logged. If you have workers that do not echo it, `workflow.workers.accept-unbound-replies=true` applies
their replies as before. A reply that names another `processId` than its step's is ignored too.

### Reporting completion

Publish a `TaskStatusChanged` to the `upstream` topic:

```java
record TaskStatusChanged(
    String taskExecutionId,
    TaskStatus status,         // COMPLETED | ERROR | RUNNING
    List<Variable> variables,  // output variables merged into the process
    String processId,          // echoed from the task, routes the reply to the owning pod
    boolean nonRetryable,      // the failure is final: do not spend the step's retries on it
    Integer attempt            // echoed from the task (see above)
) {}
```

### Example (Spring Cloud Stream)

Reply through `WorkerReply`, not through `StreamBridge` directly — see
[Do not drop the reply](#do-not-drop-the-reply) below.

```java
@Component
public class MyWorker {

    @Bean
    public Consumer<TaskExecutionRequested> myWorkerTopic(
            StreamBridge streamBridge) {
        return request -> {
            try {
                String result = doBusinessLogic(request.variables());
                WorkerReply.completed(streamBridge, request,
                    List.of(new Variable("result", result)));
            } catch (Exception e) {
                log.error("Step {} failed", request.stepId(), e);
                WorkerReply.failed(streamBridge, request, List.of(), e.toString());
            }
        };
    }
}
```

### Say why it failed

The four-argument `failed(...)` publishes the reason as a log line on the process, next to the
failure itself. Use it. The three-argument overload reports the status and nothing else, so the
process log reads "Task status changed to ERROR" and whoever is looking at a rolled-back saga has
no idea what went wrong — the reason lives only in the worker's own stdout, and only if the worker
bothered to log it.

Embedded mode never had this problem: the engine catches the exception on the worker's behalf and
records it. In kafka mode the worker is the only one who knows, so it has to say.

The reason is sent **before** the failure, and both are on the retry-or-throw path below — so a
broker that will not take the reason throws before anything has been reported at all, and the task
is simply redelivered. Reporting a failure and then losing its explanation is the outcome worth
avoiding.

### Do not drop the reply

`StreamBridge.send` reports failure by **returning `false`**, and the obvious one-liner throws that
away:

```java
// Wrong, and it is the version everyone writes first.
streamBridge.send("upstream", new TaskStatusChanged(...));
```

When the broker refuses the message the listener still returns normally, the consumer commits the
offset, and the task your worker actually performed is never reported. The engine's step stays in
`PENDING` waiting for an answer that was never published, and if that step declares no timeout it
waits forever. This is not hypothetical: during a ninety-second broker outage on a test cluster,
workers written this way lost 3,352 replies and left 3,356 processes permanently stuck, with no
error logged anywhere. See [Reliability](/guides/reliability/).

`WorkerReply` retries a refused send and then **throws**, which is the point: the offset is not
committed, so Kafka redelivers the task and your worker does it again. **Worker handlers must be
idempotent** — they always had to be, because at-least-once delivery was always the contract.

It rests on one setting — an asynchronous producer returns `true` the moment the record is
buffered, so the refusal `WorkerReply` checks for never arrives:

```yaml
spring:
  cloud:
    stream:
      kafka:
        default:
          producer:
            sync: true      # without it, send() returns true before the broker has seen anything
```

You do not have to declare it. It ships with the `shared` module — the one every worker already
depends on to build a `TaskStatusChanged` — and applies wherever a Kafka producer exists. Set it
yourself only if you want the opposite, and know why: it is contributed at the lowest precedence,
so an explicit value always wins.

## Embedded worker (mode: embedded)

When running in embedded mode, register a single Spring bean of type `EmbeddedTaskExecutor`. All ACTION steps are routed to that bean regardless of the `topic` field in the workflow definition. The bean receives the full `TaskExecutionRequested` — use `request.stepId()` to branch between steps. Each branch calls `updateStepExecution` independently with its own output variables.

The bean also receives the built-in tasks — `http-call@1`, `llm-call@1` and `publish-event@1` (every `PUBLISH_EVENT` step is one). An application with a hand-written `EmbeddedTaskExecutor` must serve `publish-event@1` itself, or its `PUBLISH_EVENT` steps never complete; with `worker-embedded` (or the `io.mateu.workflow:builtin-workers` aggregator) they are served for you, and your own workers are written as [task handlers](#generating-a-worker-from-a-task-contract) instead.

Output variables produced by a step are automatically included in `request.variables()` for all subsequent steps, so later steps can read values written by earlier ones.

**Without such a bean** the application still starts (since the release after 2.48.1; before, it
failed with "required a bean of type 'EmbeddedTaskExecutor'" even when no workflow had a task). The
engine then uses a stand-in that serves nothing: a task it is given stays `PENDING` — as a task on a
topic no worker consumes does in Kafka mode, and as the worker SDK treats a task it has no handler
for — until a worker reports on it or the step's `timeout` fires, and the log names the step, the
workflow and the process and says how to provide a worker. Workflows without tasks run as usual.

```java
import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;   // the command's Variable; request.variables() holds io.mateu.workflow.dtos.Variable
import org.springframework.context.annotation.Bean;

import java.util.List;

@Bean
public EmbeddedTaskExecutor taskExecutor(UpdateStepExecutionUseCase updateStepExecution) {
    return request -> {
        switch (request.stepId()) {
            case "greet" -> {
                String name = request.variables().stream()
                    .filter(v -> "name".equals(v.name()))
                    .map(v -> v.value())
                    .findFirst().orElse("World");
                System.out.println("Hello, " + name + "!");
                updateStepExecution.handle(new UpdateStepExecutionCommand(
                    request.taskExecutionId(),
                    List.of(new Variable("greeting", "Hello, " + name + "!")),
                    "",
                    StepExecutionStatus.COMPLETED
                ));
            }
            case "farewell" -> {
                // variables() includes outputs from previous steps (e.g. greeting)
                String name = request.variables().stream()
                    .filter(v -> "name".equals(v.name()))
                    .map(v -> v.value())
                    .findFirst().orElse("World");
                System.out.println("Goodbye, " + name + "!");
                updateStepExecution.handle(new UpdateStepExecutionCommand(
                    request.taskExecutionId(),
                    List.of(new Variable("farewell", "Goodbye, " + name + "!")),
                    "",
                    StepExecutionStatus.COMPLETED
                ));
            }
            default -> updateStepExecution.handle(new UpdateStepExecutionCommand(
                request.taskExecutionId(),
                List.of(),
                "Unknown step: " + request.stepId(),
                StepExecutionStatus.ERROR
            ));
        }
    };
}
```

A working example with two sequential steps is available in `testbench/workflow-embedded-headless`,
and the smallest complete application — the [Quick Start](/guides/quickstart/)'s, built by CI on every
commit — in `examples/empty-embedded`.

### The thread the worker runs on

By default the engine calls the bean and waits, **on the thread that dispatched the task**. With
`workflow.persistence=jpa` that is `embedded-outbox-relay`, the single thread draining the outbox
and therefore the only one advancing every process in the JVM. A worker that blocks there stops
all of them — and the symptom does not look like a stuck worker: processes created afterwards sit
with every step in `CREATED`, described in the UI as "waiting for its preconditions".

So an embedded worker must not block indefinitely. Two ways out, and they compose:

- Give every outbound call a timeout. A `RestClient` built with `builder.baseUrl(url).build()` has
  none — the connect and read timeouts have to be set on the request factory.
- Set `workflow.embedded.worker-threads` above zero to hand tasks to a pool, or do the handoff
  yourself (see [Asynchronous workers](#asynchronous-workers)). Read
  [the configuration reference](/reference/configuration/#where-an-embedded-worker-runs) first:
  through a pool, a task lost to a crash is recovered by the step's `timeout` rather than by
  redelivery, so give ACTION steps one.

An exception that escapes the bean fails the step — the engine reports the `ERROR` you did not.
Prefer reporting it yourself: a throw carries no output variables and no message of your choosing.

## Reporting intermediate progress

### From a task handler: logs, resources and variables (2.50)

A `TaskHandler` reports through its `TaskContext`, the same way in every transport (`worker-embedded`,
`worker-kafka`, `worker-remote`):

```java
public ChargeOutput handle(ChargeInput in, TaskContext ctx) throws Exception {
    ctx.progress("Charging " + in.amount());          // RUNNING (resets the timeout) + an Info line
    ctx.log("Using gateway " + gateway.name());       // Info line in the step's log
    ctx.warn("Gateway answered in 9 s");              // Warning line (Messages tab)
    ctx.error("Line 7 rejected, skipped");            // Error line (Errors tab) — the task keeps running
    var receipt = gateway.charge(in);
    ctx.resource("Receipt", receipt.url());           // a link in the process's Resources tab
    ctx.variable("chargeStage", "authorised");        // merged into the process now
    ctx.variables(Map.of("progress", 80, "chargeId", receipt.id()));
    return new ChargeOutput(receipt.id());
}
```

| Method | Shows up | Notes |
|---|---|---|
| `log(String)`, `warn(String)`, `error(String)`, `log(MessageType, String)` | The step's log: *Messages* (Info, Warning) or *Errors* (Error) tab, `GET /processes/{id}/logs` | An Error line does not fail the task: throw (or `TaskFailure`) for that. Cut to 8 192 characters; at most 500 per attempt. |
| `progress(String)` | As before (`RUNNING`, timeout reset), plus its message as an Info line | |
| `resource(String name, String url)` | The process's *Resources* tab, `GET /processes/{id}/resources` | Absolute `http`/`https` URLs only; an invalid one is logged by the worker and dropped. At most 50 per attempt. |
| `variables(Map)`, `variable(name, value)` | Merged into the process at once (*Variables* tab, API) | Bound like the task's output (records, maps and lists become JSON text) and sealed like it when sensitive. Not applied for a step with an `output` mapping (the engine logs a warning); kept on the iteration in a forEach. At most 200 updates per attempt. |

Reports are **best effort**: one the engine cannot take — the broker refuses it, the engine answers
`503`, the task was cancelled — is logged by the worker and dropped, and never fails or redelivers the
task. Whatever must not be lost belongs in the task's output. Over HTTP they are the worker API's
[`/log`, `/resources` and `/variables`](/reference/http-worker-api/#reporting-while-the-task-runs-250);
over Kafka a `TaskLogEmitted`, a `TaskResourceCreated` and a `RUNNING` `TaskStatusChanged` carrying the
variables. Upgrade the engine before the workers: an engine older than 2.50 does not know the `Warning`
level and keeps resources nowhere.

### By hand

Workers can report `RUNNING` status to indicate they are still working. This resets the timeout clock and updates the step execution status. A report says what became of a task the engine dispatched — `RUNNING`, `COMPLETED`, `ERROR` (or `TIMEOUT`) — and nothing else: any other status, and any report for a step that has not been dispatched, is ignored with a warning in the engine's log.

```java
// Kafka mode
WorkerReply.running(streamBridge, request);

// Embedded mode
updateStepExecution.handle(new UpdateStepExecutionCommand(
    request.taskExecutionId(),
    List.of(),
    "Processing batch 3 of 10...",
    StepExecutionStatus.RUNNING
));
```

## Injecting steps (DYNAMIC workers)

A worker handling a [`DYNAMIC`](/reference/step-types/) step can do one thing an `ACTION` worker
cannot: return new steps to add to the running process. Reply through `WorkerReply.inject(...)` (or
`injectAndComplete(...)`) with a JSON array of steps in the workflow-definition step schema:

```java
String stepsJson = """
    [
      {"id":"task-a","type":"ACTION","name":"Task A","topic":"work","preconditionStepId":"plan"},
      {"id":"task-b","type":"ACTION","name":"Task B","topic":"work","preconditionStepId":"plan"},
      {"id":"merge","type":"JOIN","name":"Merge","preconditionStepIds":["task-a","task-b"]}
    ]
    """;
WorkerReply.injectAndComplete(streamBridge, request, stepsJson, List.of());
```

Injection is add-only, the worker supplies each step's preconditions (there is no default wiring),
and the engine validates the whole batch and fails the `DYNAMIC` step if it is rejected. See
[Dynamic Workflows](/guides/dynamic-workflows/) for the full picture and the runaway guards.

## Asynchronous workers

For long-running tasks, the worker can return immediately and report completion later. `UpdateStepExecutionUseCase` is a Spring bean available anywhere in the application context:

```java
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;   // not io.mateu.workflow.dtos.Variable
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;

@Component
@RequiredArgsConstructor
public class AsyncWorkerBean {

    private final UpdateStepExecutionUseCase updateStepExecution;

    public void startAsync(TaskExecutionRequested request) {
        CompletableFuture.runAsync(() -> {
            // ... long-running work ...
            updateStepExecution.handle(new UpdateStepExecutionCommand(
                request.taskExecutionId(),
                List.of(new Variable("result", "done")),
                "",
                StepExecutionStatus.COMPLETED
            ));
        });
    }
}
```

## Output variables

Output variables reported by a worker are **merged into the process variables**. They overwrite any existing variable with the same name and are available to all subsequent steps.

```java
// These variables will be accessible in later JEXL precondition expressions
List.of(
    new Variable("approved", "true"),
    new Variable("approvedBy", "manager@example.com")
)
```

## Is this task real?

Every task the engine dispatches carries its **assertion**: a short-lived JWS the engine signs over the task,
on every transport (embedded, Kafka, HTTP, SSE and gRPC — an HTTP or gRPC task is signed again when it is
leased). A worker that checks it knows the task is one the engine sent, for it, unchanged, and for whom.

| Claim | Value |
|---|---|
| `iss` | the engine (`workflow.security.signing.issuer`, else `spring.application.name`) |
| `aud` | the task's topic |
| `sub` | the task execution id |
| `ec_proc`, `ec_step`, `ec_wf`, `ec_att` | process, step, definition, attempt |
| `ec_init` | who the process runs for (the initiator), when it has one |
| `ec_dig` | SHA-256 (base64url) of the canonical JSON of `{id, processId, workflowDefinitionId, stepId, taskId, attempt, variables: [[name, value]…] sorted by name, initiator}`, empty values left out |
| `iat`, `exp`, `jti` | when, until when (`workflow.security.task-assertions.ttl`, `24h`), a unique id |

The Java SDK checks it before the handler runs, for every transport:

```properties
eventconductor.worker.task-assertions.mode=enforce   # off (default) | warn | enforce
eventconductor.worker.task-assertions.jwks-uri=https://engine.example.com/workflow/.well-known/jwks.json
eventconductor.worker.task-assertions.issuer=eventconductor     # optional: the engine's name
eventconductor.worker.task-assertions.audiences=payments        # optional: this worker's topics
```

- `enforce`: a task that is unsigned, signed by another key, expired, for another topic or task, or whose
  variables or initiator differ from what was signed is **not run**: the step fails with
  `[non-retryable] TASK_ASSERTION_INVALID: <reason>`, which the engine does not retry.
- `warn`: it runs, and the worker logs what would have been refused. Turn this on first.
- A task this worker already finished that arrives again with the same assertion (a replayed record) is
  not run again, in both modes.

A remote worker defaults `jwks-uri` to its engine's (`eventconductor.worker.remote.url`); a worker embedded
in the engine verifies with the engine's own keys. Python workers get `Task.assertion` and verify it with
any JOSE library (PyJWT with `cryptography`, `jwt.PyJWKClient`). Rotating the engine's key is described in
[Security defaults › Key rotation](/guides/security-defaults/#kafka-producer-signed-messages): the JWKS
publishes the old and new keys while both may be in flight.

## Calling another service as the user

`ctx.tokenFor(audience, scopes...)` returns an access token for `audience` on behalf of the user the task's
process runs for, by OAuth 2.0 token exchange (RFC 8693):

```java
var token = ctx.tokenFor("orders-api", "orders:read");
orders.get("/orders/" + input.orderId(), headers -> headers.setBearerAuth(token));
```

```properties
# the worker exchanges the engine's initiator token itself (the engine sends it: workflow.security.initiator-tokens.enabled)
eventconductor.worker.token-exchange.mode=direct
eventconductor.worker.token-exchange.token-uri=https://idp.example.com/realms/acme/protocol/openid-connect/token
eventconductor.worker.token-exchange.client-id=billing-worker
eventconductor.worker.token-exchange.client-secret=${BILLING_WORKER_SECRET}
# or: the engine exchanges for you (workflow.security.token-exchange.* on the engine)
# eventconductor.worker.token-exchange.mode=engine
```

It throws `TaskTokens.NoInitiatorException` when the process runs for no user, and
`TokenExchanger.TokenExchangeException` when the identity provider refuses. Tokens are cached in memory until
shortly before they expire and never stored. The identity provider's side is in
[Security defaults › Tokens on behalf of the initiator](/guides/security-defaults/#tokens-on-behalf-of-the-initiator-token-exchange).

### From a remote or non-Java worker

The same works for any worker that talks to the engine over HTTP, so an agent or tool-calling worker can call
other services as the process's user:

- **Java over `worker-remote`**: `ctx.tokenFor(...)` as above. With `mode=engine` the worker calls the engine it
  already talks to (`eventconductor.worker.token-exchange.engine-url` defaults to the remote worker's engine URL,
  `api-key` to its credential).
- **Python**: `task.token_for("orders-api", "orders:read")`. The engine does the exchange, and the call raises
  `NoInitiatorError` (final) when the process runs for no user. For a worker's own direct exchange, read
  `Task.initiator_token`.
- **Any language**: the task you leased carries `assertion` (and `initiator`). Send it back to the engine:

```http
POST /workflow/api/workers/token-exchange
X-Api-Key: <worker credential>
Content-Type: application/json

{"assertion": "<task.assertion>", "audience": "orders-api", "scopes": ["orders:read"]}
```

The answer is `{"accessToken": "...", "expiresIn": 300}`. A refusal is `application/problem+json`, and its `code`
is one of these:

- `NO_INITIATOR` (422): the process runs for no user, so fail the task as final.
- `AUDIENCE_NOT_ALLOWED` (403): `workflow.security.token-exchange.allowed-audiences` does not list the audience.
- `TASK_ASSERTION_INVALID` (401).
- `TOKEN_EXCHANGE_FAILED` (502): the identity provider refused or could not be reached.

The engine needs `workflow.security.token-exchange.*` set, and it must sign tasks
(`workflow.security.task-assertions.enabled`, on by default). Keep tokens in memory only, until shortly before
`expiresIn` runs out.

