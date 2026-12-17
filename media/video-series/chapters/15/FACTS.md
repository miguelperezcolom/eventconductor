# Chapter 15 — facts checked (against v2.52.0)

| Claim | Source |
|---|---|
| Step groups are new in 2.52: `groups: [{id, name, timeout, onError, onTimeout}]`, steps join with `group:` | CHANGELOG 2.52.0 l. 15; `retries-timeouts-compensation.md` 346–395 |
| A step of the group that fails for good → cancel what of the group is live, compensate its completed compensable steps **newest first**, go on at `onError`; the process does not fail | CHANGELOG 2.52.0 l. 15; guide 397–413; `GroupRecoveryService` (sort by finishedAt, reversed); filmed STAY-1 (refund 11.29 s, release 11.33 s, process COMPLETED) |
| The group's own `timeout`, counted from its first step, routes to `onTimeout` | CHANGELOG 2.52.0 l. 15; guide 398–399, 408–409 (shown in YAML only, not filmed) |
| Steps keep their own compensations | `reserve-stay.ec.yaml` (`compensationStepId: release-hold / refund-deposit`) |
| `onErrorStepId` on a compensation (new in 2.52): runs when the compensation fails for good; the rollback goes on; a whole-process rollback ends `COMPENSATED`, not `COMPENSATION_FAILED`; without it the rollback stops (`COMPENSATION_FAILED`) | CHANGELOG 2.52.0 l. 16; guide 434–461; `GroupRecoveryService.nextUndo` ("No plan B: the failed compensation fails the process") ; filmed STAY-2 |
| Applies to group recovery too | CHANGELOG 2.52.0 l. 16 ("…compensating ENDs and group recovery"); filmed STAY-2 |
| Graph: dashed frame with name, routes and timeout; toggle or double click collapses into one card; the card takes the group's state; its route edge leads to `onError` | CHANGELOG 2.52.0 l. 17; `eventconductor-workflow-graph.ts` `renderGroupFrames` / `renderGroupNode` / `toggleGroup`; filmed |
| What did not run is dimmed (including a step cancelled before it started) | CHANGELOG 2.52.0 l. 22 ("Changed"); filmed (`Stay reserved`, `Ask the front desk…`, `Front desk asked`) |
| The hotel cannot confirm a `sea-view` room; a refund to a `closed` card bounces | `examples/video-series/.../workers/StayReservationHandlers.java` (deterministic stand-ins) |
| Tested | `examples/video-series/src/test/java/com/example/series/ReserveStayTest.java` |

Console notes (not narrated): with the group open, its routes are written in the frame's header (`on error → offer-alternatives …`)
and no edge is drawn from the frame to the route step, so the layout puts `Offer the guest alternatives` apart; collapsed, the
card's route edge is drawn. Found while recording: in the workflow-test kit's frozen clock, a group's two compensations finishing at the same
instant were undone earlier-first (no tie-break) — fixed in PR #817; `ReserveStayTest` asserts `hasCompensated` (no order).
