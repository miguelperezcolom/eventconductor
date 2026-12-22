# Chapter 28 (deep dive 11) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| Palette: Waiting & time = TIMER, WAIT_FOR_MESSAGE | `PALETTE_SECTIONS` in `eventconductor-workflow-graph.ts`; filmed |
| Panel fields Message name, Correlation expression, Deadline (read-only, edited in YAML) | `eventconductor-workflow-graph.ts` properties panel; filmed |
| No worker; the step stays PENDING until a `MessageReceived` with the same name and a matching key | `reference/step-types.md` WAIT_FOR_MESSAGE ¶1; `StepExecution` (WAIT_FOR_MESSAGE branch) |
| The key is the value of `correlationExpression`, a JEXL expression over the process variables; fail-closed | step-types.md; `MessageCorrelation.expectedKey` |
| On match the message's variables are merged into the process (the gate) | step-types.md; filmed (`variables.sh`: gate B12); `DeepDivesFlightPickupTest` |
| Sources: Kafka upstream, embedded publisher, SEND_MESSAGE in another process, `sendMessage` MCP tool, `POST /workflow/api/messages`, `onEvent` domain events | step-types.md WAIT_FOR_MESSAGE ¶1 and "Fed by a domain event" |
| Broadcast: every process waiting on the same name and key resumes | step-types.md "Broadcast"; `CorrelateMessageUseCase` (all matches); filmed (PICKUP-1 and -2) |
| Not buffered: a message matching no waiting step is ignored and logged | step-types.md "Not buffered"; `CorrelateMessageUseCase` warn "matched no waiting step — ignored (messages are not buffered)"; filmed (PICKUP-4 waits) |
| Idempotent: a duplicate of an already-correlated message does not complete the step twice | step-types.md "Idempotent" |
| `deadline` is a moment from the process's data; on a WAIT_FOR_MESSAGE; follows the variables if they change | `guides/scheduling-and-deadlines.md` "Finishing by a moment", "follow the process's variables" |
| Reaching the deadline is a timeout; with `onTimeoutStepId` the step takes that route (not a failure, not retried) | scheduling-and-deadlines.md; `balance-reminder.ec.yaml` comment; filmed (PICKUP-3 → Call the guest); `DeepDivesFlightPickupTest` |
| The hover card reads "Waiting for message '…' with key '…'" / "Timed out (deadline …)" | `ProcessGraphProjection.pendingReason` / `reasonFor`; filmed |
| Message API open without a key in the series app | `examples/video-series/src/main/resources/application.properties` `workflow.message-api.allow-anonymous=true` (laptop only) |
