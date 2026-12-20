# Chapter 33 (deep dive 16) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| REPLY is in the palette's Flow section | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts; filmed |
| Panel: Reply variables, Reply expression | eventconductor-workflow-graph.ts (REPLY fields); filmed |
| Without `syncInvocation.enabled` the invocation is refused (409) | `guides/synchronous-invocation.md` §2, §3 (table of answers) |
| `replyVariables`: a JSON object with one member per variable; `replyExpression`: a JEXL expression whose value is the reply | `reference/step-types.md` REPLY; filmed |
| At most one reply per run, checked on import | synchronous-invocation.md §1; step-types.md REPLY "Semantics" |
| The reply is given while the process runs on (`processStatus` RUNNING) | filmed: yes-ask, then yes-steps (confirm-table COMPLETED, tell-kitchen PENDING) |
| A business "no" is a 200; a failure before the REPLY is a 502 naming the step and its error | synchronous-invocation.md §5; filmed |
| The same `Idempotency-Key` joins the invocation or gets the reply already given, never a second process | synchronous-invocation.md "Idempotency"; filmed (one process for TABLE-1) |
| Past the deadline: 202 + `Location`, the process carries on | synchronous-invocation.md §3; not filmed (said over the recap cards) |

Recording setup: `tell-kitchen` takes 3 s on purpose, so the steps read right after the answer show it pending.

Not shown: progress over SSE, `onFailure: REPLY_AFTER_COMPENSATION`, `replyTemplate`, `onLockBusy` (in the guide, linked).
