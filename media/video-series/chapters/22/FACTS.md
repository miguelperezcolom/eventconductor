# Chapter 22 (deep dive 5) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| FORK: no worker, completes when it starts, all successors start at once | `reference/step-types.md` FORK ¶1 |
| The fan-out comes from steps sharing a precondition; FORK makes it explicit in the definition and the graph | step-types.md FORK ¶2 |
| JOIN: AND waits until all `preconditionStepIds` completed; XOR goes on at any one (the first) | step-types.md JOIN ¶1 |
| JOIN type select "AND — wait for all" / "XOR — any one" in the properties panel | `eventconductor-workflow-graph.ts` (Join type field); filmed |
| Palette: Decisions & branches = CHOICE, FORK, JOIN | `PALETTE_SECTIONS`; filmed |
| A JOIN waiting on a guarded branch that does not run never fires; implicit completion cancels it and what follows; the Maven plugin warns | step-types.md JOIN caution "JOIN on a guarded branch" |
| WAIT_FOR_MESSAGE correlated by `room`; housekeeping's message `room-clean` with key 214 completes it | room-for-arrival.ec.yaml; filmed (`scripts/message.sh`) |
| Minibar and welcome pack done at once; cleaning waits; join waits; after the message all complete | filmed; `DeepDivesForkJoinTest` |
