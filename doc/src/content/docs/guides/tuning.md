---
title: Tuning for throughput
description: The settings to start from, how to size each part, and which one to change when you see each symptom.
---

This page is the practical side of [Performance](/guides/performance/): what to set, in what order, and how to tell
which part to enlarge next. The values are the ones used in the [measured scaling test](/guides/performance/#scaling-measured),
unless the text says otherwise.

## Start from these settings

For one engine node with 4 cores, in `kafka` mode with PostgreSQL:

| Setting | Value | Default | Why |
|---|---|---|---|
| `KAFKA_CONCURRENCY` | `12` | `3` | Threads that advance processes, on each of the two consumer bindings. They spend most of their time waiting for the database, so there are more of them than cores |
| Partitions of `upstream` and `outbox` | `48` | `6` | At least nodes × `KAFKA_CONCURRENCY`, with room to add nodes: a thread without a partition does nothing |
| `DB_POOL_SIZE` | `40` | `16` | Above the total of consumer threads (2 × 12), plus the relay, the schedulers and the API |
| `workflow.outbox.retention` | `24h` | off | Deletes the events already sent. Without it that table grows for ever |
| `workflow.processes.retention` | your policy | off | Deletes finished processes. See [Process retention](/guides/workflow-definitions/#process-retention) |
| `JAVA_OPTS` | `-Xmx3g` | – | Enough for those threads |

**Create the partitions before going live.** A process is tied to a partition by its key, and adding partitions later
changes which one each key goes to.

And for PostgreSQL, with 4 cores and 16 GB:

```ini
shared_buffers = 4GB                   # a quarter of the memory
max_connections = 400                  # above nodes x DB_POOL_SIZE
max_wal_size = 8GB                     # fewer checkpoints while it is busy
checkpoint_timeout = 15min
wal_compression = on
plan_cache_mode = force_custom_plan    # plans each query for its own values
synchronous_commit = on                # leave it on: with off, a power cut loses confirmed work
```

Finished steps and sent events leave dead rows behind, and with the default settings PostgreSQL waits until they are a
fifth of the table to clean them. On big tables, make it clean more often and in smaller amounts:

```sql
ALTER TABLE outbox_message_entity SET (autovacuum_vacuum_scale_factor = 0.02, autovacuum_analyze_scale_factor = 0.02,
                                       autovacuum_vacuum_cost_delay = 0);
ALTER TABLE step_execution_entity SET (autovacuum_vacuum_scale_factor = 0.03, autovacuum_vacuum_cost_delay = 0);
ALTER TABLE process_entity        SET (autovacuum_vacuum_scale_factor = 0.03, autovacuum_vacuum_cost_delay = 0);
```

## Size the parts together

**Start with a database of 4 cores and 16 GB and two engine nodes of 4 cores for each shard.** It is the block that
[was measured](/guides/performance/#adding-nodes-to-one-shard), and there the database fills up first with the nodes
not far behind.
When you need more, add blocks like it before you make one bigger. If you do want a bigger one, enlarge the database and the
nodes together: the database on its own shortens the response times, but the shard does not take more.

- **The database is the part that fills up first.** Give it the fastest disk you can: every transition ends in commits
  that wait for the disk.
- **Use at least 2 nodes per shard**, so that one can stop.
- **Kafka**: 3 brokers with replication 3. One cluster serves several shards.
- **In a sharded fleet, make all the shards alike.** New processes are spread evenly, so the slowest one sets the pace.

## What to change, by symptom

Look at each shard on its own, never at the average of the fleet.

| What you see | What it means | What to do |
|---|---|---|
| Database CPU above 80 % | The shard is full | [Another shard](/guides/sharding/). More nodes on the same database only make it work harder |
| Database CPU low, its sessions waiting on `WALSync` or `WALWrite` | The disk is the limit | A faster disk. More cores do not help |
| Engine CPU above 80 %, database below 60 % | The nodes are the limit | Add a node, and check that there are partitions for its threads |
| Engine and database both idle, and events waiting | Too few threads or partitions, or slow workers | Compare the lag of `outbox` and `upstream` with that of the workers' topic. If it is the workers', add workers; if not, raise `KAFKA_CONCURRENCY`, partitions and `DB_POOL_SIZE` together |
| Threads waiting for a connection | The pool is too small | Raise `DB_POOL_SIZE`, and `max_connections` if needed |
| Response times that grow over the weeks at the same load | The database no longer fits in memory | Set the retentions; then more memory and `shared_buffers` |
| One shard with more queue than the rest | A slower machine or disk | Replace it with one like the others |

This shows what the database is waiting for:

```sql
SELECT coalesce(wait_event, 'CPU') AS waiting_for, count(*)
FROM pg_stat_activity
WHERE state <> 'idle' AND pid <> pg_backend_pid()
GROUP BY 1 ORDER BY 2 DESC;
```

## In what order

1. **Set the values above**, before measuring anything.
2. **Measure one shard with your own processes**: raise the load in small steps, and hold each candidate for at least
   10 minutes. A rate that a shard takes for one minute is often not one that it can keep.
3. **Take the highest rate at which the queue does not grow**, and plan for about 70 % of it.
4. **Change one thing at a time** and measure again.
5. **When the database of one shard is as big as you want it to be, add shards.** Each needs its own topics and
   [consumer groups](/guides/sharding/#consumer-groups-one-set-per-shard).
