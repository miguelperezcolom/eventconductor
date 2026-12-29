---
title: Running the Chaos Campaign
description: One command to run the chaos campaign locally, where the CI results are, and how to reproduce a failure from its seed.
---

The campaign is in `modules/workflow-chaos`. [How EventConductor Is Tested](/guides/quality/how-eventconductor-is-tested/) explains what it does.

## Requirements

- Docker with about 8 GB of memory for a cell and 12 GB for the soak. The Oracle cells pull `gvenzl/oracle-free` (about 3 GB).
- JDK 21, Maven, and Python 3.10 or later (standard library only).
- About 15 GB of free disk for the images.

## One command

```bash
scripts/chaos/run.sh --list                                   # the cells
scripts/chaos/run.sh --cell kafka-postgres --duration 8       # one cell: 8 minutes of load with faults
scripts/chaos/run.sh --cell embedded-oracle --seed 4711       # a given seed
scripts/chaos/run.sh --all --duration 10                      # every cell, one after another
scripts/chaos/run.sh --soak --duration 60 --rate 4            # the long distributed soak
```

The script builds the jars and five local images from your checkout once. Pass `--no-build` to reuse them. It then starts the cell's containers, runs the load, injects faults, drains and reconciles, and tears everything down. It prints the verdict and writes:

- `modules/workflow-chaos/reports/<cell>-s<seed>.json`: the verdict, failures per invariant with sample processes, the fault log, and the tasks completed per transport;
- `<cell>-s<seed>.procs.json`: every process started, with its prediction;
- `<cell>-s<seed>.log`: the logs of every container.

Other options:

- `--no-faults` gives a clean baseline.
- `--keep` leaves the containers up so you can inspect them. The engines are on `localhost:18101` and `18102`, with header `X-Api-Key: chaos`.
- `--burst 20` sends that many starts at once, once a minute, on top of the rate. `CHAOS_OPEN_IN_VIEW=true` leaves Spring's open-in-view on in the engines.
- `--rate` sets processes per second (default 2). On one laptop (3 orchestrators, 3 brokers, PostgreSQL and 12 workers in Docker), the soak's fault density saturates the stack at 6 per second: events wait minutes in the queues, and steps time out while they wait, as their timeout says they should. That is a capacity limit, not a correctness failure, so the soak runs at 4 per second.

The exit code is 0 for PASS, 1 for FAIL and 2 if the cell could not run.

## In CI

| Workflow | When | What | Gate |
|---|---|---|---|
| *Chaos smoke* (`chaos-pr.yml`) | every pull request that touches code | `embedded-postgres` and `kafka-postgres`, 3 minutes with faults, every transport | Informational. It becomes a required check only after a run of flake-free nightlies (flake budget zero). |
| *Chaos nightly* (`chaos-nightly.yml`) | every night, and on demand | the eight base cells plus `embedded-postgres-secure` and `kafka-postgres-secure`, each a parallel job with 12 minutes of load | A release is refused unless the latest nightly on main passed (`build-and-publish.yml`, job *chaos-gate*). |
| *Chaos soak* (`chaos-soak.yml`) | weekly, and on demand | distributed on PostgreSQL with three engines and three brokers, 2 hours of load with faults | Informational. A failure opens an issue. |
| *Chaos continuous load* (`chaos-continuous.yml`) | all day: each round waits for the one before | the ten cells of the nightly, one after another on one runner, 20 minutes each with faults, 20 starts at once every minute, and open-in-view on in the embedded cells | Informational. A failure opens an issue. |

All four use `chaos-run.yml`, which builds the images once and runs the cells in jobs on standard runners (in parallel, except in the continuous load), each well inside the 6-hour job limit. Each job's summary shows its verdict, seed and transports. Each cell's report and logs are uploaded as the artifact `chaos-report-<cell>`, kept for 30 days.

When a scheduled run fails, an issue labelled `chaos` is opened, or the open one gets a comment. It links the run and gives the seed.

## Reproducing a failure

1. Take the seed from the issue, the job's *Chaos seed* notice, or the report (`"seed"`).
2. Run the failed cell with that seed and the same duration:

   ```bash
   export CHAOS_ADMIN_PASSWORD=$(openssl rand -hex 12)
   scripts/chaos/run.sh --cell kafka-mariadb --seed 52817 --duration 12 --keep
   ```

   The campaign's credentials are throwaway and new for every run. Exporting `CHAOS_ADMIN_PASSWORD` first fixes the engine's Basic password, so you can query the kept stack. Without it, the run prints the password it chose when it keeps the stack.

3. Read the report's `failures`. Each invariant lists sample business keys, such as `kafka-mariadb-s52817-saga-compensate-41`. With `--keep`, look the process up:

   ```bash
   curl -s -H 'X-Api-Key: chaos' -u "admin:$CHAOS_ADMIN_PASSWORD" \
     "http://localhost:18101/workflow/api/processes/by-key?businessKey=kafka-mariadb-s52817-saga-compensate-41"
   ```

   Then read its `/steps` and `/logs`. The report's `faultLog` shows which faults were active at the time.
4. To tell a timing-dependent bug from a deterministic one, run with `--no-faults`. If the failure persists, it does not depend on the faults.

The same seed gives the same workload and fault sequence, but not the same thread timing. A race may need several runs with the same seed to show again. Say so in the bug report.
