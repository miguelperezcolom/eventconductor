---
title: Why you can trust it
description: What EventConductor guarantees, how that is tested by breaking it on purpose, what the measurements say, and what has not been proven yet.
---

An engine that runs your processes is only worth using if **the work it accepts gets finished**. This page brings together what
backs that up, and it says just as clearly what is not proven yet.

## What it guarantees

- **An accepted process is not lost.** Once the engine has accepted it, it is in your database or in Kafka, and it goes
  on after a restart. (Not with `workflow.persistence=memory`, which keeps nothing and is for tests and demos.)
- **The engine advances each step once.** A repeated event changes nothing.
- **What cannot be handled is kept in sight.** It goes to the `dead-letter` topic with its reason. It does not disappear.
- **A failed saga is undone**, in reverse order.

One thing depends on you: **a task can reach your worker more than once**, for example when the worker dies just before
answering. Its effects have to be safe to repeat, and each task brings a key for that. See [Workers](/guides/workers/).

How it works inside is in [Reliability](/guides/reliability/).

## Broken on purpose, every day

The chaos campaign runs a real installation, starts processes of 20 kinds without a pause, and breaks things while they run:

- it kills or freezes engine nodes, workers, and the database;
- it cuts connections, makes the network slow, and splits it;
- it does so in embedded mode and with Kafka, on PostgreSQL, MariaDB, Oracle, MongoDB and H2, and also with the security on.

Then it stops the faults, waits, and **looks at every single process**: that it is there, that it ended the way its kind has to end,
that no step was completed twice, that nothing is still half done, and that nothing went to `dead-letter`.

It runs every night, before every release, and all day long as a continuous load. In the first four rounds of that
continuous load, on 29 and 30 December 2026:

| | |
|---|---|
| Installations tested | 40, of 20 minutes of faults each |
| Faults | 2,102 |
| Processes accepted | 110,649 |
| Lost | **0** |
| Checks that failed | 1, a mistake of the campaign itself: it took "recorded" for "applied" when it updated a process |

**These tests do find faults, and that is what they are for.** The faults found in the engine are fixed and
listed in the [changelog](https://github.com/miguelperezcolom/eventconductor/blob/main/CHANGELOG.md). The runs are public, the
failed ones included: [every night](https://github.com/miguelperezcolom/eventconductor/actions/workflows/chaos-nightly.yml) and
[the continuous load](https://github.com/miguelperezcolom/eventconductor/actions/workflows/chaos-continuous.yml).

### Repeat it yourself

You need Docker, Java 21, Maven and Python 3. From the root of the repository:

```bash
scripts/chaos/run.sh --cell kafka-postgres --seed 7 --duration 20 --rate 2
```

[Running the chaos campaign](/guides/quality/running-the-chaos-campaign/) has the rest of the options, and [How
EventConductor is tested](/guides/quality/how-eventconductor-is-tested/) the other suites. The seed decides the faults and their order, so a run that failed can be tried again with the same ones. The cells are
`embedded-` or `kafka-` followed by the database, and `-secure` at the end turns the security on.

## Under heavy load

On 30 December 2026 it was measured on rented servers, with 1 to 8 shards, often pushed beyond what they could take:

- **8,131,568 processes accepted, and all of them present** in the databases afterwards. In 15 of those runs every step was
  checked too: none was done twice.
- **It grows by adding shards.** 8 shards advanced 5,545 steps per second for 10 minutes, twice as much as 4.
- **Too much load makes it slower, and loses nothing.** The work waits in the queue and is finished when the load goes down.
- **With 480,000 finished processes already stored**, one shard kept the same rate as an empty one, with longer response times.

The curves, the method and the scripts are in [Performance](/guides/performance/#scaling-measured).

## What is not proven yet

- **Months of continuous use.** The continuous load started on 29 December 2026. Until it has run for weeks without a
  fault of the engine, we will not call it proven over time.
- **More than 8 shards.** Beyond that there are calculations, not measurements.
- **Very heavy traffic of external messages in a sharded fleet.** Every shard reads every message, so that part does not
  grow by adding shards.
- **H2 in production.** It is for development and demos: see [Deployment modes](/guides/deployment-modes/).
- **Losing a whole data centre.** That depends on how you replicate your database and Kafka, and we have not tested it.
- **Your processes and your workers.** Test them with your own load before you depend on them:
  [Testing workflows](/guides/testing-workflows/) and [Tuning for throughput](/guides/tuning/).

## How to start

Begin with a process that is not critical, watch [these metrics](/guides/reliability/#what-to-watch-in-production), and go on from
there. Keep your database and Kafka on durable, replicated storage: every guarantee on this page rests on them.
