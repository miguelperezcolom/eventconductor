---
title: How EventConductor Is Tested
description: The test suites, the database × mode × worker-transport × security matrix, and the chaos campaign — what each layer checks and what it does not.
---

This page describes what is tested, where it runs, and what each layer cannot see. The results of each release's chaos campaign are on their own pages, starting with [2.53](/guides/quality/campaign-2-53/). How to run the campaign yourself is in [Running the Chaos Campaign](/guides/quality/running-the-chaos-campaign/).

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/FT4oKWuM4Lg" title="EventConductor deep dive · How EventConductor is tested" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 23 (2:14) · English, with English and Spanish subtitles</p>
</div>

## The layers

| Layer | Where | What it checks |
|---|---|---|
| Unit and module tests | every module, `mvn verify` (CI job *Build & test*) | Domain logic, parsers, the scheduler, security components. JaCoCo enforces each module's line-coverage floor, so a change that drops coverage fails the build. |
| Embedded end-to-end suite | `modules/workflow-e2e` | The engine in one JVM: every step type, compensation, timers, messages, updates, migration, operations. It runs on H2 in *Build & test* and again on real databases. |
| JPA suite on each database | CI jobs *JPA suite on mariadb / oracle* (PostgreSQL runs in *Build & test*) | The same end-to-end tests on the real database, with the schema built from the engine's own migrations for that vendor. |
| Embedded suite on MongoDB | CI job *Embedded suite on MongoDB* | The embedded engine with `workflow.persistence=mongo`. |
| Distributed suite | `modules/workflow-dist-e2e` (Testcontainers: Kafka, PostgreSQL) | Orchestrator and workers as separate processes over Kafka: the outbox relay, rebalances, dead letters, sharding. |
| Browser suite | `modules/workflow-ui-e2e` (Playwright) | The admin UI and the forms. |
| Examples and plugins | CI jobs for `examples/*`, the VS Code plugin and the Claude Code plugin | That the published examples build and run, and that the IDE integrations work. |
| Documentation | `AiReferenceExamplesTest` | Every YAML/JSON example in these docs is validated against the definition schema. |
| Chaos campaign | `modules/workflow-chaos`, CI workflows *Chaos smoke / nightly / soak* | The whole system under random faults, checked against a prediction of every process's outcome. See below. |
| Reliability and scale runs | `modules/workflow-benchmark` (Kubernetes) | Conservation and exactly-once at millions of processes on a real cluster. See [Reliability](/guides/reliability/) and [Performance](/guides/performance/). These are not run per release. |

## The chaos campaign

The test suites check one behaviour at a time. The campaign checks the assembled system while components fail. It starts real containers: engines, databases, three Kafka brokers, and workers on every transport. It drives a mixed workload, injects faults on a seeded schedule, waits for everything to settle, and then checks every process against what it should have become.

### The matrix

A **cell** is a deployment mode × a database:

