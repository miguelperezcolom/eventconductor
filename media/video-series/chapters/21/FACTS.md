# Chapter 21 (deep dive 4) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| START and END are in the palette's Flow section, beside REPLY and CONTINUE_AS_NEW | `PALETTE_SECTIONS` (`{id: "flow", types: ["START","END","REPLY","CONTINUE_AS_NEW"]}`), eventconductor-workflow-graph.ts; filmed |
| At most one START; it must not declare preconditions; completes when the process is created | `reference/step-types.md` START |
| A process is created over REST, a script (scripts/start.sh = REST), MCP, or a domain event through a trigger | `reference/step-types.md` / guides/domain-event-triggers.md; series app `events.yaml` (on-booking-created), scripts/webhook.sh; filmed |
| Webhook → trigger → booking-onboarding runs from its START and completes | filmed (`booking-onboarding-CM-2104` COMPLETED) |
| END panel has a "Compensate (roll back)" checkbox | eventconductor-workflow-graph.ts, END fields; filmed |
| `compensate: true`: a business decision to undo, nothing failed; what is waiting is cancelled | step-types.md END → "An END that rolls back" |
| Completed compensable steps compensated newest first; process ends COMPENSATED, not counted as failed | step-types.md END → compensate; filmed (refund started before release) |
| The graph draws such an END with the compensation marker | step-types.md END → compensate ("BPMN's compensation marker") |
| Unguarded link = the CHOICE's default | step-types.md CHOICE |
| Without an END the process completes implicitly when no runnable steps remain; an explicit END makes the intended terminal point visible | step-types.md END ¶2 |
| Alba accepts → COMPLETED; Bruno keeps → COMPENSATED | filmed; DeepDivesStartEndTest |
