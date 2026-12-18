---
name: eventconductor-scaffold
description: Scaffold an EventConductor app from an empty folder — a Spring Boot 4.2 project with the embedded engine (workflow-engine + worker-embedded, @WorkflowEmbeddedApplication, workflow.mode=embedded, workflow.persistence=memory), a first *.ec.yaml workflow, TaskHandler + TaskRegistration task handlers (optionally in their own worker-api module), a controller that starts processes, the workflow-test kit and the validating Maven plugin; then grow it (multi-module tasks/app/worker with worker-remote, jpa, kafka, admin UI). Use when starting a new orchestration app/service or fixing "my definition isn't picked up / the engine beans aren't created / my handler is never called / 401 or 403 from the engine". Triggers on new EventConductor project, workflow-engine dependency, WorkflowEmbeddedApplication, TaskRegistration, worker-api module, worker-remote module, workflow.mode, workflow.persistence, classpath:/workflows, eventconductor-dev.properties.
---

# Scaffolding an EventConductor app (2.49)

No archetype: a Spring Boot **4.2.x** app (Java 21) + the engine jar + your task handlers + the test kit + the
validating Maven plugin. Since 2.49 nothing else is needed (no webmvc, no spring-jdbc, no executor bean).
For several modules (tasks apart, a remote worker) see [multi-module.md](reference/multi-module.md).

## 1. `pom.xml`

`eventconductor.version`: the newest `io.mateu.workflow` release (2.53.0; if Central does not serve it yet, the
`<release>` of `https://repo1.maven.org/maven2/io/mateu/workflow/workflow-engine/maven-metadata.xml`).

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>4.2.0</version>
    <relativePath/>
  </parent>
  <groupId>com.example</groupId>
  <artifactId>greetings</artifactId>
  <version>0.1.0-SNAPSHOT</version>
  <properties>
    <java.version>21</java.version>
    <eventconductor.version>2.53.0</eventconductor.version>
  </properties>
  <dependencies>
    <dependency>  <!-- the engine (brings Spring MVC: REST API on /workflow/api) -->
      <groupId>io.mateu.workflow</groupId>
      <artifactId>workflow-engine</artifactId>
      <version>${eventconductor.version}</version>
    </dependency>
    <dependency>  <!-- runs your TaskHandlers in-process; also serves PUBLISH_EVENT -->
      <groupId>io.mateu.workflow</groupId>
      <artifactId>worker-embedded</artifactId>
      <version>${eventconductor.version}</version>
    </dependency>
    <dependency>  <!-- HTTP_CALL / LLM_CALL in-process; a pom: keep <type> -->
      <groupId>io.mateu.workflow</groupId>
      <artifactId>builtin-workers</artifactId>
      <version>${eventconductor.version}</version>
      <type>pom</type>
    </dependency>
    <dependency>  <!-- JUnit 5 + Spring test + AssertJ + the kit -->
      <groupId>io.mateu.workflow</groupId>
      <artifactId>workflow-test</artifactId>
      <version>${eventconductor.version}</version>
      <scope>test</scope>
    </dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-maven-plugin</artifactId>
      </plugin>
      <plugin>  <!-- validates src/main/resources/{workflows,forms,rules,tasks} at process-resources -->
        <groupId>io.mateu.workflow</groupId>
        <artifactId>workflow-maven-plugin</artifactId>
        <version>${eventconductor.version}</version>
        <executions>
          <execution><goals><goal>validate</goal></goals></execution>
        </executions>
      </plugin>
    </plugins>
  </build>
</project>
```

More only when used: `forms-engine` (USER_TASK forms + inbox), `rule-engine`/`rule-runtime` (RULE),
`spring-ai-anthropic`/`spring-ai-openai` (LLM_CALL), `flyway-core` + a JDBC driver + `spring-boot-starter-data-jpa`
(`workflow.persistence=jpa`; also what the admin console needs, with `@EnableWorkflowUi`), `inbound-events-kafka`
(kafka mode + `triggers`). Starting from start.spring.io with *Spring Web* is fine (redundant, harmless).

## 2. Main class, properties

```java
package com.example.greetings;

