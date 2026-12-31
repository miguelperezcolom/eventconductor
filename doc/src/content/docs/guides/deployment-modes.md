---
title: Deployment Modes
description: Three deployment modes — from unit tests to multi-pod Kubernetes clusters.
---

EventConductor supports three deployment modes controlled by two independent properties. No code changes are required to switch between them.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/Ov_YnsRGO4c" title="EventConductor · 13. From laptop to cluster" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;">Chapter 13 of <em>EventConductor in N minutes</em> (2:38) · English, with English and Spanish subtitles</p>
</div>

| Property | Values | Default |
|---|---|---|
| `workflow.mode` | `kafka` \| `embedded` | `embedded` |
| `workflow.persistence` | `jpa` \| `memory` \| `mongo` (embedded only) | `memory` |

## Where the engine runs

The engine is a library, and the mode does not decide where it lives. That is a separate choice, with two answers:

- **Embedded in each service.** The engine is a dependency of the business application and runs in its process.
- **A dedicated orchestration service.** A Spring Boot application whose job is to run the engine — your own, or `apps/orchestrator-standalone-app` — with the workers in other services.

`workflow.mode` names the **transport**. With `embedded`, the engine passes its events along in-process and hands tasks to workers in its own JVM, unless their topic is [served over HTTP](/guides/http-workers/). With `kafka`, both travel through Kafka topics, and tasks can be served over HTTP too. So a dedicated service can run in any mode:

| Mode | How the workers of a dedicated service connect |
|---|---|
| `embedded` + `memory` | Over HTTP. Tests and demos only: state is lost on restart |
| `embedded` + `jpa` | Over HTTP, with no broker |
| `kafka` + `jpa` | Over Kafka or HTTP |

`examples/remote-worker` runs an engine in `embedded` mode with its workers in another process (profile `remote-workers`).

Embedding adds no service to operate, and each service scales with its own engine and database. A dedicated service keeps the engine out of your business services and gives you one place to operate, at the price of one more service to deploy, monitor, secure and upgrade: while it is down, the processes of every application that relies on it stop advancing.

## Mode 1 — Fully embedded (`embedded` + `memory`)

Default mode. No Kafka, no database. Everything runs in-process. Ideal for **unit tests**, **local development**, and **embedding in other applications**.

