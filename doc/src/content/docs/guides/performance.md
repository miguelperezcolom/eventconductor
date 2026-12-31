---
title: Performance
description: What the engine costs per transition, why process instances per second is the wrong unit, and how to measure both yourself.
---

Most workflow-engine benchmarks answer a question nobody has: *how many process instances per
second can the engine start when the work is a no-op?* In any real deployment the answer is bounded
by what your workers can get through, not by the engine — so that figure mostly describes the load
generator.

The question worth answering is narrower: **what does the engine add per transition?**

## The unit: a transition, not a process instance

A **transition** is one step advanced by the engine: an outbox write, a relay, a dispatch to a
worker, the worker's reply, and the resulting status change consumed to decide what happens next.
Everything the engine does, it does once per transition. So it is the unit in which the engine's
cost and the engine's capacity are the same measurement read in two directions — **milliseconds per
transition**, and **transitions per second**. (An *N*-step process is *N* transitions, of which
*N−1* have their cost directly measurable: the first step has no preceding step to time the gap
from.)

**`START` and `END` are transitions.** They run no worker, but the engine writes a step execution,
publishes it and decides what follows, exactly as it does for an `ACTION` — so the benchmark
definition used throughout this page, three worker steps between a `START` and an `END`, is **five
transitions per process**, not three. Worth knowing before carrying any figure here across to an
engine that counts its unit differently.

Process instances per second is not a property of the engine, and this page reports it only with
the caveat attached. Three reasons:

- **It scales with the definition, not the engine.** A twelve-step saga reports a quarter of the
  PI/s a three-step definition does, with nothing about the engine having changed.
- **Waiting breaks it entirely.** A `USER_TASK` that sits with a human for three days, or a `TIMER`
  that waits until month-end, costs the engine two transitions while occupying a process instance
  for days. Any PI/s figure over a workload containing them is measuring the humans.
- **Over a mixed workload it is an average of unlike things.** A number aggregated over several
  definitions moves when the mix moves, which is a change in the load, not in the engine.

The harness therefore counts steps and processes out of the database rather than assuming either,
leads with transitions/s, and prints the measured steps-per-process next to any PI/s it reports. If
you see a PI/s figure anywhere without that ratio beside it — including in the comparisons other
engines publish — it is not a number you can carry across to your own workload.

## Engine cost per transition

Measure the gap between one step finishing and the next starting. Everything in that window is
engine work — writing the transition, publishing it, routing it, dispatching the next task — and
none of it is worker time, so unlike throughput it does not move when the workers get faster or
slower.

On a developer machine (Apple M3 Max), PostgreSQL and Kafka in containers, two orchestrator pods,
paced at **200 transitions per second** (40 process instances/s of the five-transition benchmark
definition), over 6,000 measured transitions:

| | per transition |
|---|---|
| p50 | 7.7 ms |
| p95 | 11.7 ms |
| p99 | 14.1 ms |
| max | 23.5 ms |

Roughly a couple of milliseconds of that is broker round trips; the rest is the write and the
dispatch. Reproduce it with the harness in `modules/workflow-benchmark` — see its README — and read
the caveats there before quoting any number from it.

### What synchronous producer sends cost

The engine waits for the broker to acknowledge each publish before treating it as delivered,
because the transactional outbox is only transactional if a failed delivery can be detected — see
[Reliability](/guides/reliability/). That is a round trip per message on the relay thread, so it is
fair to ask what it costs. Measured both ways on the same machine:

| | p50 | p95 | p99 | max throughput |
|---|---|---|---|---|
| Synchronous (the default) | 7.7 ms | 11.7 ms | 14.1 ms | ~466 transitions/s |
| Asynchronous | 7.1 ms | 11.1 ms | 13.4 ms | ~488 transitions/s |

(Both drove the five-transition benchmark definition, so those are 93.2 and 97.5 process
instances/s — the same measurement in the unit that depends on the definition.)

