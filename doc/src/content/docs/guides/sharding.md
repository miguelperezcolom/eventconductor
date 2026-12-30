---
title: Sharding
description: Run the engine as N shared-nothing shards to scale writes past one database — added and removed hot, with no shard count anywhere in the routing.
---

A process is keyed to a partition and lives entirely on one node: that is the property the whole
engine is built on, and it is why ownership never needs coordinating. **Sharding is what that
property buys you.** Run N complete stacks side by side, each with its own database, and writes scale
with the shard count rather than with how big one PostgreSQL can get.

It is **opt-in and off by default**. A workflow definition never mentions it, a worker never notices
it, and nothing about writing processes changes. If one database is enough — and for most
deployments it is, see [Performance](/guides/performance/) — you can stop reading here.

## What a shard is

A shard is a full engine: its own orchestrator pods, its own database, its own `upstream-<id>` and
`downstream-<id>` topics. Shards **never talk to each other** and never share a transaction. Adding
one adds capacity; losing one does not stop the others.

```mermaid
flowchart TB
  C[New process] --> R[IngressRouter]
  R -->|upstream-a| A[Orchestrator a]
  R -->|upstream-b| B[Orchestrator b]
  subgraph SA[Shard a]
    A --- DA[(Database a)]
    A --- WA[Workers a]
  end
  subgraph SB[Shard b]
    B --- DB[(Database b)]
    B --- WB[Workers b]
  end
```

The **router** is the only place a shard is ever chosen. Everything to the right of it is
self-contained: a process placed on shard *a* is created, run, retried and finished there, and shard
*b* never hears about it.

Two things do cross, and they are the only two:

```mermaid
flowchart LR
  M[[messages topic]] --> A[Shard a]
  M --> B[Shard b]
  A -->|ProcessStatusChanged + shardId| I[(process_index)]
  B -->|ProcessStatusChanged + shardId| I
  I --> Q[List and count across shards: UI and MCP]
  I --> K[Route a command: id to shard]
```

A **shared messages topic**, because a sender cannot know which shard is waiting; and the
**read model**, which is what lets a question span shards at all — and, because it records where each
process lives, what lets a command find its way back to one.

:::note[The listing needs the read model to see the fleet]
The process listing reads the index when the read model is **on**
(`workflow.projection.enabled`), and its own shard's database when it is off. So a sharded fleet
wants it on for the same reason it wants it for counting: with it off, *Workflow → Processes* shows
whichever shard served the request and no others.

Operator actions are unaffected either way — retry, cancel, pause and resume go through the
dispatcher, which resolves the owning shard from the index.
:::

## Routing: four cases, and only one of them chooses

**New processes — the router places them.** It reads the registry, picks an active shard, and
publishes to that shard's `upstream`. This is the only decision point in the system.

**Work in flight — local by construction.** Workers of shard *a* consume `downstream-a` and reply to
`upstream-a`; a `PROCESS` step spawns its child on the shard its parent is on. None of it leaves the
shard, which is why adding or removing *other* shards cannot disturb a run already going.

**Messages — one shared topic every shard consumes.** A `SEND_MESSAGE` does not know which shard is
waiting for it, and with elastic shards it cannot be computed. So the message goes to a single
`messages` topic; every shard correlates it against its own waiting steps, the owner wakes, and the
rest match nothing and drop it. This is the one engine change sharding needs, and it is exactly what
keeps the shard count out of the routing.

**Operator commands — looked up.** Retry, cancel, pause and resume have to reach the shard that owns
the process, and the id does not say which. The [process index](/guides/process-index/) does: every
`ProcessStatusChanged` is stamped with its shard, so the read model built for querying at scale
doubles as the command router. Every entry point calls one dispatcher and stays ignorant of
sharding — which is why turning sharding on does not change any of them.

## Placement: the part that is easy to get wrong

The router follows two rules, in order.

**Idempotency wins.** A business key is placed exactly once, and every later request for that key
goes to the shard it was placed on. A retry, a broker redelivery, or cron's deterministic
per-occurrence key must land back on the same shard — otherwise the per-shard creation guard cannot
collapse the duplicate, and the fleet grows two processes for one key.

**New keys spread**, round-robin across the active shards. Round-robin and *not* `hash(key) % N`,
precisely so that adding or removing a shard never re-routes an existing key. That is the property
that makes the fleet elastic; a modulus would reshuffle the world every time you scaled.

:::caution[Set the placement datasource]
How rule one is answered matters more than it looks. With
`workflow.sharding.placement.datasource.url` set, the shard is **claimed synchronously** — one
atomic statement whose winner and losers all read back the same placement — and the claim is
authoritative.

Without it the router falls back to looking the key up in the read model, which is eventually
consistent. Across a sharded fleet, a redelivery arriving before the projection catches up is placed
a second time, on a different shard, and **nothing downstream notices**: two processes, one business
key. The engine warns about this at startup rather than refusing to start, because the store is
opt-in like everything else here — but a sharded fleet without it is one redelivery away from that.
:::

