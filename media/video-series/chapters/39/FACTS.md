# Chapter 39 (deep dive 22) — facts checked (2.53)

| Claim | Source |
|---|---|
| Relations is the palette's last section: Sequence, Compensation, On timeout, Loop back | `RELATIONS`, `RELATIONS_SECTION`; filmed |
| Pick one, click the source step, then the target | eventconductor-workflow-graph.ts (palette link mode); filmed on a copy with the four relations taken out (live.mjs `draft`) |
| Fields: `preconditionStepId`, `loopBack`, `onTimeoutStepId`, `compensationStepId` | spa-visit.ec.yaml; filmed |
| `maxIterations` is required on `loopBack` | `guides/loops-and-multi-instance.md` |
| On timeout: the process goes on at that step, without failing or compensating | `guides/retries-timeouts-compensation.md`; filmed: SPA-3 |
| A later failure runs the compensations of what was done; the process ends COMPENSATED | filmed: SPA-2 |

Example note: what is undone is an internal hold on a therapist; nothing the guest has is cancelled, and a guest who does
not answer gets a call.