**0.6 ms per transition and 4.4% of peak throughput**, to stop silently losing messages whenever
the broker blinks. Turning it off is `spring.cloud.stream.kafka.default.producer.sync=false`, and
it should be a considered decision rather than a tuning reflex.

One oddity worth recording rather than explaining away: the synchronous run reports *fewer*
database commits per transition (4.2 against 6.6 at 200 transitions/s), and the gap nearly vanishes
under saturation (3.0 against 3.3). The likely reason is that `xact_commit` counts implicit transactions,
so it is measuring the relay's empty polls: a slower pass means fewer of them, and under saturation
there are no empty passes either way. That is a hypothesis consistent with both measurements, not a
verified finding.

## Two ways to measure this wrong

**Unpaced load.** Fire everything at once and the pipeline saturates; from then on the gap between
steps is time spent queueing behind the backlog. The same setup that reports **7.7 ms** paced at 200
transitions/s reports **1,828 ms** unpaced — and 99.6 ms merely at 500 transitions/s, which is close
enough to saturation on this machine to be mostly queueing already. That is a measure of how deep the queue
got, not of what a transition costs. Pace the load below saturation, or report the number as what
it is.

**Everything on one machine.** Pods, broker, database and load generator sharing a laptop measure
the laptop. That is fine for comparing one build against another and it is not a scalability claim.
The harness prints this caveat itself on any run where the roles are not split across hosts.

## Where the ceiling actually is