| Mode | Databases | Engines |
|---|---|---|
| embedded (engine and workers in the application's JVM; remote workers over HTTP / SSE / gRPC) | H2 (one node), PostgreSQL, MariaDB, Oracle, MongoDB | 2 (1 on H2) |
| distributed (standalone orchestrators over Kafka) | PostgreSQL, MariaDB, Oracle | 2 |

MongoDB is embedded-only by design: the standalone orchestrator's admin UI needs JPA.

Every cell runs **every worker transport at the same time, on the same queues**, so a task goes to whichever worker asks first:

- in-process Java handlers (`worker-embedded`), embedded cells only;
- Kafka workers (the test worker), distributed cells only;
- HTTP long-poll, in Java (`worker-remote`) and in Python (the Python SDK);
- Server-Sent Events, in Java;
- gRPC, in Java (the engine's gRPC worker port).

The Python SDK only long-polls, so SSE and gRPC are covered by Java workers only. A cell fails if any of its transports completed no task.

With the security features switched on, a cell runs with:

- inbound message signature checks set to `enforce`;
- task assertions enforced by the workers;
- task signing keys shared by the replicas;
- bearer tokens from a real Keycloak 26;
- RFC 8693 token exchange for an on-behalf-of HTTP call.

This variant is named `<cell>-secure`. Its coverage for each release is on that release's report page.

### The workload

The workload has eighteen definitions (`modules/workflow-chaos/campaign/defs`), together covering every step type and the main features:

- linear flows with retries;
- sagas that compensate or fail to compensate;
- compensation fallbacks and step groups;
- CHOICE, FORK/JOIN, timers, messages and message timeouts;
- user tasks and HTTP calls;
- child processes and CONTINUE_AS_NEW;
- process updates and cancellation;
- fix-and-retry operations, both individual and batch;
- namespaces;
- PUBLISH_EVENT (distributed cells only).

Each started process carries a `TEST_CONFIG` that tells the workers what to do: how long to take, whether to fail, and how many attempts to fail first. The outcome of every process is therefore known before it starts.

### The faults

Faults are picked at random from the kinds that apply to the cell, with exponentially distributed gaps (12 s on average):

| Component | Faults |
|---|---|
| Engines | killed (down 3–20 s); frozen with `docker pause` (2–12 s) |
| Databases | killed; unreachable (network partition); 100–2000 ms latency; connections reset |
| Kafka brokers | one killed; one partitioned; latency on all of them |
| Workers | Python worker killed; Java worker killed while holding leases; frozen past its lease, so its late reply must be refused; connections reset mid-request or mid-stream; cut off, so long-polls fail and SSE/gRPC streams must reconnect; Kafka test worker killed |

Network faults go through Toxiproxy. Every database, broker and Java worker connection has its own proxy.

**Seeds.** The workload (which scenarios run, in what order, with what keys) and the fault schedule both derive from one seed. Rerunning a cell with the same seed replays the same workload and the same sequence of faults. Real timing still varies, so an interleaving bug may need a few runs to show again. The seed is printed at the start and written into the report.

### The invariants

After the load stops, the harness heals every fault, runs the batch fix-and-retry, and waits for every process to settle. Then it checks each one:

| | Invariant | What it guarantees |
|---|---|---|
| **R1** | No lost process | Every start the engine acknowledged exists afterwards. An acknowledged start is never lost to a crash, failover or partition. |
| **R2/R3** | Everything settles | No process is left running or pending after the drain. Nothing waits forever on a message, a lease or a timer that was lost. |
| **R4** | No step completed twice | No step execution completes more than once in a process (forEach items and their aggregate are counted apart). Retries, redeliveries and lease takeovers do not run a task's effect twice as far as the engine records it. |
| **R7** | Predicted outcome | Each process ends in exactly the status its `TEST_CONFIG` predicts: COMPLETED, ERROR, COMPENSATED, COMPENSATION_FAILED or CANCELLED. |
| **R7b / R7c** | Path | The steps that had to complete did (for example, the compensations of a failed saga). Those that must not did not (for example, nothing after the failure). |
| **D** | Nothing parked by a fault | No event the engines consumed went to the dead-letter topic. A park during a fault means an outage was taken for a defective event: the event is lost even if the process later recovers. |
| **T** | Every transport worked | Each worker transport in the cell completed tasks. |
| **F** | Per-feature checks | An HTTP call's output is mapped into the variables, and the target saw one idempotency key per process. CONTINUE_AS_NEW ends at the right count. Process updates are applied. A parent finishes after its child. In embedded cells, the in-process handler served its step. |

Warnings are reported but do not fail a cell. Examples: step executions still live under a terminal process, or no initiator recorded on an authenticated start in a cell without security.

### What it does not cover

- **Real clusters.** The campaign runs on one machine with Docker. Network faults are simulated with Toxiproxy, not real packet loss between nodes. Multi-node behaviour at scale is covered by the [reliability](/guides/reliability/) runs on Kubernetes, which are not repeated for every release.
- **Clock skew between nodes.** The containers share the host's clock.
- **Effects outside the engine.** R4 is about what the engine records. A worker whose side effect lands and whose reply is then lost will run again on retry. That is at-least-once delivery, as documented in [Workers](/guides/workers/). The HTTP target counts idempotency keys to show that the engine sends the same key on a retry.
- **Volume.** The volume each campaign reached is stated on its report page. It is a laptop or a CI runner, not a capacity test.
