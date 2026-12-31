# Scaling test on rented servers

The scripts and the results behind [Scaling, measured](https://eventconductor.mateu.io/guides/performance/#scaling-measured).
They create the servers on Hetzner Cloud, measure, and delete them.

> **This costs money.** `precio.sh` prints the hourly price before anything is created. 21 servers cost a bit over
> 3 € per hour, plus VAT, in December 2026. `vigilante.sh 10` deletes everything after 10 hours, whatever happens:
> start it first, on a machine that stays on.

## Repeat it

You need `hcloud`, a Hetzner project of its own called `ec-stress`, and its API key: `hcloud context create ec-stress`.
**Never use a project with other servers in it.** `down.sh` deletes only what is labelled `use=ec-stress`.

```bash
mvn -q -pl modules/workflow-benchmark -am package -DskipTests   # from the root of the repository
cd modules/workflow-benchmark/hetzner
./precio.sh            # prices; creates nothing
./vigilante.sh 10 &    # deletes everything in 10 hours
./flota.sh             # the servers: 3 Kafka, 8 databases, 8 for nodes, the shared index, the load
./base.sh              # Kafka, the shared index and the projector
./curva.sh             # 8, 4, 2 and 1 shards; about half an hour each
python3 graficas.py res charts
./down.sh              # deletes everything and checks that nothing is left
```

`curva.sh` can also run on the load server, so that a lost connection does not stop it.

## What each point means

`rampa.sh` raises a constant arrival rate in 8 % steps of one minute, and then holds the best one for 10 minutes, or 92, 85,
78 and 70 % of it until one passes. To pass, the queue grows by less than 1 % of the arrivals and 95 % of the simple
processes take less than 10 seconds, in every shard. Then the verifier checks that no process was lost or repeated.

## Results

`results/` has what every run printed: `.jsonl` (one line per rate), `.cpu` (use of every server) and `.verify` (the
11 checks). Its `README.md` says what each name is.