## Consumer groups: one set per shard

Give each shard **consumer groups of its own**, as you give it topics of its own. That keeps the shards independent:
Kafka rebalances a group as a whole, so with separate groups you can restart or scale one shard without touching the others.

```bash
SPRING_CLOUD_STREAM_BINDINGS_CONSUMEOUTBOXIN0_GROUP=orchestrator-outbox-a
SPRING_CLOUD_STREAM_BINDINGS_CONSUMEUPSTREAMIN0_GROUP=orchestrator-upstream-a
SPRING_CLOUD_STREAM_BINDINGS_CONSUMEMESSAGESIN0_GROUP=orchestrator-messages-a
```

Do the same with everything else that reads the topics of one shard: its workers, its forms and rule engines, and the built-in
workers if you gave them topics per shard. If you scale by lag (KEDA, for instance), put the new names there too.
The engine warns at startup when a shard still has the default names.

### Changing the groups of a fleet that is already running

A group with a new name knows nothing of what the old one had read, and it starts at the **oldest** message Kafka
keeps. So give it the exact position of the old one before anything reads with it. One shard at a time:

1. **Stop everything that reads the topics of that shard**: its engine nodes, and its workers. What arrives
   meanwhile waits in the topics.
2. **Copy the position of each group whose name changes.** For the outbox of shard `a`:

   ```bash
   # from the old group, only the lines of this shard's topic: topic,partition,offset
   kafka-consumer-groups.sh --bootstrap-server kafka:9092 --describe --group orchestrator-outbox \
     | awk '$2 == "outbox-a" && $4 != "-" {print $2 "," $3 "," $4}' > outbox-a.csv

   kafka-consumer-groups.sh --bootstrap-server kafka:9092 --execute \
     --group orchestrator-outbox-a --reset-offsets --from-file outbox-a.csv
   ```

   Repeat it for each of the others that you rename:

   | Topic | Old group | New group |
   |---|---|---|
   | `upstream-a` | `orchestrator-upstream` | `orchestrator-upstream-a` |
   | `downstream-a`, or the topics of your workers | the group of the workers | one per shard |
   | `messages` | the one it had | `orchestrator-messages-a`. If it was already one per shard, leave it as it is |

   If a file comes out empty, the old group has read nothing from that topic, and there is nothing to copy.

3. **Check it**: `--describe` of each new group shows the same `CURRENT-OFFSET` as the old one, for every partition.
4. **Start the nodes and the workers with the new names.** They go on from where the old ones stopped.

Do not go back in time instead (`--to-datetime`, `--to-earliest`): the workers would repeat tasks they have already done.

## Scaling hot

The **shard registry** is the list of shards currently accepting new processes, and it is the only
thing you change to scale.

- `workflow.sharding.active-shards` — a static CSV. Fine to start with; a change needs a restart.
- `workflow.sharding.registry-file` — a path re-read on an interval. In Kubernetes that is a mounted
  ConfigMap, so editing it scales the fleet **with no restart**. A file that cannot be read, or that
  names no shard, keeps the last good list rather than emptying the fleet, and logs a warning.

**Draining is removal from that list.** Take a shard out and new processes stop arriving; the work
already on it finishes where it is, because in-flight work never moves. When the shard is empty you
can take it down. Nothing migrates, nothing is rebalanced — that is the point.

### Retiring a shard, in order

A key stays placed on its shard after its process has ended, so a shard keeps receiving the starts of
the keys it had. Take it down in this order:

1. **Remove it from the registry**, on every shard, and leave its pods running.
2. **Wait until it holds nothing unfinished**: no process of its own in `PENDING`, `RUNNING`, `PAUSED` or
   `ERROR`. Retry or cancel the failed ones: an `ERROR` process counts as unfinished.
3. **Wait until its topics are consumed**: no lag on `upstream-<id>` and `outbox-<id>`, nothing pending in its
   outbox, and the projector up to date, so the [process index](/guides/process-index/) knows how its
   processes ended.
4. **Look again at steps 2 and 3**, after `workflow.flow-control.creation-grace` (five minutes by default). While the
   shard runs, its keys keep going to it, so an old key may have started something meanwhile.
5. **Take it down.** Keep its `upstream-<id>` topic, and its database, for as long as you may want to read
   its processes or bring it back.
6. **Declare it retired**: add its id to `workflow.sharding.retired-shards` on every other shard, and restart them.
   From then on its keys can leave it.

Do not declare a shard retired while it runs. The engine takes your word for it: that a shard is missing from the
registry only means that it gets no new keys.

What happens to a start whose key was placed on a shard that is not in the registry:

- **The shard is not declared retired**: the start is sent to it, as ever, with a warning in the log. A shard that
  is being drained takes it. If it is down, nothing is created until it is back. Starts sent between steps 5 and 6
  stay in its topic: ask for them again after step 6.
