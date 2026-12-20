# Chapter 40 (deep dive 23, How EventConductor is tested)

Recorded 2026-12-20 on main at 5ea6cdd6, after issue #890 was closed (2-hour soak green, run 50670022486).

The two terminal scenes are one real run, made once before filming (it builds five images and takes minutes):
`scripts/chaos/run.sh --cell embedded-postgres --seed 2312 --duration 3` → **PASS**, 360 submitted, 360 acknowledged,
6 faults (kill-java-worker, pause-engine, kill-db, worker-conn-drop, db-partition, kill-engine), every transport served
tasks (python-longpoll 537, java-sse 202, java-longpoll 84, java-grpc 58, embedded 52). Its console output (image ids
trimmed) is `chaos-run.log`, its report `embedded-postgres-s2312.json`; `live.mjs` prints both. To re-record on a later
commit, run the cell again and replace both files; if the verdict is a FAIL, stop and open an issue, do not pick another seed.

| Claim | Source (rechecked 2026-12-20, main at 5ea6cdd6) |
|---|---|
| Layers: module tests with a coverage floor, JPA suite per database, Kafka suite, docs examples checked | `doc/…/guides/quality/how-eventconductor-is-tested.md`, The layers |
| 8 base cells + 2 secure, 10 in the nightly | `.github/workflows/chaos-nightly.yml` |
| Every worker transport at the same time, on the same queues (Python long-polls only; Kafka workers in Kafka cells, in-process in embedded cells) | same guide, The matrix |
| 18 definitions, every step type; the outcome is known beforehand (`TEST_CONFIG`) | same guide, The workload |
| Faults by component; seed → workload and fault schedule, not thread timing | same guide, The faults |
| R1, R2/R3, R4, R7 | same guide, The invariants |
| Pull request: 2 cells, 3 min, informational; weekly soak: 2 h, 3 engines, 3 brokers | `chaos-pr.yml`, `chaos-soak.yml`, running-the-chaos-campaign.md |
| A release is refused unless the latest nightly on main passed | `build-and-publish.yml`, job chaos-gate |
| Limits: one machine, simulated network, not a volume test, effects outside the engine are at least once | same guide, What it does not cover |
