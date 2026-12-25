# Implementing workers

A worker does the work of an `ACTION` step and reports back: complete (with output variables), fail (retryable
or final), or progress. Workers are stateless and **idempotent** (delivery is at-least-once). The engine owns
retries, timeouts and compensation. Canonical: `doc/src/content/docs/guides/workers.md`,
`guides/http-workers.md`, `reference/task-contracts.md`, `reference/http-worker-api.md`.

**The recommended path (2.49): a `TaskHandler` per step, registered with a `TaskRegistration` bean, in a module
that depends on `worker-api` only.** The same classes are then hosted, unchanged, by `worker-embedded` (in the
engine's JVM), `worker-kafka` (a service over Kafka) or `worker-remote` (a service over HTTP).

## 1. A task handler

```java
package com.example.tasks;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import org.springframework.stereotype.Component;

@Component
public class SendGreeting implements TaskHandler<SendGreeting.In, SendGreeting.Out> {

    public record In(String name, String greeting) {}   // bound from the process variables by name
    public record Out(String sentAt) {}                  // merged back into the process

    @Override
    public Out handle(In in, TaskContext ctx) {
        if (in.name() == null) {
            throw new TaskFailure("NO_NAME", "who should I greet?", false);   // business failure, final
        }
        // idempotency key: ctx.taskExecutionId() is stable across redeliveries and retries
        // who the process runs for: ctx.initiator() (subject, roles, scopes, allowed claims), null when none
        // the task is the engine's: eventconductor.worker.task-assertions.mode=enforce checks its signed assertion first
        // as the user, from any worker: ctx.tokenFor("orders-api") / Python task.token_for(...) / POST /workflow/api/workers/token-exchange {assertion,audience,scopes}
        return new Out(java.time.Instant.now().toString());
    }
}
```

```java
package com.example.tasks;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class Tasks {

    // "send" = the ACTION step's id (or its `task:` contract id); 1 = version; null topic = any.
    @Bean
    TaskRegistration<SendGreeting.In, SendGreeting.Out> send(SendGreeting handler) {
        return new TaskRegistration<>("send", 1, null, SendGreeting.In.class, SendGreeting.Out.class, handler);
    }

    // A method reference works too: one class can serve a step and its compensation.
    @Bean
    TaskRegistration<Ledger.In, Ledger.Out> record(Ledger ledger) {
        return new TaskRegistration<>("record", 1, null, Ledger.In.class, Ledger.Out.class, ledger::record);
    }

    @Bean
    TaskRegistration<Ledger.In, Ledger.Out> unrecord(Ledger ledger) {
        return new TaskRegistration<>("unrecord", 1, null, Ledger.In.class, Ledger.Out.class, ledger::unrecord);
    }
}
```

```java
package com.example.tasks;

import io.mateu.workflow.worker.api.TaskContext;
import org.springframework.stereotype.Component;

@Component
public class Ledger {
    public record In(String name) {}
    public record Out(Integer count) {}

    private final java.util.List<String> names = new java.util.concurrent.CopyOnWriteArrayList<>();

    public Out record(In in, TaskContext ctx)   { names.add(in.name());    return new Out(names.size()); }
    public Out unrecord(In in, TaskContext ctx) { names.remove(in.name()); return new Out(names.size()); }
}
```

- **How a step finds its handler**: by the step's `task:` (`send` any version, `send@2` exactly), else by the
  **step id**. `TaskRegistration(id, version, topic, inputType, outputType, handler)`; `topic` may be `null`
  (worker-remote then needs `eventconductor.worker.remote.topics`).
- **Input** records are bound from the process variables by component name (or from the step's `input:` mapping
  when it has one); unknown variables are ignored, missing ones are `null` — use wrapper types (`Integer`, not `int`).
- **Output** record components become process variables (or go through the step's `output:` mapping).
- **Return** = completed. **`TaskFailure(code, reason, retryable)`** = business failure (`retryable=false` fails the
  step at once, no retries). **Any other exception** = retryable failure (spends the step's `retries`, then
  compensation). `TaskContext`: `taskExecutionId()`, `processId()`, `stepId()`, `isCancelled()`, `progress(msg)`.
- **No handler for a task**: logged (`No task handler registered for task '…'`) and the step waits;
  `eventconductor.worker.strict=true` fails it instead. A `USER_TASK` dispatches `complete-form` — that warning is
  expected when no forms-engine runs (see [api.md](api.md#user-tasks-without-forms-engine)).

## 2. Tasks in their own module

```
tasks/      worker-api + spring-context      handlers, records, the @Configuration with TaskRegistrations; plain JUnit tests
app/        workflow-engine + worker-embedded + tasks      the engine, definitions, controllers, @EventConductorTest
worker/     worker-remote + spring-boot-starter + tasks     optional: the same handlers in another process
```

- `tasks` never depends on the engine or a transport: test handlers with plain JUnit
  (`new SendGreeting().handle(new SendGreeting.In("Ana", "Hi"), null)`).
- The host picks them up with `@Import(Tasks.class)` (or a component scan of the package) — the app's
  `@WorkflowEmbeddedApplication` only scans its own package and `io.mateu.workflow`.
- poms for the three modules: the `eventconductor-scaffold` skill, `reference/multi-module.md`.

## 3. Transports

| | Embedded (`worker-embedded`) | Kafka (`worker-kafka`) | Remote over HTTP (`worker-remote`) | `HTTP_CALL` step | SSE / WebSocket / gRPC |
|---|---|---|---|---|---|
| handler runs | in the engine's JVM | a separate service | a separate service, anywhere that reaches the engine URL | no handler: the engine calls your REST API | — |
| needs | nothing | a Kafka cluster | engine URL + worker key (`workflow.workers.http.*` on the engine) | `worker-http`/`builtin-workers` (embedded) | — |
| who connects | — | both to the broker | worker → engine (outbound; NAT, laptop, ingress OK) | engine → API | worker → engine |
| scaling | with the engine | topic partitions | add instances (each asks for its free slots) | — | — |
| long tasks | step `timeout` | `max.poll.interval.ms` or async reply | heartbeats extend the lease | step `timeout` | — |
| status | available | available | **available in 2.49** | available | **planned** (`WORKER-TRANSPORTS-PLAN.md`) |

Any language: Python SDK (`sdks/python`) over the same HTTP worker API as `worker-remote`.

### Delivery guarantees (HTTP / remote; Kafka is equivalent)

- **The engine's queue is the source of truth**: a task stays queued (durable with jpa) until a `complete`/`fail`
  for its current attempt; handing it out only **leases** it. Running tasks are **heartbeated**.
- **A lost worker is an expired lease** → redelivered to the next worker: **at-least-once**, so handlers are
  **idempotent by `taskExecutionId`**.
- **First reply wins**: a duplicate reply gets 404, a reply for a replaced attempt 409 — both dropped.
- **No worker running → the task waits** in the queue (step `PENDING`); nothing fails by itself. The step `timeout`
  still applies end to end.
- **Several workers on one topic = competing consumers**: each task leased to one at a time. Flow control: a worker
  only asks for as many tasks as it has free slots.
- Shutdown never acknowledges unfinished work (interrupted past `shutdown-grace` → nothing sent → redelivered).
- Status while waiting: a queued task's step is `PENDING`; once a worker leases it, `RUNNING` with the step
  execution's `workerId` and *Running on worker …* in the process log (an expired lease keeps the last holder until
  the task is taken again). Timeouts treat `PENDING` and `RUNNING` alike.

## 4. Hosting the handlers

### Embedded — `worker-embedded`

Add `io.mateu.workflow:worker-embedded` next to `workflow-engine`; every `TaskRegistration` bean in the context is
served in-process. It also serves `PUBLISH_EVENT`; add `builtin-workers` (`<type>pom</type>`) for `HTTP_CALL` /
`LLM_CALL` too. In embedded mode the step `topic` does not matter — unless the engine routes that topic to HTTP
workers (below).

### Remote over HTTP — `worker-remote` (2.49)

Engine side (any mode; embedded included — those topics then leave the in-process worker):
```properties
workflow.workers.http.enabled=true
workflow.workers.http.topics=greetings
workflow.workers.http.api-keys.greetings-worker=${GREETINGS_WORKER_KEY:dev-worker-key}
```
Worker side: a Spring Boot app with `io.mateu.workflow:worker-remote`, `spring-boot-starter` and the tasks module
(no engine, no web server):
```properties
spring.main.web-application-type=none
eventconductor.worker.remote.url=${ENGINE_URL:http://localhost:8080}
eventconductor.worker.remote.api-key=${GREETINGS_WORKER_KEY:dev-worker-key}
eventconductor.worker.remote.topics=greetings
eventconductor.worker.remote.concurrency=4
```
`url` turns it on. Others (`eventconductor.worker.remote.`): `topics` (default: the registrations' topics),
`api-key-header` (`X-Api-Key`), `headers.<name>` (a gateway's own key), `api-path` (`/workflow/api/workers`),
`worker-id`, `concurrency` (4), `wait` (20s), `lease` (60s), `heartbeat-interval` (lease/3),
`backoff-initial`/`backoff-max` (500ms/30s), `reply-attempts` (10), `shutdown-grace` (30s), `transport` (`http`;
`sse`/`websocket`/`grpc` fail at startup), `enabled`. At startup it logs
`EventConductor remote worker serves [send@1, …] on topics [greetings]`. Prefer `eventconductor.worker.strict=true`
there. Not carried over HTTP: the trace context, variables reported with a failure. Example:
`examples/remote-worker` in the repo. (`transport`: since 2.50 use `delivery=polling|sse|grpc`.)

**A new worker service (2.51):** `mvn archetype:generate -DarchetypeGroupId=io.mateu.workflow
-DarchetypeArtifactId=worker-archetype -DarchetypeVersion=2.58.0 -Dframework=spring-boot|java|micronaut|quarkus
-Dtopic=greetings` (optionally `-DstepId -DstepVersion -Dhandler`), or *New → EventConductor Worker* in the IDE
plugins. Without Spring, `RemoteWorkers.builder().config(map).registrations(list).build()` builds the same worker
(`config` takes `eventconductor.worker.remote.*` keys, camelCase or environment-variable style). `worker-remote`
no longer brings Spring; a Spring Boot worker gets it from its starter. A stopping worker ends its long-poll on the
engine (2.51 engine), so the next task goes to a live worker at once.

### Kafka — `worker-kafka`

The same handlers in a service with `io.mateu.workflow:worker-kafka` and Spring Cloud Stream bindings for the
step topics (see `modules/sample-worker`); replies go to `upstream`. A raw consumer replies with `WorkerReply`
(`io.mateu.workflow.worker`), which retries and throws instead of dropping a reply:

```java
@Bean
Consumer<TaskExecutionRequested> payments(StreamBridge bridge) {
    return req -> {
        try {
            WorkerReply.completed(bridge, req, List.of(new Variable("chargeId", "ch-1")));
        } catch (Exception e) {
            WorkerReply.failed(bridge, req, List.of(), e.toString());   // the reason reaches the process log
        }
    };
}
```
Never `bridge.send("upstream", …)` ignoring its `false`. Task consumers redeliver with back-off when a reply cannot
be published (`eventconductor.worker.consumer.retry.*`).

### Any language over HTTP

`/workflow/api/workers` (header `X-Api-Key`): `POST /activate {workerId, topics, maxTasks, leaseMs, waitMs}` (long
poll) → `{tasks: [{id, stepId, variables, attempt, leaseToken, …}]}`; `POST /tasks/{id}/complete {leaseToken, attempt,
variables}`; `POST /tasks/{id}/fail {leaseToken, attempt, code, message, retryable}`; `POST /tasks/{id}/heartbeat {leaseToken,
extendMs}` → `{cancelled, deadline}`. Python SDK (`pip install ./sdks/python/eventconductor-worker`, stdlib only,
Python ≥ 3.9, not on PyPI):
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

## 5. Task contracts and generated interfaces (optional)

Declare `src/main/resources/tasks/charge.task.yaml`; the `generate-worker-sources` goal (inherit
`io.mateu.workflow:task-module-parent`, or declare the goal) generates `ChargeV1Input/Output`, a `ChargeV1Task`
interface and its registration; implement the interface as a `@Component`. A step uses it with `task: charge`
(latest at import) or `task: charge@1`. The IDE plugins' *Create implementation…* on an ACTION writes either form.

```yaml
id: charge
version: 1
group: payments
topic: payments
input:
  bookingId: { type: string, required: true }
  amount: { type: number, required: true }
output:
  chargeId: { type: string }
errors:
  - code: CARD_DECLINED
    description: the card was declined
```

## 6. Low level: `EmbeddedTaskExecutor` (avoid unless you need it)

One bean that receives **every** embedded task, built-in ones included (`http-call@1`, `publish-event@1`,
`complete-form`…); it **replaces** worker-embedded's executor, so `TaskHandler`s, `HTTP_CALL` and `PUBLISH_EVENT`
stop being served. Since 2.49 an app without any executor starts anyway (ACTION steps wait `PENDING` with a log
line saying how to serve them).

```java
import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;   // NOT io.mateu.workflow.dtos.Variable

@Configuration
class Workers {
    @Bean
    EmbeddedTaskExecutor taskExecutor(UpdateStepExecutionUseCase update) {
        return req -> {
            switch (req.stepId()) {
                case "charge" -> update.handle(new UpdateStepExecutionCommand(
                        req.taskExecutionId(),                     // report with taskExecutionId, never stepId
                        List.of(new Variable("chargeId", "ch-1")),
                        "", StepExecutionStatus.COMPLETED));
                default -> update.handle(new UpdateStepExecutionCommand(
                        req.taskExecutionId(), List.of(), "Unknown step " + req.stepId(),
                        StepExecutionStatus.ERROR, true));          // true = non-retryable
            }
        };
    }
}
```
`TaskExecutionRequested(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables, attempt,
priority)` — `variables` are `io.mateu.workflow.dtos.Variable`. Statuses: `RUNNING` (progress, resets the timeout),
`COMPLETED`, `ERROR`. It runs on the dispatching thread: a blocking call stalls the JVM's processes
(`workflow.embedded.worker-threads` for a pool).

## Output variables

Reported outputs merge into the process variables (same name overwrites) unless the step declares `output:`;
`forEach` iterations' outputs are collected into the step's `output` variable instead.