- **It is retired, the definition lets the key be used again** ([`businessKeyPolicy`](/guides/long-running-processes/#businesskeypolicy)
  other than `unique`) and the index confirms that everything started with it has ended: the start
  **moves the key**, atomically, to a shard that is in the registry, and logs it. Starts that arrive at once
  all go to the same shard.
- **It is retired and any of that is missing**: the key does not move. That is so with `unique`, with a process that has
  not ended or failed, with one the index does not know (with `workflow.projection.enabled` off it knows none), and
  with a last request more recent than `creation-grace` that the index knows nothing of. The start is sent to the
  retired shard, with a warning, and nothing is created.

**To bring a retired shard back**, take it off `retired-shards` first, and put it in the registry after. The starts left in its
topic run then. A key that moved stays where it moved, so one of those starts can be a second process for it: look at the
topic before you start its pods. A shard that is in both lists counts as active.

While you upgrade node by node, nodes of 2.61.0 and earlier never move a key. They follow it once a newer
node has. Retire shards when every node is upgraded.

## Starts through the API, the console and MCP

A start with a business key places it too, on the shard that received the request. When the key is already
placed on another shard, nothing is created here:

- **`POST /workflow/api/processes`** sends the start to that shard and answers `202` with `shard`, and with
  `processId` and `processStatus` when the index knows the process. It does not promise a process: the
  shard that has the key decides. See [the API](/reference/processes-rest-api/#starting).
- **The console** sends it too and says so instead of opening a process.
- **Update-with-start** (REST and MCP) and a [synchronous invocation](/guides/synchronous-invocation/) need
  an answer from the process itself, so they are refused with `409` `ON_ANOTHER_SHARD` and the `shard`.
  Nothing is started: send the request to that shard.

Without a business key a start creates its process on the shard that received it, as ever.

**These starts need the placement database when they carry a business key.** While it does not answer they fail and
create nothing; the API answers `500`. Try again when it is back. Up to 2.61.0 they started anyway. A start without a
business key does not need it.

## What is counted per shard

Each shard has a database of its own, and these are kept in it. **They do not hold across the fleet:**

- **Locks**: [`LOCK`](/reference/step-types/#lock) steps and `processLock`. Two processes on two shards can
  hold the same lock at once. The engine warns when it imports a definition that uses one, and at startup.
- **Flow control**: the keys of a [`startPolicy`](/guides/flow-control/) are counted per shard.
- **Buffered messages**: each shard keeps its own copy of a message with nobody waiting for it, so one
  message can complete [one wait per shard](/reference/step-types/#wait_for_message).
- **Bulk operations** act on the shard that runs them.

### Schedules with `overlap: skip`

Every shard scans the same schedules and keeps its own account of what it started last. To know whether that process
is still running on another shard it asks the process index: turn `workflow.projection.enabled` on. **It can
still start one process too many**, in two cases:

- **The index is late for two occurrences or more**, because the projector is down or behind. A shard that still sees
  the last process as running skips them, while the shard that ran it starts the next one. When the index catches up,
  the first shard may start another on top of it. With a schedule every minute, two minutes are enough.
- **You add a shard while a process of the schedule is running.** The new shard has no account of the schedule and does
  not know of that process, so it starts one at the next occurrence. To avoid it, pause the schedule until the process ends.

If two at once would do harm, protect the work itself: make its steps idempotent.

### Events

One inbound event starts one process, also when it is delivered again through another shard. For definitions that let a
key be used again, the fleet notes each event used in the placement table, and forgets it with
its receipt, after `workflow.events.receipts.retention` (7 days). Two deliveries at the same moment on two shards are not
caught.

## Upgrading a fleet that started processes through the API

Up to 2.61.0, a start through the API, the console or an update-with-start did not place its key. Those keys
are not in the placement store, so a later start with one of them can still be placed on another shard.
The projector's [backfill](/guides/process-index/#cutover-and-rebuild) records
them: run it for each shard once every node is upgraded.

## What sharding does not change

Workflow definitions, workers, forms and rules are all unaware of it. A worker consumes its shard's
topic and answers on it; it never learns there are others. And with sharding **off** — the default —
messages and commands go through the local `upstream` exactly as they always did, so none of this
sits in the path of a single-database deployment.

## Turning it on

The switch is `workflow.sharding.enabled`, and every property is in the
[configuration reference](/reference/configuration/#sharding-advanced-opt-in): the shard id, the
registry, and the placement datasource.

Two things worth having in place first: the [process index](/guides/process-index/), because without
it the operator listing sees one shard, nothing counts across the fleet, and commands have no way
home; and the placement datasource above.

The design notes and the Kubernetes manifests a sharded fleet was validated with live in the
benchmark module — `k8s/scale/sharded/README.md` and `k8s/reliability/ELASTIC-SHARDING-DESIGN.md`.