**When the engine is well sized, the database of the shard fills up first.** That is what the [scaling test](#scaling-measured)
below shows. Before that point, with few threads or few partitions, nothing is busy and yet it goes no faster: a transition is a chain of short
waits (a commit, a trip through Kafka, the worker's answer), so what is missing is more processes advancing at once.

`throughput = processes in flight ÷ time per transition`

Those waits are not waste. They are what makes each transition durable, ordered and done once (see
[Reliability](/guides/reliability/)). So there are three things to do, in this order:

1. **Create the schema with the migrations.** One built by `ddl-auto` alone has no indexes, and every search reads the
   whole table. See [Deployment Modes](/guides/deployment-modes/).
2. **Raise threads, partitions and connections together**, until the database is the part that is busy. The values to start
   from, and what to look at, are in [Tuning for throughput](/guides/tuning/).
3. **Add shards** when that database is full.

`workflow.consumer.process-parallelism` above 1 lets a node work on several processes of the same batch at once. It helps only
when a node has few partitions. Keep it below `DB_POOL_SIZE`: each process uses a connection, and at times two.

## Scaling, measured

**The question is not how much EventConductor can take, but how much you need.** An installation grows by adding
shards, equal blocks of one database and its engine nodes, and each one brings its own capacity. So sizing it is a
division: what you need at your busiest hour, by what one block gives on your machines, with some room to spare.
This section shows that growth measured up to 8 shards. For more than that, see
[Growing to very large numbers](#growing-to-very-large-numbers).

Measured on 30 December 2026 with EventConductor 2.63.1 (the point of 8 shards, with 2.63.0), on rented cloud servers created for the test and
deleted afterwards. What to take from it is the **shape** of the curves. The absolute figures belong to these
machines: with other processors, disks or memory they will be different.

**How each point was measured.** The arrival rate is constant, never a burst. We look for the highest rate in
8 % steps of one minute, and then hold it for **10 minutes**. It counts only if the backlog grows by less than
1 % of the arrivals and 95 % of the simple processes finish within 10 seconds. After every point, a separate
program compares what Kafka accepted with what the databases hold: no process lost, none repeated, none on two
shards. The load is a mix of sagas (some of them made to fail and compensate), three-task processes, fan-outs,
timers and child processes: 5.56 transitions per process on average.

### Adding shards

Each shard is the same block: one PostgreSQL on 4 dedicated cores, and two engine nodes of 4 cores.

```mermaid
flowchart LR
  subgraph S[One shard: the block that is repeated]
    direction LR
    E1[Engine node<br/>4 cores] --- DB[(PostgreSQL<br/>4 cores)]
    E2[Engine node<br/>4 cores] --- DB
  end
  S <-->|topics of this shard| K[[Kafka]]
  K <--> W[Workers]
```

And this is the whole installation. Inside the boxes on the left, everything is private to a shard. On the right is
all that the shards share:

```mermaid
flowchart LR
  C[New processes] --> K
  subgraph SH[Shards: add as many as you need]
    direction TB
    S0[Shard 0<br/>2 nodes + database]
    S1[Shard 1<br/>2 nodes + database]
    SN[Shard N<br/>2 nodes + database]
  end
  subgraph CO[Shared by all the shards]
    direction TB
    K[[Kafka<br/>3 brokers, 8 cores each]]
    P[Projector] --> I[(Process index<br/>4 cores)]
  end
  S0 & S1 & SN <--> K
  K --> P
```

![Transitions per second held with 1, 2, 4 and 8 shards, next to a line of perfect growth](../../../assets/scaling/scaling-shards.svg)

| Shards | Transitions/s | Processes/s | Times one shard | Efficiency | Simple process, p50 / p95 | Processes checked |
|---|---|---|---|---|---|---|
| 1 | 989 | 178 | 1.00× | 100 % | 3.6 s / 9.0 s | 107,400 of 107,400 |
| 2 | 1,719 | 309 | 1.74× | 87 % | 1.2 s / 3.4 s | 185,401 of 185,401 |
| 4 | 2,704 | 486 | 2.73× | 68 % | 2.4 s / 4.5 s | 292,200 of 292,200 |
| 8 | 5,545 | 997 | 5.61× | 70 % | 1.5 s / 3.4 s | 597,600 of 597,600 |

**The growth goes on: from 4 to 8 shards the throughput doubles.** Eight shards advance 5,545 transitions per second,
5.6 times what one does, and none of the 597,600 processes of that run was lost.

![Average CPU of the shard databases, the engine nodes, Kafka and the shared index with 1, 2, 4 and 8 shards](../../../assets/scaling/scaling-cpu.svg)

What fills up is the database of each shard, which is the part every new shard brings with it. What all the
shards share stays far from its limit: with 8 shards, the three Kafka brokers averaged 42 % of their CPU,
and the database of the [process index](/guides/process-index/) 16 %.

#### Why it is not a perfectly straight line

Two things separate the measured line from the perfect one:

- **The slowest shard sets the pace.** New processes are spread evenly, so every shard gets the same share, whatever it
  can take. When one of them runs on a slower machine, its queue grows first, while the others still have room. The more
  shards there are, the more likely it is that one is slower. It happened here: rented machines of the same type are not
  all alike, and one of the four databases was at 89 % of its CPU while the other three were at 66-69 %. On its own, that
  shard did not hold 131 processes per second; the one measured as "1 shard" held 179.
- **The shared parts cost something.** Kafka and the process index do more work with every shard. In this test it is a
  small part, because both are far from full.

What matters when you plan is **how the efficiency evolves**: the throughput of N shards, divided by N times that of one.
Here it is 87 % with 2 shards, 68 % with 4 and 70 % with 8. If something shared were filling up, it would fall further with every step. As long as it stays level, adding
the next shard gives about as much as the previous one did.

So, to plan:

1. Measure **one** shard on your own machines, with your own processes.
2. Count on **70 %** of that for each shard you add. If you can measure your slowest machine, multiply by what it gives instead.
3. Run at about 70 % of the result, to leave room for peaks.
4. **Use identical machines**, and watch the queue and the CPU **of each shard**, not the average: the average hides
   the slow one.

### Adding nodes to one shard

![Transitions per second held by one shard with 1, 2, 4 and 8 engine nodes](../../../assets/scaling/scaling-nodes.svg)

With this database, the second node adds a lot and the rest add nothing: the database is full, and more nodes only make it
work harder. These four points ran on machines of the same type, but not
on the same ones, and with 2.63.0. That is why the one of 2 nodes is not the same as in the table of shards.

**Making the block bigger helps less than adding another one.** With a database of 8 cores instead of 4:

| Block | Processes/s | Transitions/s | Simple process, p50 / p95 |
|---|---|---|---|
| 4-core database, 2 nodes | 179 | 989 | 3.6 s / 9.0 s |
| 8-core database, 2 nodes | 143 | 796 | 0.8 s / 1.8 s |
| 8-core database, 4 nodes | 191 | 1,064 | 1.4 s / 4.4 s |

With 2 nodes, neither the big database nor the nodes were busy: too few processes were advancing at once. With 4 it held more, but far
from twice as much. The disk of that machine was also slower, about half the writes per second.

### How full to run it

![Duration of a three-task process as the arrival rate of one shard grows](../../../assets/scaling/scaling-latency.svg)

A process takes longer as its shard fills up, well before anything is lost. Plan for about **70 % of the highest
rate you measure**: that leaves room for peaks, and for a node that restarts.

### What this test does not cover

- More than 8 shards. Anything beyond is an estimate.
- Heavy traffic of external messages. Every shard reads every message, so that part does not divide by adding
  shards. See [message correlation](#the-one-part-that-did-not-scale-message-correlation).
- The placement of business keys. The load generator writes to the topic of each shard directly, without the
  router that [claims the key](/guides/sharding/#placement-the-part-that-is-easy-to-get-wrong).
- Weeks of accumulated history: the databases started empty. One shard that already held 480,000 processes kept the
  same rate as an empty one, 125 processes per second for 10 minutes, with longer response times: 4.7 seconds instead of 2.2 for 95 % of
  the simple processes.
- Your workers. These ones answer in 5 ms.

The scripts, the raw results and the steps to repeat it are in
[`modules/workflow-benchmark/hetzner`](https://github.com/miguelperezcolom/eventconductor/tree/main/modules/workflow-benchmark/hetzner).

## Growing to very large numbers

Count in transitions: processes per day × steps per process, spread over your busiest hour. Then climb only as far
as you need.

| Step | What you add | How far it goes |
|---|---|---|
| 1. A bigger shard | Cores, memory and a faster disk for the database, and nodes to match | What one database can write |
| 2. More [shards](/guides/sharding/) | Identical blocks: a database and its nodes | What the shared parts can take: Kafka, the process index and external messages |
| 3. Stronger shared parts | Kafka brokers, and a bigger machine for the index | Until the index, which is one database, is full |
| 4. **Several EventConductors** | Another complete installation, sharded or not | **No common ceiling: they share nothing** |

### Several independent installations

An installation is an engine with its own databases, its own Kafka (or at least its own topics) and its own
console. Two of them have nothing in common, so the tenth adds as much as the first. Each one can be sharded or
not, and they do not have to be the same size.

```mermaid
flowchart TB
  R{Which installation?<br/>by country, customer, brand...}
  R --> A
  R --> B
  R --> C
  subgraph A[EC one: a single database]
    A1[Engine nodes] --- A2[(Database)]
    A1 --- A3[[Kafka]]
  end
  subgraph B[EC two: sharded]
    B1[Shard 0] --- B3[[Kafka]]
    B2[Shard 1] --- B3
    B4[Shard 2] --- B3
    B3 --- B5[(Index)]
  end
  subgraph C[EC three: sharded]
    C1[Shard 0] --- C3[[Kafka]]
    C2[Shard 1] --- C3
    C3 --- C4[(Index)]
  end
```

The only thing to decide is **which installation each process goes to**, and whoever creates the process decides it: by
country, by customer, by load or by any other criterion, and it can be a different one each time. What matters is to remember the choice:
a creation that is retried, and the messages for that process, have to go to the same installation. Besides capacity, it contains failures: when one installation is down, the others carry on.

What you give up is everything an installation knows about itself:

- **Uniqueness of the business key.** The same key in two installations is two processes. Send a key always to the
  same one.
- **Locks and [flow control](/guides/flow-control/)** hold inside one installation.
- **Messages and child processes** do not cross. To start or wake something in another installation, call
  [its API](/reference/processes-rest-api/) or publish to its topics.
- **The listing.** Each console shows its own processes.
- **Upgrades** are done one installation at a time, which is also an advantage: you can try a version on one of them first.

### Operating them as one

:::note[Planned, not available yet]
Today each installation has its own console. What follows is the design we have agreed for a common one.
:::

The console of several installations is the same idea as the [process index](/guides/process-index/), one level up: a
database of its own, projected from the events of every installation, answers **searches and listings**; the
**detail and the operations** (cancel, pause, retry…) go to the installation that owns the process.

```mermaid
flowchart LR
  A[EC one] -->|status events| P[Projector]
  B[EC two, sharded] -->|status events| P
  C[EC three] -->|status events| P
  P --> D[(Console database)]
  D --> U[Search and list]
  U -->|detail and operations| R[The EC that owns the process]
```

That database is not a new ceiling for the engines: it is not on their path. If it is behind or down, processes
go on running and only the list is late. The full design is in
[`doc/design/fleet-console.md`](https://github.com/miguelperezcolom/eventconductor/blob/main/doc/design/fleet-console.md).

### A worked example

Say you need **20 million processes a day**, of 6 steps each, and that a quarter of them arrive in the two busiest hours.

| | |
|---|---|
| Processes per second at the busiest time | 20,000,000 × 25 % ÷ 7,200 s = **694** |
| Transitions per second | 694 × 6 = **4,167** |
| What one shard gives (measured here; yours will differ) | 989 |
| What each shard adds, at 70 % | 692 |
| What to load it with, at 70 % of that | 485 |
| Shards | 4,167 ÷ 485 = 8.6, so **9** |

Up to 8 shards this is close to what was measured. A figure ten times larger is only a calculation: 86 shards, which no
test here has reached. Kafka and the process index would have to grow long before that, or the load be divided among
[several installations](#several-independent-installations).

## Scaling past one database

By default EventConductor keeps its state in one shared relational database, and the write ceiling is
**your database's, not the engine's**: the engine adds no ceiling of its own above what your database
and your workers can do — and you can verify that on your own hardware, in an afternoon, with the
harness in this repository. Numbers you can reproduce are worth more than numbers you cannot.

For a long time that single database was also the hard limit — the honest thing to concede against
Zeebe (a partitioned log, no database in the hot path) and Temporal (storage sharded horizontally).
**It no longer is.** [Sharding](/reference/configuration/#sharding-advanced-opt-in) runs the engine as
**N shared-nothing shards**, each a full stack with its own database, so writes scale horizontally with
the shard count — the same shard-your-storage principle Temporal uses. It falls out of the design
almost for free: a process is keyed to a partition and lives entirely on one shard, so shards never
coordinate.

This is measured, not just argued. On the same dedicated-vCPU cluster, holding the *total* compute
fixed and only varying how it is split, a single pipeline saturated around 90 PI/s of the mixed suite
while two shards absorbed everything the load generator could produce — past 115 — without saturating
at all. The ratio is the finding, and it is what the unit change leaves untouched.
The reason is exactly the ceiling above: a single pipeline is latency-bound, and a second shard is a
second independent pipeline — its own database, outbox relay, topics and consumer group — so it adds
in-flight capacity that tuning one pipeline cannot buy, no matter how idle its resources look.

Two properties make it practical rather than a rewrite:

- **Opt-in and config-only.** A shard is the stock engine re-pointed by config (`workflow.sharding.*`,
  off by default); a single-database deployment is unchanged and never touches any of it.
- **Elastic, without migration.** Shards are added and removed **hot**. Because a process is transient,
  rebalancing is by *draining* — a new shard takes new work, a removed one finishes what it holds and
  then leaves — so there is no reshard and no data copy. (See the elastic-sharding design in the
  benchmark module.)

So the ceiling is what you provision: one database's throughput, or N of them. What stays constant is
that the engine adds nothing on top — a claim the harness lets you check either way.

### The one part that did not scale: message correlation

Sharding scales transitions, but message delivery had a piece that did not. A `MessageReceived`
carries a name and a correlation key, not a shard, so the shard that can answer it is not derivable
from the sender; the message was **broadcast** to every shard, and each shard ran an indexed
correlation query against its own waiting steps to find out. With **S** shards and **M** messages,
that is **S × M** queries — and the per-shard cost is the *full* message rate **M**, no matter how
many shards you add. Adding shards scaled the transitions but not the correlation load, so a
message-heavy workload kept the one query stream that would not divide.

[Message routing](/reference/configuration/#sharding-advanced-opt-in)
(`workflow.sharding.message-routing.enabled`, off by default) narrows that fan-out.

:::caution[Experimental]
Message routing is **experimental**. It has a case in which a message misses a step that a broadcast
would have reached, described in [Reliability](/guides/reliability/#sharded-message-routing-is-experimental).
Leave it off unless the correlation queries are what limits your fleet and that case cannot happen in
your workflows.
:::

As a step starts waiting it writes its `(name, key) → shard` into a **shared subscription table**. The
router looks the message up there and sends it only to the shard(s) waiting for it; a message no shard is
subscribed to is broadcast, as without routing. The busiest-shard query count for **M = 100,000** messages:

| shards | broadcast (routing off) | routed via subscriptions |
|---|---|---|
| 2 | 100,000/shard — 200,000 total | ~50,000/shard — 100,000 total |
| 4 | 100,000/shard — 400,000 total | ~25,000/shard — 100,000 total |
| 8 | 100,000/shard — 800,000 total | ~12,500/shard — 100,000 total |

The total stays at **M** and the per-shard query load is **M / S**: it halves every time the shard count
doubles. What it costs instead is **one lookup per message in the shared routing database**, and one insert
and one delete there per wait, so that database sees the full message rate. (Numbers from
`MessageRoutingScalingBenchmarkTest`, which drives real messages through the real router and subscription
table on H2.)

The router can also resolve a message from the **placement** of its business key, without the subscription
table. It does so only for a message name whose every waiting step was stored without a
`correlationExpression`. The definition schema requires one, so **no definition written today uses it**: a
step with `correlationExpression: businessKey` goes through the subscription table like any other.

A third layer, a Bloom filter kept in memory by each pod
(`workflow.sharding.message-routing.filter.enabled`), **has been retired**. A pod's filter only knew the waits
whose events that pod had consumed, so on a shard with several pods it discarded messages that a step was
waiting for. The property no longer has any effect, and the engine says so at startup when it is on.

These tables count **queries**, the quantity the design targets and the one that decides whether the
correlation load divides with the fleet. They are not a wall-clock transitions/s run: that per-shard
query stream is database work competing with the transition writes on the same shard, so removing it
is throughput a message-heavy shard gets back, but the *rate* it gets back only shows up when the
shards do not share hardware. On a single machine the shards contend for the same CPU and disk (as the
two-shard note above), so the wall-clock figure comes from the message workload run on the multi-node
scale cluster (`bench.workload`, 2/4/8 shards, routing flag on and off — see the benchmark README); the
query scaling here is what says the figure will divide rather than stay flat.

## Absorbing spikes

That ceiling is a *sustained* rate. Bursty load behaves better than the raw number suggests, because
every ingress — process creation, worker tasks, domain events — rides a durable Kafka log, so **arrival
rate is decoupled from processing rate**. A spike above the ceiling is absorbed as backlog and drained
at the engine's steady rate; the cost is latency, not lost or refused work. The throughput sweeps show
it directly: driving well past the sustained rate grew the queue and it drained flat-out afterwards —
nothing fell over, nothing was rejected.

Two honest bounds. It smooths *transient* peaks; it does not raise the sustained ceiling — a load that
stays above capacity grows the backlog without end (that is what sharding is for). And Kafka's retention
bounds how large the backlog can get. Within those, a Black Friday or month-end burst queues durably and
clears, instead of pushing back on the caller.

This comes with the topology rather than being a feature to enable: the buffer *is* the ingress bus. You
could put a durable queue in front of a dedicated cluster and get the same absorption — the difference is
that here it is there by construction, not a layer you design and operate.
