---
title: Chaos Campaign — 2.53
description: What the pre-2.53 chaos campaign ran, what it found, what was fixed before the release, and what it does not cover.
---

This is the report of the chaos campaign run before 2.53. It ran on one laptop with Docker, on `main` with the fixes listed below. What the campaign is and what its invariants mean are covered in [How EventConductor Is Tested](/guides/quality/how-eventconductor-is-tested/). [Running the Chaos Campaign](/guides/quality/running-the-chaos-campaign/) shows how to repeat any of it from a seed.

## The matrix

Each faulted cell ran 8 minutes of load at 2 process starts per second (960 processes), with faults on, then drained for up to 10 minutes and was reconciled. The final run used seed 53 for every cell, on `main` with every fix below, so each cell can be replayed. Earlier seeds (11, 12, 32, 34) found most of the bugs.

| Cell | Result (seed 53) | Faults injected | Transports that completed tasks |
|---|---|---|---|
| embedded-h2 | PASS | 17 | Python long-poll, Java long-poll, Java SSE, Java gRPC, in-process |
| embedded-postgres | PASS | 20 | all five |
| embedded-mariadb | PASS | 20 | all five |
| embedded-oracle | PASS, after [#856](https://github.com/miguelperezcolom/eventconductor/pull/856) | 20 | all five |
| embedded-mongo | PASS, after [#857](https://github.com/miguelperezcolom/eventconductor/pull/857) | 20 | all five |
| kafka-postgres | PASS | 17 | Kafka, Python long-poll, Java long-poll, Java SSE, Java gRPC |
| kafka-mariadb | PASS, after [#863](https://github.com/miguelperezcolom/eventconductor/pull/863) and [#866](https://github.com/miguelperezcolom/eventconductor/pull/866) | 17 | all five |
| kafka-oracle | PASS | 17 | all five |
| embedded-postgres-secure | PASS, after [#861](https://github.com/miguelperezcolom/eventconductor/pull/861) | 20 | all five |
| kafka-postgres-secure | PASS, after [#860](https://github.com/miguelperezcolom/eventconductor/pull/860), [#862](https://github.com/miguelperezcolom/eventconductor/pull/862) and [#866](https://github.com/miguelperezcolom/eventconductor/pull/866) | 17 | all five |

The first seed-53 run had two failures: kafka-mariadb and kafka-postgres-secure, each with 7 processes in ERROR that should have COMPLETED. Every one of them was a step whose retry a Kafka test worker dropped. The worker had remembered the cancellation of the attempt that timed out and applied it to the retry ([#866](https://github.com/miguelperezcolom/eventconductor/pull/866)). Both cells passed when rerun on `main` with the fix. The same seed-53 run first failed embedded-h2 the same way. That turned out to be a compensation with `retries` that was never retried ([#865](https://github.com/miguelperezcolom/eventconductor/pull/865)).

The `-secure` cells run with these settings:

- inbound commands enforced (`workflow.security.inbound.mode=enforce`);
- the engines' signing keys shared across replicas;
- task assertions enforced on the Java workers and verified with PyJWT on the Python worker;
- the Kafka test workers signing their replies;
- bearer-token starts verified against a Keycloak 26.4 container;
- `HTTP_CALL` steps with `auth: on-behalf-of` exchanging the engine's initiator token at that Keycloak for a token for `orders-api`.

The target service records the token it receives. The reconciler checks that the token was issued by the realm, is for `orders-api`, and is alice's.

The faults, drawn per seed with exponential gaps:

- engines killed and paused;
- the database killed, partitioned, and given latency and connection resets;
- Kafka brokers killed, partitioned and slowed;
- Kafka test workers killed;
- Java workers killed and frozen while holding leases;
- connections between remote workers and the engine dropped mid-task (Toxiproxy `reset_peer`) or cut.

Before the faulted runs, each cell passed a short run without faults.

## Volume

| Run | Processes | Duration | Deployment |
|---|---|---|---|
| Matrix, per cell | 960 | 8 min load + drain | 2 engines (1 on H2), 3 Kafka brokers in Kafka cells |
| Soak | 14,400 (14,398 acknowledged) | 60 min load at 4 per second, 3 min drain | kafka-postgres, 3 orchestrators, 3 brokers, 3 test workers, every transport, 155 faults: every kind in the list above |

The soak passed every invariant with seed 21. Two earlier soaks at 6 per second found [#871](https://github.com/miguelperezcolom/eventconductor/pull/871) and [#875](https://github.com/miguelperezcolom/eventconductor/pull/875). At that rate, under this fault density, one laptop also saturated. Events waited minutes in the queues, and steps timed out while they waited, which is what their timeout says should happen. That is a capacity limit of the machine, not a correctness failure, so the soak runs at 4 per second.

This measures correctness under faults, not capacity. Throughput on a cluster is in [Performance](/guides/performance/).

## Bugs found and fixed before 2.53

| PR | What failed | Cause |
|---|---|---|
| [#849](https://github.com/miguelperezcolom/eventconductor/pull/849) | HTTP and Python workers got 401 from the standalone orchestrator | The filter chain did not let a valid worker key through to the worker API |
| [#854](https://github.com/miguelperezcolom/eventconductor/pull/854) | A second replica crashed on boot against an empty database | Two replicas ran Flyway at the same time; the loser now waits and retries |
| [#856](https://github.com/miguelperezcolom/eventconductor/pull/856) | On Oracle, every process stayed PENDING forever | Without `EXECUTE` on `DBMS_LOCK` every lock failed in silence; the engine now refuses to start and names the grant |
| [#857](https://github.com/miguelperezcolom/eventconductor/pull/857) | On MongoDB, acknowledged processes were lost after the database was killed | The driver's default `w:1` without journal; the engine now writes with `w:majority, j:true` unless the connection string says otherwise |
| [#858](https://github.com/miguelperezcolom/eventconductor/pull/858) | After broker faults, an orchestrator never became ready again, with 80k log lines a minute | An unused Kafka Streams dependency's health check hung against `localhost:9092`, holding every health request |
| [#860](https://github.com/miguelperezcolom/eventconductor/pull/860) | With security on, every remote worker refused every task, in kafka mode only | The standalone orchestrator put the engine's JWKS behind HTTP Basic, so no worker could verify task assertions |
| [#861](https://github.com/miguelperezcolom/eventconductor/pull/861) | Every on-behalf-of call failed against Keycloak | Keycloak refuses a subject token without a `typ` claim; the Keycloak guide was also wrong on three points |
| [#862](https://github.com/miguelperezcolom/eventconductor/pull/862) | Every on-behalf-of call failed in kafka mode | The orchestrator's built-in workers did not use the engine's token exchange |
| [#863](https://github.com/miguelperezcolom/eventconductor/pull/863) | On MariaDB, a CONTINUE_AS_NEW process stayed RUNNING forever, its event on the dead-letter topic | A deadlock rolled the transaction back mid-batch. The next statement failed on a duplicate key, and that error was taken for a defective event. A deadlock anywhere in the chain is now retried |
| [#864](https://github.com/miguelperezcolom/eventconductor/pull/864) | While the database was killed, a message and a step status went to the dead-letter topic | HikariCP's stand-in for an evicted connection throws "Connection is closed" with no SQLState, which was not recognised as an outage |
| [#865](https://github.com/miguelperezcolom/eventconductor/pull/865) | A saga whose compensation declared `retries` ended ERROR instead of COMPENSATION_FAILED, or never finished | The retry was released back to CREATED, but only the step-over could dispatch it, and the step-over starts nothing while a process is failed. A compensation has no way in of its own |
| [#866](https://github.com/miguelperezcolom/eventconductor/pull/866) | On kafka cells, a step that timed out and was retried could end in ERROR without its retry ever running | The cancellation of the attempt that timed out was remembered by step execution id. When it reached a Kafka worker that was not running that attempt, the worker later dropped the retry, which has the same id. The cancellation now names its attempt. This affected every Kafka worker (`worker-kafka`), not only the test worker |
| [#871](https://github.com/miguelperezcolom/eventconductor/pull/871) | In the soak, 5 of 21,600 processes started through the API stayed PENDING forever, with every step CREATED | The process row and the outbox row of its `ProcessCreated` event were written without a transaction around them. A database fault between the two left a process with nothing to drive it, and a retried start returned that stuck process. They now commit together, for steps as well |
| [#875](https://github.com/miguelperezcolom/eventconductor/pull/875) | In the soak, a cancel and a manual completion were parked on the dead-letter topic during a broker outage | Both publish to the downstream topic from inside their handler. A binding that could not be created while the brokers were away, or a send the broker refused, was classified as a defective event instead of a retryable one |

Three flaky tests were made deterministic along the way: [#848](https://github.com/miguelperezcolom/eventconductor/pull/848) and [#859](https://github.com/miguelperezcolom/eventconductor/pull/859).

Bugs in the harness itself, found and fixed, did not count against the engine:

- the Kafka test workers counted retries per replica;
- one driver thread could not keep up at soak volume, so messages arrived after their wait had timed out;
- an approval was sent after an address change whose answer was lost;
- a 2xx with a non-JSON body was taken for a connection failure and sent again;
- updates reused an idempotency key after a 409;
- not-yet-dispatched (`CREATED`) steps were counted as in flight;
- H2 ran with its default write delay;
- the Oracle container lacked the `DBMS_LOCK` grant;
- a start retried after its answer was lost got a 409 for its own business key. The process existed, but it dropped out of the reconciliation (81 processes in one kafka-mariadb run). The driver now adopts it by its key.

One warning is classified as harmless. A process that ends in `ERROR` keeps the steps laid out after the failure in `CREATED`. They were never dispatched, and a retry resumes from them.

## Known limits

- **MongoDB is embedded-only.** The distributed mode needs one relational transaction per command. There is no `kafka-mongo` cell.
- **H2 loses acknowledged commits on a hard kill with its default write delay.** The campaign runs H2 with `WRITE_DELAY=0`. H2 is for development, not production.
- **The Kafka test worker can lose a task when it is killed.** The test worker (`apps/worker-standalone-app`) consumes with a reactive function. The Kafka binder commits a record's offset when the record is handed to the function, not when the reply is sent. A test worker killed between reporting `RUNNING` and replying loses that task, and a step with no `timeout` stays `RUNNING`. The soak showed this three times, each within a second of a `kill-testworker`. The campaign gives steps served by the test worker a 60 s `timeout` and at least one retry, which is the setting a production step should have anyway. `worker-kafka`, the SDK for real workers, replies before it commits and is not affected. Making the test worker at-least-once costs it its concurrency model; that is left as a decision for after 2.53.
- **The Python SDK has long-poll only.** It has no SSE or gRPC client, so those transports are covered by the Java workers.
- **Users who already exist in Keycloak need a link for token exchange.** See [Security defaults](/guides/security-defaults/). The campaign links alice to the engine's identity provider.
- **One machine.** Network faults are simulated with Toxiproxy. All containers share one clock, so clock skew is not tested.

## Residual risks

- **Duration.** The soak ran for one hour. Faults that need longer to show up, such as leaks or slow drift, are not covered. The weekly CI soak repeats it with a new seed.
- **Seeds.** The matrix ran one faulted seed per cell. The nightly CI run uses a new seed every night and opens an issue with the seed on failure.
- **Effects outside the engine.** At-least-once delivery means a worker can run a task twice when its reply is lost. The campaign shows the engine sends the same idempotency key on a retry. Whether the target honours it is up to the target.
