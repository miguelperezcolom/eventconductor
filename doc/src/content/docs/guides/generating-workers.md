---
title: Generating Workers
description: Turn a task contract — or an ACTION step that has none yet — into a worker project in Java (Spring, plain, Quarkus, Micronaut, embedded, Kafka), Python or TypeScript. The developer writes the handler's body; the types and the wiring are generated.
---

A [task contract](/reference/task-contracts/) says what a task receives, what it returns and how it fails. The
generator turns one contract into a whole worker project: **typed input and output, a handler interface with
the contract's business errors, the wiring that serves it, a starter handler, a test and a README**. You write
the body of `handle` and nothing else.

## From a step

On an `ACTION` step, **Generate worker…** drafts the contract from the step and writes it as
`<task>.ectask.yaml` next to the workflow:

- **id** — the step's `task` (without its version), or the step id; **version** — the one in `task: id@n`, or 1;
  **topic** — the step's, or the id; **description** — the step's name.
- **input** — one required attribute per key of the step's [`input:`](/guides/step-inputs-and-outputs/) mapping.
  A constant gives its type (number, boolean, list, map); a template is `string` unless it is obviously a number,
  a boolean or a date. Anything unsure is `string`: the contract is a draft to review.
- **output** — what the step's `output:` expressions read from the worker's reply (`chargeId: "id"` reads `id`,
  `"result.total"` reads `total`); without `output:`, the names in `outputVariables`.

If the step has no `task:`, it gets `task: <id>@1`, inserted under its `id` line — nothing else in the file
changes. Then pick the target.

Where: IntelliJ (intention on the step's line, *Alt+Enter → Generate worker…*, and *Generate Worker…* on a
`.ectask.yaml`), VS Code (*Generate worker…* above every `ACTION` step and on a `.ectask.yaml`), and the Maven
goal below.

## Targets

| Target | What you implement | Wiring | Transport |
|---|---|---|---|
| `spring-module` | a `@Component` implementing `<Id>V<n>Task` | generated auto-configuration (task-module parent) | embedded or Kafka, as the service using it |
| `spring-service` | the same, in a standalone service | task-service parent | Kafka (`worker-kafka`) |
| `java-http` | a class implementing `<Id>V<n>Task` | a generated `main` | [HTTP worker API](/guides/http-workers/) |
| `quarkus` | an `@ApplicationScoped` bean | a generated `@Observes StartupEvent` bean — no extension | HTTP worker API |
| `micronaut` | a `@Singleton` bean | a generated `ApplicationEventListener<StartupEvent>` | HTTP worker API |
| `java-embedded` | a plain class — no annotations | a generated `TaskRegistrationProvider`, found by `ServiceLoader` | in-process, in an application that embeds the engine |
| `java-kafka` | a class implementing `<Id>V<n>Task` | a generated `main` on kafka-clients — no Spring | [raw Kafka protocol](/reference/kafka-topics/) |
| `python` | `handle(task_input: Input) -> Output` | generated `worker.py` on the `eventconductor-worker` SDK | HTTP worker API |
| `typescript` | `async handle(input: Input): Promise<Output>` | generated `worker.ts` on the dependency-free `eventconductor-worker` client | HTTP worker API |

Quarkus and Micronaut use the HTTP worker API rather than Kafka: it needs no broker client, no extension and no
Spring, and the engine already queues, leases and retries the tasks. A team that wants Kafka from those
frameworks can start from `java-kafka`, whose runtime is a plain class.

The plain Kafka worker follows the protocol's rules: offsets committed by hand after the reply is acknowledged,
a reply the broker refuses retried and then left **uncommitted** (the task is redelivered, never lost), and a
redelivered task answered with the reply it already got, without running the handler twice.

Every input is bound as the reference runtime binds it: an attribute declared `string`, `date` or `datetime`
takes the variable's text as it is; any other is read as JSON. Outputs are written back as text, structured
values as JSON. A required input that is missing fails the step (`MISSING_INPUT`, not retryable).

## Generated files and yours

Files derived from the contract — the types, the interface, the wiring, the README — are **rewritten every
time** you generate again, so change the contract and regenerate. The **starter** files — the handler, its
test, the build file — are yours once written: generating again leaves them alone (the goal's `force` rewrites
them).

## The Maven goal

The same generator, from the command line (no project needed):

```bash
mvn io.mateu.workflow:workflow-maven-plugin:generate-worker \
    -Deventconductor.worker.contract=tasks/reservar-habitacion.ectask.yaml \
    -Deventconductor.worker.target=python \
    -Deventconductor.worker.outputDirectory=workers/rooms
```

Options: `groupId`, `artifactId`, `package`, `ecVersion` (the EventConductor version a Java project depends on),
`sdk` (how a Python or TypeScript project depends on its client: a version, a path, `file:…`), `workflow` (a
workflow that uses the task, copied in as a test fixture) and `force`.

## Run it against the local engine

The HTTP targets need the engine to serve their topic over HTTP. With the IDE's local engine, put this in the
project's `eventconductor-dev.properties`; with the dev engine jar, pass it on the command line:

```bash
java -jar eventconductor-dev-engine-<version>.jar --spring.profiles.active=local \
    --workflow.workers.http.enabled=true --workflow.workers.http.topics=reservas \
    --tasks.directory-import.directories[0]=./tasks
```

Then run the worker (`mvn compile exec:java`, `mvn quarkus:dev`, `mvn mn:run`, `python -m <module>`,
`npm start`; `EC_URL` defaults to `http://localhost:8080`), deploy the workflow and start it. The engine must know
the contract (`tasks.*` import, or the classpath) before a workflow with `task:` deploys.

## Examples

[`examples/workers`](https://github.com/miguelperezcolom/eventconductor/tree/main/examples/workers) holds one
project per target, all generated from one contract, `reservar-habitacion.ectask.yaml` (hold a room for a stay;
errors `NO_AVAILABILITY` and `TOO_MANY_GUESTS`), and one workflow, `book-a-room.ec.yaml`, that maps the step's
input and output. Each has the same business logic and its tests — the Spring ones run the workflow in memory
with the real handler — and `regenerate.sh` rebuilds them with the goal. CI builds and tests them all and fails
if regenerating would change a generated file.