import io.mateu.workflow.autoconfigure.WorkflowEmbeddedApplication;
import org.springframework.boot.SpringApplication;

@WorkflowEmbeddedApplication          // NOT @SpringBootApplication in embedded mode
public class GreetingsApplication {
    public static void main(String[] args) { SpringApplication.run(GreetingsApplication.class, args); }
}
```
It scans `io.mateu.workflow` and this package. Never add `@ComponentScan` on it (it replaces those scans): bring
other packages with `@Import(Tasks.class)`.

`src/main/resources/application.properties`:
```properties
workflow.mode=embedded
workflow.persistence=memory
# named connection for HTTP_CALL steps (`connection: mailbox`); the URL never goes in the definition
workflow.http.connections.mailbox.base-url=http://localhost:8080/fake
# LOCAL ONLY: the engine's REST API without credentials (otherwise 401; or workflow.message-api.api-key=...)
workflow.message-api.allow-anonymous=true
```
Copy the connection lines to `eventconductor-dev.properties` in the module root: the local runner and the IDE's
Run/Debug Locally read it.

## 3. The workflow — `src/main/resources/workflows/greeting.ec.yaml`

```yaml
# yaml-language-server: $schema=https://raw.githubusercontent.com/miguelperezcolom/eventconductor/main/modules/workflow-engine/src/main/resources/workflow-definition-schema.json
id: greeting
name: Greeting
steps:
  - { id: start, type: START, name: Start }
  - id: compose
    type: TRANSFORM
    name: Compose the greeting
    preconditionStepId: start
    set:
      greeting: "Hello, ${name}."
  - id: review
    type: USER_TASK
    name: Review the greeting
    formId: review-greeting
    preconditionStepId: compose
  - { id: decision, type: CHOICE, name: "Approved?", preconditionStepId: review }
  - id: rejected
    type: END
    name: Rejected
    preconditions: [ { stepId: decision } ]                          # unguarded = the default branch
  - id: wait
    type: TIMER
    name: Wait 10 seconds
    duration: PT10S
    preconditions: [ { stepId: decision, expression: "approved == true" } ]
  - id: check-mailbox
    type: HTTP_CALL
    name: Is the mailbox there?
    preconditionStepId: wait
    retries: 3
    http:
      connection: mailbox
      method: GET
      path: /mailbox
      query: { key: "${businessKey}" }
      output:
        attempts: "body.attempts"
  - id: record
    type: ACTION
    name: Record in the ledger
    preconditionStepId: check-mailbox
    compensable: true
    compensationStepId: unrecord                                     # undone if a later step fails for good
  - id: send
    type: ACTION
    name: Send the greeting
    preconditionStepId: record
  - { id: end, type: END, name: Done, preconditionStepId: send }
  - id: unrecord                                                     # compensation: no preconditions
    type: ACTION
    name: Remove from the ledger
```

Definitions load from `classpath:/workflows/` (`*.ec.yaml`; `events.yaml` / `cron.yaml` there are triggers and
schedules, never definitions). Patterns and every field: the `eventconductor` skill.

## 4. Task handlers and who starts processes

The ACTION steps `record`, `send`, `unrecord` are served by `TaskHandler`s registered under their step ids —
`SendGreeting`, `Ledger` and the `Tasks` configuration in the `eventconductor` skill's
[workers.md](../eventconductor/reference/workers.md#1-a-task-handler) (put them in `com.example.greetings` or
`@Import(Tasks.class)`). Something in your app starts processes:

```java
package com.example.greetings;

import io.mateu.workflow.dtos.Variable;                                   // the EVENT Variable
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
class GreetingController {
    private final ProcessUpstreamEventUseCase processes;

    GreetingController(ProcessUpstreamEventUseCase processes) { this.processes = processes; }

