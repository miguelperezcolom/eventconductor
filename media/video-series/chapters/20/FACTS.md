# Chapter 20 (deep dive 3) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| CHOICE is an exclusive split: exactly one successor, the first guard that holds | `reference/step-types.md` CHOICE ¶1 |
| No worker; completes when it starts | step-types.md CHOICE ¶1 |
| Guards live on the outgoing links (`preconditions[].expression`) | step-types.md CHOICE ¶2 |
| Tried longest first; unguarded = default, tried last, always holds | step-types.md CHOICE ¶2 |
| Branches not taken are discarded, not held | step-types.md CHOICE "The pick latches" |
| Converge with an XOR join; an AND join would never fire | step-types.md CHOICE "Converge exclusive branches" |
| Without a default the validator (and Maven plugin) warns | step-types.md CHOICE caution |
| Palette: Decisions & branches = CHOICE, FORK, JOIN | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts; filmed (extension 0.6.0) |
| Ana gold 3 h → free; Ben silver 2 h → fee; Cy 5 h → luggage | filmed |
