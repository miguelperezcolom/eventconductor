---
title: A New Worker Service
description: Generate a remote worker service — Spring Boot, plain Java, Micronaut or Quarkus — from the EventConductor worker archetype, and run it against an engine.
---

A **worker service** runs your task handlers in its own process and asks an engine for their tasks over HTTP
([`worker-remote`](/guides/http-workers/#java-worker-remote)). It runs no engine, needs no broker and scales by
starting more copies. The `worker-archetype` generates one, ready to run, on the framework you use:

```bash
mvn archetype:generate \
    -DarchetypeGroupId=io.mateu.workflow -DarchetypeArtifactId=worker-archetype -DarchetypeVersion=<version> \
    -DgroupId=com.acme -DartifactId=payments-worker -Dpackage=com.acme.payments \
    -Dframework=quarkus -Dtopic=payments
```

| Property | Default | |
|---|---|---|
| `framework` | `spring-boot` | `spring-boot`, `java` (no framework), `micronaut` or `quarkus` |
| `topic` | the `artifactId` | the topic its tasks come on: the `topic:` of the ACTION steps it serves |
| `stepId`, `stepVersion` | `say-hello`, `1` | the ACTION step the example handler is registered for |
| `handler` | `SayHello` | the example handler's class |
| `eventconductorVersion` | the archetype's | the `worker-remote` version; match your engine |
| `springBootVersion`, `micronautVersion`, `quarkusVersion` | 4.2.0, 5.2.10, 4.0.2 | the framework's version |

Without `-B`, Maven asks for whatever is missing.

**From the IDE**, with the EventConductor plugin: **File → New → EventConductor Worker** in IntelliJ, or **New
EventConductor Worker…** in VS Code (explorer or command palette), generates the same project with no Maven or
network. On an ACTION step, *Create implementation… → In a new worker service* generates a
worker that serves that step: its id, version and topic, and a handler with its input and output.
See [IDE plugins](/guides/ide-plugins/#a-new-worker-service).

## What you get

```
payments-worker/
├── pom.xml
├── README.md
└── src/
    ├── main/java/com/acme/payments/
    │   ├── Worker.java          the main class
    │   ├── SayHello.java        an example TaskHandler (-Dhandler)
    │   └── Tasks.java           its TaskRegistration: step id, version, topic
    ├── main/resources/application.properties
    └── test/java/com/acme/payments/SayHelloTest.java
```

The handlers are ordinary [`TaskHandler`s](/guides/workers/), the same ones that run embedded or over Kafka.
Only the wiring changes with the framework:

| Framework | Tasks | The worker |
|---|---|---|
| Spring Boot | `@Bean TaskRegistration` in a `@Configuration` | started by `worker-remote`'s autoconfiguration |
| Java | `Tasks.all()`, a plain list | `Worker.main` builds it with `RemoteWorkers` |
| Micronaut | `@Singleton TaskRegistration` in a `@Factory` | `RemoteWorkerService`, a `@Context` bean |
| Quarkus | `@Produces TaskRegistration` | `RemoteWorkerProducer`; `Worker` is the `@QuarkusMain` |

Only the Spring Boot project has Spring on its classpath. The others depend on `worker-remote` and
their own framework.

## Run it

`application.properties` reads the engine and the key from the environment, so the key never goes in the
repo:

```properties
eventconductor.worker.remote.url=${EVENTCONDUCTOR_URL:http://localhost:8080}
eventconductor.worker.remote.api-key=${EVENTCONDUCTOR_WORKER_KEY:}
eventconductor.worker.remote.topics=${EVENTCONDUCTOR_TOPICS:payments}
```

```bash
export EVENTCONDUCTOR_URL=https://engine.example.com
export EVENTCONDUCTOR_WORKER_KEY=…        # one of the engine's workflow.workers.http.api-keys
mvn package
java -jar target/payments-worker-0.1.0-SNAPSHOT.jar            # Quarkus: target/quarkus-app/quarkus-run.jar
```

It logs `EventConductor remote worker serves [say-hello@1] on topics [payments]` and waits for work. Every
other `eventconductor.worker.remote.*` setting ([Remote worker](/guides/workers/#remote-worker-worker-remote))
works on all four frameworks: headers for a gateway, `delivery=sse` or `grpc`, `concurrency`, leases.

The engine serves that topic to HTTP workers:

```properties
workflow.workers.http.enabled=true
workflow.workers.http.topics=payments
workflow.workers.http.api-keys.payments-worker=${PAYMENTS_WORKER_KEY}
```

and a step names it:

```yaml
- { id: say-hello, type: ACTION, topic: payments, preconditionStepId: start }
```

The worker's topics and the step's `topic:` must match. Otherwise the task waits for a worker that never
asks for it.

## Without a framework: `RemoteWorkers`

The Java, Micronaut and Quarkus projects build their worker with `RemoteWorkers`, which needs no Spring and
works in any container:

```java
RemoteWorker worker = RemoteWorkers.builder()
        .config(settings)                  // Map of eventconductor.worker.remote.* keys
        .registrations(registrations)      // your TaskRegistrations
        .build();
worker.start();                            // serves until stop()
Runtime.getRuntime().addShutdownHook(new Thread(worker::stop));
```

`config` takes the keys of `application.properties`, with or without the `eventconductor.worker.remote.`
prefix, in kebab, camel or environment case (`EVENTCONDUCTOR_WORKER_REMOTE_API_KEY`). Durations can be
written as `20s`, `500ms`, `PT1M` or milliseconds, topics as a comma-separated list or `topics[0]`, and
headers as `headers.<Name>`. The builder also takes `strict`, `tracing`, `encryption` and a custom
`transport`. On Spring Boot, `WorkerRemoteAutoConfiguration` builds the same worker from the same properties.