    @GetMapping("/greet")                                // curl 'localhost:8080/greet?name=Ana'
    String greet(@RequestParam(defaultValue = "World") String name) {
        var key = "greet-" + UUID.randomUUID().toString().substring(0, 8);   // business keys are unique
        processes.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested(
                "greeting", key, List.of(new Variable("name", name)))));
        return key;
    }

    @GetMapping("/fake/mailbox")                         // stands in for the API check-mailbox calls
    Map<String, Object> mailbox(@RequestParam String key) { return Map.of("attempts", 1); }
}
```
The `review` USER_TASK waits for a person: without forms-engine, answer it from your own inbox
(`CompleteStepManuallyUseCase`, [api.md](../eventconductor/reference/api.md#user-tasks-without-forms-engine)),
in tests with `completeUserTask(p, "review", …)`, in a local run at the console.

## 5. Build loop

```bash
mvn eventconductor:validate     # schema + engine rules (also bound to process-resources: runs in mvn test/verify)
mvn test                        # @EventConductorTest: the engine in memory, mocks or real handlers, a test clock
java -jar eventconductor-runner-2.53.0.jar src/main/resources/workflows/greeting.ec.yaml \
     --config eventconductor-dev.properties      # one run, no app (eventconductor-run skill)
mvn spring-boot:run             # the app on :8080; curl 'localhost:8080/greet?name=Ana'
```
Tests: [testing.md](../eventconductor/reference/testing.md) (a mocked test and a real-handlers test of exactly this
workflow). Run, debug, remote worker: the `eventconductor-run` skill.

Normal noise: `Unknown keyword $defs` / `deprecated` (schema validator), `No task contracts found at
classpath:/tasks/`, Mateu's "found no UI to serve", `MemoryPersistenceWarning`, `No task handler registered for
task 'complete-form'` (a USER_TASK without forms-engine). `MAVEN_OPTS=-Duser.language=en` for English schema messages.

## Other topologies

- **Durable single node**: `workflow.persistence=jpa` + `spring.datasource.*` + `flyway-core` (+
  `flyway-database-postgresql`) + `spring-boot-starter-data-jpa`; `spring.jpa.hibernate.ddl-auto=validate` (the
  engine runs its own migrations); on the app class `@EnableJpaRepositories` and `@AutoConfigurationPackage` with
  `basePackages = "io.mateu.workflow.infra.out.persistence"`.
- **Admin console** (`/_workflow`): jpa as above + `@EnableWorkflowUi` (`io.mateu.workflow.autoconfigure`).
- **Distributed**: `workflow.mode=kafka`, `spring.kafka.bootstrap-servers`, `spring.cloud.function.definition=
  consumeOutbox;consumeUpstream` on a normal `@SpringBootApplication` — usually just run
  `apps/orchestrator-standalone-app` (`eventconductor-run` skill).
- **Handlers elsewhere**: same classes behind `worker-remote` (HTTP) or `worker-kafka` → [multi-module.md](reference/multi-module.md).

## Why nothing runs

- **Engine beans missing** → `@SpringBootApplication` in embedded mode, or `mode=kafka` without a broker.
- **Definition not picked up** → not under `classpath:/workflows/`, or invalid (startup log; `mvn eventconductor:validate`).
- **ACTION stays `PENDING`** → no `TaskRegistration` for that step id / `task:` id (log: `No task handler registered
  for step 'x'`), handlers in a package not scanned/imported, `worker-embedded` missing, or the step's topic routed to
  HTTP workers (`workflow.workers.http.topics`) with no remote worker up.
- **USER_TASK stays `PENDING`** → expected: someone must complete it (see §4).
- **Retries/timers slow in the app** → the deadline scan runs every 10 s (`workflow.timeout-scan-interval-ms`).
- **401 on `/workflow/api/**`, 403 on `/_workflow` or MCP** → secure defaults: `allow-anonymous` (local) or an API key / Spring Security.
- **Up to 2.48 only**: add `spring-boot-starter-webmvc`, `spring-jdbc` and serve tasks with worker-embedded (or an
  executor bean) — fixed in 2.49.

Working skeletons in https://github.com/miguelperezcolom/eventconductor: `examples/empty-embedded`,
`examples/remote-worker`, `testbench/workflow-embedded-headless`, `apps/*-standalone-app`.
