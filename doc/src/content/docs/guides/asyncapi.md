---
title: AsyncAPI Events, Waits and Triggers
description: PUBLISH_EVENT, WAIT_FOR_MESSAGE, awaitReply and event triggers that name an operation of an AsyncAPI 2.6 or 3.0 document, filled in and checked on import; and the AsyncAPI 3.0 document of a workflow, exported from the engine, the Maven plugin or the IDE.
---

If the events a workflow exchanges are described in an AsyncAPI document, its steps and triggers can name an operation of the document instead of spelling out destinations and types. The engine fills them in when it imports the definition, checks what it can against the message's schema, and pins the result to a hash of the document.

```yaml
triggers:
  - id: requested
    asyncapi: specs/hotel-events.yaml      # next to this file, or https://…
    operation: onBookingRequested          # starts a process per message
    variables: { guest: "${data.guest}" }

steps:
  - id: ask-payment
    type: PUBLISH_EVENT
    name: Ask for the payment
    preconditionStepId: start
    event:
      asyncapi: specs/hotel-events.yaml
      operation: requestPayment            # destination, type and key from the document
      payload: { bookingId: "${bookingId}", amount: "${total}" }
    awaitReply: {}                         # filled from the operation's reply (AsyncAPI 3)

  - id: room-ready
    type: WAIT_FOR_MESSAGE
    name: Wait until the room is ready
    preconditionStepId: ask-payment
    messageName: room-ready
    correlationExpression: bookingId
    onEvent: { asyncapi: specs/hotel-events.yaml, operation: onRoomReady }
```

## What the import takes from the document

The document is found as an [OpenAPI document](/guides/openapi-steps/) is: next to the workflow file (never outside its directory or Git source), in `workflow.specs.directories`, in `classpath:specs/`, or at an `https://` URL when `workflow.specs.allow-urls` is on. IDE test runs and the IDE export send it along. Both AsyncAPI 3.0 (operations by key) and 2.6 (operations by `operationId`, under `publish` or `subscribe`) are read; the direction is not enforced, because a document may describe either side of the conversation.

| What the step or trigger gets | Where it comes from |
|---|---|
| `destination` | The channel's `x-eventconductor-destination`, else the channel's id (3.0) or name (2.6) when it is a valid destination name (letters, digits, `.`, `_`, `-`). Otherwise the import fails and asks for one. It is the *logical* destination, mapped to a topic by `workflow.events.destinations.<name>`, never the channel's `address`. |
| `type` | The message's `x-eventconductor-type`, else its `name`, else its `messageId` (2.6) or its key. |
| `key` (PUBLISH_EVENT) | The payload's value at the message's `correlationId` location (`$message.payload#/bookingId` → the template you gave `bookingId`). |
| `correlationKey` (waits) | The `correlationId` location as a template over the event: `${data.bookingId}`, or `${extensions.x}` for `$message.header#/x`. |
| `businessKey` (triggers) | `<workflow>-${data.<correlation id>}`. |
| `awaitReply` (PUBLISH_EVENT) | An AsyncAPI 3 operation's `reply`: `onEvent` destination, type and correlation key; `messageName` (the reply's type); `correlationExpression` (the variable the request's correlation id is rendered from, when it is a single `${variable}`). |

Whatever you write yourself wins: a step's own `destination`, `type`, `key`, `correlationKey`, `businessKey` or `awaitReply` fields are kept. Each expanded block keeps `asyncapi` and `operation` and gains `asyncapiSha256`, the SHA-256 of the document's canonical JSON: a reformat keeps the definition's version, a change in the document mints a new one.

## What is checked

- **On import**, a literal `payload` of a `PUBLISH_EVENT` against the message's payload schema: required members missing, members the schema does not have when it says `additionalProperties: false`, and literals of the wrong type. A `${…}` template can render anything and is not checked.
- **On every event**, for an AsyncAPI trigger: the event's `data` against the message's payload schema (stored with the trigger as `messageSchema`; `$ref`s into `components/schemas` work). An event that does not fit starts nothing; its receipt is an `ERROR` that lists the problems, as for any other rejected event.

The Maven plugin's `validate` accepts these blocks in their written form (no destination or type needed when `asyncapi` and `operation` are there); the engine checks the expanded result.

## Export a workflow's AsyncAPI document

Every workflow has an AsyncAPI 3.0 description: what it publishes, what starts it, what it waits for, and the tasks it dispatches.

- each `PUBLISH_EVENT` is a `send` operation (its message's payload schema read from the payload it writes, an `awaitReply` with an `onEvent` as the operation's `reply`);
- each event trigger, `WAIT_FOR_MESSAGE` with `onEvent` and reply wait is a `receive`;
- each `ACTION` is a `send` on `task.<topic>`, its payload the task contract's `input` when the contract is known.

Channels are keyed by destination and carry `x-eventconductor-destination`, and messages carry `x-eventconductor-type`, so the exported document reads back into the same steps.

| From | How |
|---|---|
| A deployed definition | `GET /workflow/api/definitions/{id}/asyncapi` (`?format=yaml` for YAML). |
| A definition as written | `POST /workflow/api/asyncapi` with `{definition, specs}`: expanded as on import, nothing deployed. |
| The build | `mvn io.mateu.workflow:workflow-maven-plugin:export-asyncapi` writes `target/asyncapi/<id>.asyncapi.yaml` for every workflow under `src/main/resources/workflows` (task inputs from `src/main/resources/tasks`; `-Deventconductor.asyncapi.workflow=<id>` for one). A block that leaves destination and type to its AsyncAPI document is exported as a `$ref` to that document's operation. |
| The IDE | *EventConductor: Export AsyncAPI* (VS Code: command palette and explorer; IntelliJ: editor, tab, project view and *Tools*) sends the editor's text and the documents it names to the configured engine and opens the result as an unsaved YAML editor. |

The engine endpoints use the same `X-Api-Key` rule as the rest of `/workflow/api`.

## In the graph editor

`PUBLISH_EVENT` and `WAIT_FOR_MESSAGE` have an **AsyncAPI operation** field: the document, then an operation picked from it, with what the import will take from it (destination, type, correlation, payload members, reply). The START panel lists **Message triggers (AsyncAPI)**: id, document, operation and business key. Filters and variable mappings stay in the YAML.
