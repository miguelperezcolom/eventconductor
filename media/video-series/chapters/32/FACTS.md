# Chapter 32 (deep dive 15) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| Palette: Integrations & messages = HTTP_CALL, SEND_MESSAGE, PUBLISH_EVENT | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts:938 |
| PUBLISH_EVENT panel: "Event" = type → destination (read-only); SEND_MESSAGE panel: Message name, Correlation expression, Message variables | eventconductor-workflow-graph.ts (properties panel, ~6543–6667); filmed |
| A definition names a destination, never a topic; `workflow.events.destinations.<name>.topic` maps it | `guides/publishing-events.md` "Destinations are configuration"; series app `application.properties` |
| `event.type` is the CloudEvents type (`ce_type` in kafka mode) | publishing-events.md "Delivery" |
| `key` and `payload` are templates over the process variables (default key: the business key) | `reference/step-types.md` PUBLISH_EVENT; publishing-events.md |
| Sent by the built-in `publish-event@1` worker, at least once; the step completes after the event was sent | publishing-events.md "Guarantees" |
| The event's `id` is stable across redeliveries: consumers deduplicate on it | publishing-events.md "Guarantees" (docs: the step execution id — not compared on camera: the steps API does not expose that id) |
| Embedded, the event goes to the `ExternalEventPublisher` (default: a Spring `ExternalEventPublished`); with a broker, to the destination's topic | publishing-events.md "Delivery"; `fakes/PublishedEvents` records it for GET /fake/events; filmed |
| SEND_MESSAGE emits `MessageReceived(messageName, correlationKey, variables)`; resumes processes waiting on a WAIT_FOR_MESSAGE with the same name and key | step-types.md SEND_MESSAGE; filmed (SPA-1042) |
| Carries only `messageVariables`; nothing is sent implicitly | step-types.md SEND_MESSAGE "Optional fields"; filmed (`deposit` null in SPA-1042) |
| Not buffered: a message matching no waiting step is dropped | step-types.md WAIT_FOR_MESSAGE "Delivery semantics"; `CorrelateMessageUseCase` warn "matched no waiting step — ignored (messages are not buffered)" (seen in the app log while preparing); filmed (SPA-1043 stays PENDING) |
| Sent again over POST /workflow/api/messages, the waiting step completes | step-types.md WAIT_FOR_MESSAGE (REST); `scripts/message.sh`; filmed |
| WAIT_FOR_MESSAGE `onEvent`: a CloudEvent can be the step's message | step-types.md WAIT_FOR_MESSAGE "Fed by a domain event" |
| PUBLISH_EVENT `awaitReply`: the step waits for its reply | step-types.md PUBLISH_EVENT "Waiting for the answer" |

Not shown: the CloudEvents authcontext (`authType`/`authId`) — the series app's calls are anonymous, so the
published event carries none; the kafka-mode headers/formats; an unknown destination failing the step.
