# Multi-module: tasks apart, the app, a remote worker

```
greetings/
  pom.xml          parent (packaging pom): Spring Boot parent, eventconductor.version, <modules>
  tasks/           worker-api + spring-context: TaskHandlers, records, Tasks (@Configuration with TaskRegistrations)
  app/             workflow-engine + worker-embedded + tasks: main class, workflows/, controllers, kit tests
  worker/          worker-remote + spring-boot-starter + tasks: the same handlers served over HTTP (optional)
```

The handlers know nothing of where they run; the host is chosen by dependencies and properties. `mvn install` at
the root builds and tests all; `mvn -pl app spring-boot:run` runs the app.

## Parent `pom.xml`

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
  <packaging>pom</packaging>
  <properties>
    <java.version>21</java.version>
    <eventconductor.version>2.58.4</eventconductor.version>
  </properties>
  <modules>
    <module>tasks</module>
    <module>app</module>
    <module>worker</module>
  </modules>
</project>
```

## `tasks/pom.xml` — no engine, no transport

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>com.example</groupId><artifactId>greetings</artifactId><version>0.1.0-SNAPSHOT</version></parent>
  <artifactId>tasks</artifactId>
  <dependencies>
    <dependency>
      <groupId>io.mateu.workflow</groupId>
      <artifactId>worker-api</artifactId>
      <version>${eventconductor.version}</version>
    </dependency>
    <dependency>  <!-- @Component / @Configuration / @Bean only -->
      <groupId>org.springframework</groupId>
      <artifactId>spring-context</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-test</artifactId>
      <scope>test</scope>
    </dependency>
  </dependencies>
</project>
```
Package `com.example.tasks`: `SendGreeting`, `Ledger`, `Tasks` from the `eventconductor` skill's
`reference/workers.md`. Unit tests are plain JUnit: `new SendGreeting().handle(new SendGreeting.In("Ana", "Hi"), null)`.

## `app/pom.xml` — the engine, hosting the tasks in-process

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>com.example</groupId><artifactId>greetings</artifactId><version>0.1.0-SNAPSHOT</version></parent>
  <artifactId>app</artifactId>
  <dependencies>
    <dependency><groupId>com.example</groupId><artifactId>tasks</artifactId><version>${project.version}</version></dependency>
    <dependency><groupId>io.mateu.workflow</groupId><artifactId>workflow-engine</artifactId><version>${eventconductor.version}</version></dependency>
    <dependency><groupId>io.mateu.workflow</groupId><artifactId>worker-embedded</artifactId><version>${eventconductor.version}</version></dependency>
    <dependency><groupId>io.mateu.workflow</groupId><artifactId>builtin-workers</artifactId><version>${eventconductor.version}</version><type>pom</type></dependency>
    <dependency><groupId>io.mateu.workflow</groupId><artifactId>workflow-test</artifactId><version>${eventconductor.version}</version><scope>test</scope></dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin>
      <plugin>
        <groupId>io.mateu.workflow</groupId><artifactId>workflow-maven-plugin</artifactId><version>${eventconductor.version}</version>
        <executions><execution><goals><goal>validate</goal></goals></execution></executions>
      </plugin>
    </plugins>
  </build>
</project>
```

```java
package com.example.greetings;

import com.example.tasks.Tasks;
import io.mateu.workflow.autoconfigure.WorkflowEmbeddedApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@WorkflowEmbeddedApplication
@Import(GreetingsApplication.TasksModule.class)
public class GreetingsApplication {
    public static void main(String[] args) { SpringApplication.run(GreetingsApplication.class, args); }

    /** The tasks module: its @Configuration and @Component handlers (never @ComponentScan on the app class). */
    @Configuration
    @ComponentScan(basePackageClasses = Tasks.class)
    static class TasksModule {}
}
```
Properties, `workflows/greeting.ec.yaml`, the controller: as in the single-module SKILL.md. Kit tests in `app`
(`@EventConductorTest(classes = {WorkflowTestApplication.class, Tasks.class, SendGreeting.class, Ledger.class})`
for the real handlers — `testing.md`).

Profile to hand the ACTION steps to a remote worker — `app/src/main/resources/application-remote.properties`:
```properties
workflow.workers.http.enabled=true
workflow.workers.http.topics=greetings
workflow.workers.http.api-keys.greetings-worker=${WORKER_KEY:dev-worker-key}
```
and give those steps `topic: greetings` in the definition (a topic changes nothing embedded until it is routed).

## `worker/pom.xml` — the same handlers, another process (`worker-remote`)

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>com.example</groupId><artifactId>greetings</artifactId><version>0.1.0-SNAPSHOT</version></parent>
  <artifactId>worker</artifactId>
  <dependencies>
    <dependency><groupId>com.example</groupId><artifactId>tasks</artifactId><version>${project.version}</version></dependency>
    <dependency><groupId>io.mateu.workflow</groupId><artifactId>worker-remote</artifactId><version>${eventconductor.version}</version></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter</artifactId></dependency>
  </dependencies>
  <build>
    <plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins>
  </build>
</project>
```

```java
package com.example.worker;

import com.example.tasks.Tasks;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;

@SpringBootApplication
@ComponentScan(basePackageClasses = Tasks.class)     // the handlers and their registrations
public class GreetingsWorker {
    public static void main(String[] args) { SpringApplication.run(GreetingsWorker.class, args); }
}
```
`worker/src/main/resources/application.properties`:
```properties
spring.main.web-application-type=none
eventconductor.worker.remote.url=${ENGINE_URL:http://localhost:8080}
eventconductor.worker.remote.api-key=${WORKER_KEY:dev-worker-key}
eventconductor.worker.remote.topics=greetings
eventconductor.worker.strict=true
```

Run both:
```bash
mvn -pl app spring-boot:run -Dspring-boot.run.profiles=remote
mvn -pl worker spring-boot:run       # logs: EventConductor remote worker serves [send@1, record@1, unrecord@1] on topics [greetings]
curl 'localhost:8080/greet?name=Rita'
```
The handlers now print in the worker's console. Stop the worker while a step waits: the task stays queued
(`PENDING`) and is picked up when it comes back; start two and they compete for tasks. Kafka instead:
`worker-kafka` in place of `worker-remote` (see `workers.md`).