Working examples:
- `examples/empty-embedded` — the smallest application there is (the [Quick Start](/guides/quickstart/)'s): `workflow-engine` and nothing else, built and tested by CI on every commit
- `testbench/workflow-embedded` — embedded mode with an HTTP server and MCP endpoint
- `testbench/workflow-embedded-headless` — embedded mode with **no HTTP server** (pure background process)

```properties
workflow.mode=embedded
workflow.persistence=memory
```

`workflow-engine` is the only dependency this mode needs. It brings Spring MVC and an embedded Tomcat
(`spring-boot-starter-webmvc` became a regular dependency after 2.48.1; it was optional, and an
application without it did not start), so the application serves the engine's REST API on
`server.port`; set `spring.main.web-application-type=none` for one with no server — the engine runs the
same. Memory persistence needs no JDBC, JPA or database driver, and no worker is needed to start: an
application with no `EmbeddedTaskExecutor` bean starts, and an `ACTION` step waits in `PENDING` with a
log line saying how to serve it (see [Workers](/guides/workers/#embedded-worker-mode-embedded)).

> Kafka and JPA autoconfiguration classes are excluded **automatically** by `workflow-engine` when `workflow.mode=embedded`. No manual `spring.autoconfigure.exclude` configuration is needed.

Use `@WorkflowEmbeddedApplication` instead of `@SpringBootApplication`. It automatically excludes the UI adapter layer (which requires a web context and JPA) from component scanning:

```java
@WorkflowEmbeddedApplication
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(MyApplication.class, args);
    }
}
```

**Who can reach it.** An embedded application without Spring Security refuses anonymous requests to the engine's REST API (`401`, since 2.27.0) and to the admin UI, the MCP endpoints, `GET /rules` and the task-project zips (`403`, since 2.28.0). Protect the application with Spring Security, set `workflow.message-api.allow-anonymous=true` for an isolated or development deployment, or leave the admin UI out with `workflow.ui.enabled=false` — see [HTTP security](/reference/configuration/#http-security).

**Characteristics:**
- Domain events dispatched synchronously on each repository `save()`
- State held in `ConcurrentHashMap` — lost on restart (with `jpa`, processes carry on where they were: see [Restarting the engine](/guides/reliability/#restarting-the-engine))
- Workflow definitions loaded from `classpath:/workflows/` at startup (`*.ec.yaml` recommended; also `.ec`, `*.workflow.yaml`, `.json`, `.yaml`, `.yml`)
- No external dependencies

## Mode 2 — Semi-embedded (`embedded` + `jpa`)

No Kafka required. Requires a **supported database**. Good for **single-node deployments**, development with a real database, or demos with an in-memory H2 DB.

**Do not use H2 in production.** It is there for development and demos. Under the chaos tests, H2 once damaged one of its own
indexes (`Row not found when trying to delete from index`), and one process could not go on.

A working example is available:
- `testbench/workflow-embedded-db-headless` — embedded + JPA + H2, no HTTP server (pure background process)

```properties
workflow.mode=embedded
workflow.persistence=jpa

spring.datasource.url=jdbc:postgresql://localhost:5432/workflow
spring.datasource.username=workflow
spring.datasource.password=secret
spring.jpa.hibernate.ddl-auto=validate
```

Add Flyway to the classpath and the engine applies its own schema at startup:

```xml
<dependency>
  <groupId>org.flywaydb</groupId>
  <artifactId>flyway-core</artifactId>
</dependency>
<dependency>
  <groupId>org.flywaydb</groupId>
  <artifactId>flyway-database-postgresql</artifactId>
</dependency>
```

:::caution[Without the migrations the engine has no indexes]
`ddl-auto=update` builds tables and columns and **emits no index DDL at all** — that is a
limitation of Hibernate's update path, not a configuration mistake. The engine's indexes come only
from its migrations, so a schema built by `ddl-auto` alone has primary keys and nothing else, and
every deadline scan, outbox claim and message correlation degrades into a sequential scan. Measured
on a cluster with ~9,000 live step rows, that pinned PostgreSQL at 75% of a core and cut throughput
to a fraction.

The engine ships those migrations in its own jar and runs them itself, into its own history table —
it does not touch `flyway_schema_history`, so your application's migrations are unaffected. All it
needs is `flyway-core` on the classpath; with `persistence=jpa` and no Flyway it warns loudly at
startup rather than running indexless in silence.

It is safe over a schema `ddl-auto` already created: it baselines at 0 and every migration is
written to run over either shape of the schema — `DdlAutoToFlywayUpgradeTest` runs the whole chain
over a Hibernate-built schema on every build, so this is checked rather than promised. Once the
indexes are in place, `ddl-auto=validate` lets the migrations own the schema outright.

If your database already ran the migrations under 1.0-beta.015 or earlier, `V11` was corrected
after the fact and its checksum changed, so run `flyway repair` once before starting the new
version. A database that never got past `V11` — it failed there — needs nothing.

`ddl-auto=update` on its own is fine for a throwaway database and for tests. It is not a way to run
this engine in production.
:::

> Kafka autoconfiguration classes are excluded **automatically** by `workflow-engine` when `workflow.mode=embedded`.

Use `@WorkflowEmbeddedApplication` (which handles component scanning) plus `@EnableJpaRepositories` and `@AutoConfigurationPackage` pointing at the engine's persistence package, so Spring Data JPA and Hibernate find the repositories and entities regardless of where your main class lives:

```java
@WorkflowEmbeddedApplication
@EnableJpaRepositories(basePackages = "io.mateu.workflow.infra.out.persistence")
@AutoConfigurationPackage(basePackages = "io.mateu.workflow.infra.out.persistence")
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(MyApplication.class, args);
    }
}
```

The admin console reads the engine's tables, so it is available in this mode (and in mode 3), not in
mode 1. The [Quick Start](/guides/quickstart/#the-admin-console) has the complete recipe for an
embedded application: `spring-boot-starter-data-jpa`, a database, `@EnableWorkflowUi` and the two
annotations below. It needs no Vaadin dependency or frontend build.

To show the engine's UI in this application — your own `@UI` mounts `WorkflowMenu` (or `FormsMenu`, `RulesMenu`) — add `@EnableWorkflowUi` beside `@WorkflowEmbeddedApplication`; `workflow.ui.enabled=false` still removes it, and the console access rule still applies (see [Mounting the admin UI](/reference/configuration/#http-security)). Scan your own extra packages through an imported class, not a `@ComponentScan` on the application class: declared there, it replaces the embedded annotation's scans instead of adding to them.

```java
@WorkflowEmbeddedApplication
@EnableWorkflowUi
@EnableJpaRepositories(basePackages = "io.mateu.workflow.infra.out.persistence")
@AutoConfigurationPackage(basePackages = "io.mateu.workflow.infra.out.persistence")
public class MyApplication { … }
```

**Characteristics:**
- Events dispatched in-process via `EmbeddedOutboxRelay`. It is woken by the pod's own writes; the poll interval is a fallback, not the latency of a step
- All state persisted via JPA/Hibernate — survives restarts
- Workflow definitions placed in `classpath:/workflows/` are automatically imported into the database at startup by `ClasspathWorkflowDefinitionImporter` (only those the database does not have yet: a changed file of one already stored is skipped, see [Workflow definitions](/guides/workflow-definitions/))

## Mode 3 — Full distributed (`kafka` + `jpa`)

Requires a running **Kafka broker** and a **supported database** (PostgreSQL, MariaDB/MySQL, or Oracle). Designed for **production multi-pod** deployments.

```properties
workflow.mode=kafka
workflow.persistence=jpa

spring.datasource.url=jdbc:postgresql://localhost:5432/workflow
spring.datasource.username=workflow
spring.datasource.password=secret
spring.jpa.hibernate.ddl-auto=validate

spring.kafka.bootstrap-servers=localhost:9092
```

**Characteristics:**
- Domain events flow through Kafka topics (`outbox`, `upstream`, `downstream`)
- State persisted in the configured database
- **One pod owns each process.** Every event carries its process as the Kafka message key, so all
  of a process's events land on one partition and a consumer group gives that partition to exactly
  one consumer. Nothing coordinates; an optimistic version on the process fences the brief window
  of a rebalance
- Horizontally scalable — add more orchestrator pods at any time

:::caution[If you wire the bindings yourself]
The engine contributes its own bindings as defaults, so normally you do not have to. If you do,
two things it sets are not optional.

**`consumer.batch-mode=true` on both.** The engine's consumers take a batch of events, so a
binding without it delivers one unconverted record: the payload arrives as a `byte[]`, the first
event dies with `ClassCastException: class [B cannot be cast to class java.util.List`, retries
exhaust, and the outbox is dead-lettered event by event.

**A group each.** Give `consumeUpstream-in-0` and `consumeOutbox-in-0`
**different** groups. A group whose members subscribe to different topics is assigned by Kafka's
default range assignor per topic, and with mixed subscriptions it leaves partitions with **no
consumer at all** — those events are never read and the processes waiting on them never move.
Observed on a live cluster: 12 members holding 7 of 12 partitions, throughput at a quarter of what
the same pods managed once the groups were split. The shipped configuration uses
`orchestrator-upstream` and `orchestrator-outbox`.
:::

## Supported databases (`workflow.persistence=jpa`)

Two things need coordinating across pods, and they are not the same thing.

**Per-process exclusion.** In `kafka` mode nothing does it: the partition already guarantees a
single writer, and an optimistic version on the process and its steps rejects the stale write a
rebalance can produce. In `embedded` mode there are no partitions, so a row lock on the process
(`SELECT … FOR UPDATE`, held by the transaction the work already runs in) keeps two pods apart.
Neither needs configuration.

**Singleton background jobs** — the timeout scan, cron-scheduled starts and the embedded relay —
still take a database advisory lock so only one pod runs each. That is what the table below
selects, automatically, from the JDBC driver in use.

| Database | Lock mechanism | Notes |
|---|---|---|
| PostgreSQL | `pg_try_advisory_lock` / `pg_advisory_unlock` | No prerequisites |
| MariaDB / MySQL | `GET_LOCK` / `RELEASE_LOCK` | No prerequisites |
| Oracle | `DBMS_LOCK.REQUEST` / `DBMS_LOCK.RELEASE` | Requires `GRANT EXECUTE ON DBMS_LOCK TO <user>` — see below |
| H2 | In-process `AtomicBoolean` per lock ID | For testing and demos only — single JVM, not distributed |

Each installation has its own locks, also when several share a MariaDB or Oracle server. For upgrades from 2.58.5 or
earlier see [Distributed locking](/reference/configuration/#distributed-locking).

These locks are held only for the length of one scan, and a crashed pod's locks are released by the
database when its connection closes.

Earlier versions also took an advisory lock per process, which required a watchdog to force-release
locks held too long — and a watchdog that yanks exclusivity from an operation still running is a
hazard of its own. Neither exists now: exclusion is either the partition or the transaction, and
both end on their own.

### Oracle prerequisite

The singleton job locks above are implemented on Oracle via the `DBMS_LOCK` package, which is not granted by default. A DBA must run the following once per schema user before starting the application:

```sql
GRANT EXECUTE ON DBMS_LOCK TO <your_schema_user>;
```

Without this grant the application will fail to acquire locks on startup. The JDBC URL for Oracle follows the standard format:

```properties
spring.datasource.url=jdbc:oracle:thin:@localhost:1521:XE
spring.datasource.username=workflow
spring.datasource.password=secret
spring.jpa.database-platform=org.hibernate.dialect.OracleDialect
```

## Docker images

Pre-built images are published to Docker Hub on every release and are ready to use — no build step required:

| Image | Docker Hub |
|---|---|
| `orchestrator-standalone-app` | `miguelperezcolom/orchestrator-standalone-app` |
| `forms-standalone-app` | `miguelperezcolom/forms-standalone-app` |
| `worker-standalone-app` | `miguelperezcolom/worker-standalone-app` |

All images are fully configured via environment variables. See the [environment variable reference](/reference/configuration/#docker--environment-variables) for the complete list.

## Docker Compose

A ready-to-use `docker-compose.yml` is included in the `apps/` directory. It starts the full stack — Redpanda, PostgreSQL, orchestrator, forms, and worker — with healthcheck-gated startup ordering:

```shell
cd apps
docker compose up -d
```

| Service | Port | Description |
|---|---|---|
| `postgres-db` | 5432 | PostgreSQL (`workflow` database) |
| `redpanda` | 9092 | Kafka-compatible broker (external) |
| `redpanda-console` | 8888 | Redpanda web console |
| `orchestrator` | 8105 | `orchestrator-standalone-app` |
| `forms` | 8106 | `forms-standalone-app` |
| `worker` | 8107 | `worker-standalone-app` — the [test worker](/guides/test-worker/); UI at `/_worker` |

The ports are published on `127.0.0.1` only: the stack is for one machine. The UIs log in as `admin` with the
password in `SECURITY_PASSWORD` — `changeme` unless you set it, a local-only default. (Without a password the apps generate one and, since 2.28.0, do not show
it: nobody could log in.)

To override values (e.g. a release of the apps other than the latest, with `EVENTCONDUCTOR_VERSION`):

```shell
EVENTCONDUCTOR_VERSION=2.64.0 SECURITY_PASSWORD=mypwd DB_PASSWORD=mypwd docker compose up -d
# or
docker compose up -d --env-file .env.prod
```

## Kubernetes (Helm)

The chart in `charts/eventconductor/` deploys the whole stack — Redpanda, PostgreSQL, the
orchestrator, the forms engine and the rule engine — with PersistentVolumeClaims, Secrets and
readiness-gated initContainers. The workers and the webhook gateway are optional components of the
same chart, off by default (see [Optional components](#optional-components-workers-and-webhook-gateway)).

**Install:**

```shell
helm install ec charts/eventconductor --set postgres.password=mypwd
```

The password has no default and the chart refuses to render without one, deliberately: the
alternative is a known password on a database reachable from every pod in the namespace. To hold
it outside your shell history, put it in a Secret with the keys `POSTGRES_DB`, `POSTGRES_USER`
and `POSTGRES_PASSWORD` and name it instead:

```shell
helm install ec charts/eventconductor --set postgres.existingSecret=ec-postgres
```

**Admin password.** The three apps run with HTTP Basic on, as user `admin`. Unless you name a
Secret (key `SECURITY_PASSWORD`) in `orchestrator.security.passwordSecret` /
`forms.security.passwordSecret` / `rules.security.passwordSecret`, the chart generates one Secret,
`<release>-eventconductor-admin`, with a random password shared by the apps that have none, and
reuses it on every upgrade. Read it with:

```shell
kubectl get secret ec-eventconductor-admin -o jsonpath='{.data.SECURITY_PASSWORD}' | base64 -d
```

Where the chart is rendered without access to the cluster (`helm template`, some GitOps tools),
the generated password would change on every render: name your own Secret there. The apps never
print a password.

**The rules engine's gRPC API** (`rules.grpcEnabled`, port `rules.grpcPort`) is **off** by default
since 2.28.0: it is plaintext and unauthenticated — anyone who reaches the port can list and read
every rule. Off, the port is neither opened in the pod nor exposed on the Service. Turn it on only
for runtimes that read rules over gRPC (`rules.source=grpc`), behind mTLS from a service mesh
(Istio, Linkerd) and with `networkPolicy.enabled=true` limiting who reaches it; runtimes can read
the same rules over the REST API (`rules.source=rest`), which is behind the app's authentication.

**Key values (`charts/eventconductor/values.yaml`):**

| Value | Default | Description |
|---|---|---|
| `postgres.password` | — | PostgreSQL password. Required unless `postgres.existingSecret` is set |
| `postgres.existingSecret` | `""` | Secret holding `POSTGRES_DB` / `POSTGRES_USER` / `POSTGRES_PASSWORD` |
| `postgres.maxConnections` | `200` | Server connection limit. The three apps ask for 96 of them before anything else connects |
| `postgres.storage` | `8Gi` | PVC size for PostgreSQL |
| `redpanda.defaultTopicPartitions` | `6` | Partitions, which cap how many orchestrator pods can share the load |
| `redpanda.storage` | `8Gi` | PVC size for Redpanda |
| `redpanda.externalNodePort` | `30092` | NodePort for external Kafka access (0 = disabled) |
| `orchestrator.replicas` | `2` | Orchestrator pod count |
| `orchestrator.dbPoolSize` | `16` | Connections per pod. Must cover both consumer bindings, the relay, the scanner and the UI |
| `orchestrator.consumerConcurrency` | `3` | Consumer threads per pod, per binding |
| `orchestrator.extraEnv` | `{}` | Extra environment, injected verbatim (tracing endpoints, git import, HTTP/LLM connections, event destinations, …) |
| `orchestrator.builtinWorkers.httpAllowedHosts` | `""` | Hosts the orchestrator's built-in HTTP_CALL worker may reach (`WORKFLOW_HTTP_ALLOWED_HOSTS`); empty = any host the SSRF guard lets through. Set it in production |
| `orchestrator.builtinWorkers.existingSecret` | `""` | Secret loaded into the orchestrator's environment (`envFrom`): `WORKFLOW_HTTP_SECRETS_<NAME>` for `${secret:NAME}`, `WORKFLOW_LLM_CONNECTIONS_<NAME>_APIKEY` |
| `orchestrator.builtinWorkers.startOffset` | `earliest` | Where the built-in workers' group starts on a new topic (`BUILTIN_WORKERS_START_OFFSET`); `latest` for the rollout that moves a topic from a standalone worker onto the orchestrator |
| `forms.replicas` / `rules.replicas` | `2` | Pod counts |
| `*.image` / `*.imageTag` | see values | Image; the tag defaults to the chart's `appVersion` |
| `*.flywayTable` | per app | Migration history table for that app's engine. The three apps share one database and must not share one history table |
| `ingress.enabled` | `false` | Ingress for the three UIs |
| `*.security.passwordSecret` | `""` | Secret with the app's admin `SECURITY_PASSWORD`; blank uses the generated `<release>-eventconductor-admin` |
| `rules.grpcEnabled` | `false` | The rule catalog's plaintext gRPC read API (see above) |
| `networkPolicy.enabled` | `false` | NetworkPolicies limiting ingress to the apps to pods of the release (or `networkPolicy.ingressFromPodSelector`) |
| `startupProbe.periodSeconds` × `startupProbe.failureThreshold` | `10` × `30` | Time an app that binds Kafka consumers (orchestrator, forms, rules, the workers) may take to start before the liveness probe takes over: 5 minutes. Override per app under its own key (`orchestrator.startupProbe.failureThreshold`); `startupProbe.enabled=false` drops it. See below |

**Startup probe.** With the broker up, the orchestrator starts in about 30 s at two CPUs and 55 s at the
chart's one; with the broker away it waits 10 s for it and starts without its consumers (see
[Startup resilience](/reference/configuration/#startup-resilience-broker-down-at-startup)). The startup
probe gives every app that binds consumers up to 5 minutes, so that a slow start is never taken for a
dead container; the liveness probe only starts once it has passed.

### Optional components: workers and webhook gateway

The orchestrator serves `HTTP_CALL`, `LLM_CALL` and `PUBLISH_EVENT` itself — its built-in workers
consume `http-calls`, `llm-calls` and `event-publications` (group `orchestrator-builtin-workers`) and
are configured through `orchestrator.builtinWorkers` and `orchestrator.extraEnv` — so those steps
need no worker deployment.

Since chart 0.2.0 four more applications can be switched on. Each runs as non-root with a
read-only root filesystem and all capabilities dropped, is probed on `/actuator/health/liveness`
and `/readiness`, waits for Redpanda before starting, and gets a NetworkPolicy when
`networkPolicy.enabled` is set.

| Component | Values key | Reads | Service | Secrets it may need |
|---|---|---|---|---|
| Test worker (`worker-standalone-app`) | `worker` | `downstream` | `worker:8108` (its UI) | none (DB credentials come from the chart's PostgreSQL Secret) |
| HTTP worker (`http-worker-standalone-app`), optional | `httpWorker` | `http-calls` | — | `WORKFLOW_HTTP_SECRETS_<NAME>` for `${secret:NAME}` |
| LLM worker (`llm-worker-standalone-app`), optional | `llmWorker` | `llm-calls` | — | `ANTHROPIC_API_KEY`, `LOCAL_LLM_API_KEY`, `WORKFLOW_LLM_CONNECTIONS_<NAME>_APIKEY` |
| Webhook gateway (`webhook-gateway-standalone-app`) | `webhookGateway` | — (receives `POST /webhooks/<name>`) | `webhook-gateway:8109` | `WORKFLOW_WEBHOOKS_ENDPOINTS_<NAME>_SECRET`; `ENGINE_API_KEY` with `transport: rest` |

The chart never takes a credential as a value. Put them in a Secret of your own and name it in
`<component>.existingSecret`: every key becomes an environment variable of the pod. Everything that
is not secret goes in `<component>.extraEnv`, with Spring's relaxed binding:

```shell
kubectl create secret generic ec-webhooks \
  --from-literal=WORKFLOW_WEBHOOKS_ENDPOINTS_GITHUB_SECRET=<the secret given to GitHub>
helm upgrade ec charts/eventconductor --reuse-values \
  --set webhookGateway.enabled=true \
  --set webhookGateway.existingSecret=ec-webhooks \
  --set webhookGateway.extraEnv.WORKFLOW_WEBHOOKS_ENDPOINTS_GITHUB_PROVIDER=github \
  --set webhookGateway.extraEnv.WORKFLOW_WEBHOOKS_ENDPOINTS_GITHUB_DESTINATION=github \
  --set webhookGateway.extraEnv.WORKFLOW_EVENTS_DESTINATIONS_GITHUB_TOPIC=github-events
```

- **Test worker.** A simulator for tests and demos, not a production worker. `worker.persistence`
  is `jpa` (its two tables in the chart's PostgreSQL, created by itself; add `worker.dbPoolSize` to
  your `postgres.maxConnections` budget) or `memory` (no database, nothing survives a restart).
- **HTTP and LLM workers.** Optional: deploy one to keep that egress and its secrets or API keys
  out of the orchestrator's pods. With `httpWorker.enabled` / `llmWorker.enabled` the chart takes
  that topic out of the orchestrator's `BUILTIN_WORKER_TOPICS` and switches its own off
  (`WORKFLOW_HTTP_ENABLED=false` / `WORKFLOW_LLM_ENABLED=false`), so a task never runs in both. When you
  later retire a standalone worker and hand its topic back to the orchestrator, set
  `orchestrator.builtinWorkers.startOffset=latest` for that upgrade, or the orchestrator runs the
  tasks still retained on the topic again.
- **HTTP worker.** Set `httpWorker.allowedHosts` in production (`orchestrator.builtinWorkers.httpAllowedHosts`
  when the orchestrator serves HTTP_CALL). Only names listed under
  `workflow.http.secrets` resolve (see [HTTP calls](/guides/http-calls/)): a key
  `WORKFLOW_HTTP_SECRETS_PARTNER_TOKEN` in the Secret is what `${secret:PARTNER_TOKEN}` reaches.
- **Webhook gateway.** `transport: kafka` (the default) publishes on the destination's topic, which
  the orchestrator consumes. `transport: rest` hands events to an engine's
  `POST /workflow/api/events/{destination}` with `X-Api-Key`, which suits an embedded engine with
  `workflow.message-api.api-key`, not this chart's orchestrator (HTTP Basic); the chart refuses to
  render it without `webhookGateway.engineUrl` and an `existingSecret` holding `ENGINE_API_KEY`.
  With `ingress.enabled`, `/webhooks` on `ingress.host` routes to the gateway
  (`webhookGateway.exposeOnIngress`, `webhookGateway.ingressPath`). With `networkPolicy.enabled`,
  name your ingress controller in `webhookGateway.networkPolicyFrom` (NetworkPolicy `from` peers),
  or senders from outside the namespace are blocked.

**Upgrade / uninstall:**

```shell
helm upgrade ec charts/eventconductor --reuse-values --set orchestrator.replicas=3
helm uninstall ec
```

### The demo

`charts/eventconductor-demo/` deploys the seven services of the [demo](/guides/demos/) — shell,
gateway, users, content, control plane, booking and the AI agent — as ordinary applications that
participate in workflows. It brings no infrastructure of its own: it talks to the PostgreSQL,
Redpanda and orchestrator of an EventConductor release, so install that one first and point this
one at it.

```shell
helm install demo charts/eventconductor-demo \
  --set engine.postgresSecret=ec-postgres
```

The AI agent is the one service that needs something from you — a Claude key, without which it
cannot start at all. Create the Secret and name it:

```shell
kubectl create secret generic ec-demo-anthropic --from-literal=ANTHROPIC_API_KEY=sk-...
helm upgrade demo charts/eventconductor-demo \
  --reuse-values --set services.ia-agent-service.anthropicSecret=ec-demo-anthropic
```

Both charts install into whatever namespace you give them; the demo resolves the engine by service
name, so they have to share one.

## Choosing a mode

| Scenario | Recommended mode |
|---|---|
| Unit / integration tests | `workflow-embedded` + `memory` |
| Local development (no infra) | `workflow-embedded` + `memory` |
| Local development (H2, no infra) | `workflow-embedded` + `jpa` (H2) |
| Local development (with real DB) | `workflow-embedded` + `jpa` |
| Single-node production | `workflow-embedded` + `jpa` |
| Multi-node / Kubernetes | `kafka` + `jpa` |

### Headless vs. HTTP embedded

Both `embedded` variants support running without an HTTP server. Simply use `spring-boot-starter` instead of `spring-boot-starter-web` as your application's base dependency and omit `spring-ai-starter-mcp-server-webmvc`. Spring Boot will detect no servlet container on the classpath and start as a non-web application — the workflow engine runs fully in-process with no open port.

Working headless examples:
- `testbench/workflow-embedded-headless` — `embedded` + `memory`, no HTTP server
- `testbench/workflow-embedded-db-headless` — `embedded` + `jpa` (H2), no HTTP server; state survives restarts
