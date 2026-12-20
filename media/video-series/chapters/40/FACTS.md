# Chapter 40 (deep dive 23, How EventConductor is tested) — script ready, NOT recorded

**Record it only when issue #890 (Chaos nightly failing) is closed** and a full nightly on main is green. Until then the
"every night, ten cells" and "no release" lines describe a gate that is red.

To do when recording:

1. `live.mjs` with two terminal outputs, from a real run on the recorded commit:
   - `run-cell`: `scripts/chaos/run.sh --cell embedded-postgres --seed <n> --duration 3` (trim the image build; keep the seed line).
   - `run-verdict`: the verdict, the fault log's counts and the tasks per transport, read from
     `modules/workflow-chaos/reports/embedded-postgres-s<n>.json` with jq.
   The chapter needs no app (`app` is null): `render.sh` starts one, so it needs an "app: null → skip" line first.
   Pass the verdict as it comes. If it is a FAIL, stop and open an issue; do not pick another seed.
2. Recheck every number below against that commit.

| Claim | Source (checked 2026-12-20, main at a4569fff) |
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
