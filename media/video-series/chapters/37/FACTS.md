# Chapter 37 (deep dive 20) — facts checked (2.53)

| Claim | Source |
|---|---|
| LOCK and UNLOCK are the palette's Concurrency section | `PALETTE_SECTIONS`; filmed |
| `lockKey` is an expression; `lockName` the domain, shared across definitions (default: the definition's id) | `reference/step-types.md` LOCK |
| The second one on the key waits in WAITING_ON_LOCK; another key goes ahead | filmed: SUITE-2, SUITE-3 |
| First in, first out | step-types.md LOCK ("admitted FIFO, in arrival order") |
| Waiting blocks no thread or transaction: the step is parked | step-types.md ("this one parks the step"); the wait is a stored step status |
| The next one reads the real count | filmed: SUITE-2 left = 0 |
| The end of the process releases everything, however it ends; with compensations, after them | step-types.md LOCK, Released; filmed (the offer branch has no UNLOCK) |
| A lease covers a pod that dies (`workflow.lock.lease-ms`) | step-types.md; `reference/configuration.md`, Serialization locks |
| `processLock` serializes whole instances | step-types.md, Process-level lock; not filmed |

Example note: the guest who finds no suite is offered another room; nothing of theirs is cancelled.
