---
title: Polling Triggers
description: Start a process for each new row, issue or record of an API that cannot push — a trigger that polls on a schedule, through the HTTP worker, with a cursor, de-duplication, back-off and an incident when it keeps failing.
---

Many systems a business runs on cannot call you: a partner's booking sheet, a ticketing tool on a plan without webhooks, a legacy REST API. A **polling trigger** asks such a system every few minutes "what is new?" and starts **one process per new item** — each item once, however often it is seen again.

```yaml
id: partner-bookings
name: Bookings from the partner sheet
triggers:
  - id: partner-rows
    poll:
      every: PT5M                          # ISO-8601 duration, at least PT10S
      http:                                # an HTTP_CALL's http block: connection, auth, query…
        connection: partner-sheet
        method: GET
        path: /rows
        query:
          since: "${cursor}"               # the cursor of the last poll ('' the first time)
        auth:
          credential: partner-sheet        # a stored credential, bound to the sheet's host
      items: body.values                   # JEXL: the list of items in the answer
      itemId: "${item[0]}"                 # what makes an item the same item next time
      cursor: "${max(map(items, i -> i[2]))}"   # optional: what the next poll asks from
    businessKey: "partner-booking-${data[0]}"
    variables:
      bookingId: "${data[0]}"
      guest: "${data[1]}"
steps:
  - id: start
    type: START
    name: Start
  - id: welcome
    type: ACTION
    name: Send the guest a welcome note
    preconditionStepId: start
  - id: end
    type: END
    name: End
    preconditionStepId: welcome
```

A poll trigger is a [trigger](/guides/domain-event-triggers/) like any other: `filter`, `businessKey`, `variables` and `startPolicy` work the same, over the item (`data`) instead of an event's payload, it can be paused and resumed on the **Events** page, and every item started is a receipt there.

## Enabling it

The scheduler and its state are the opt-in module `integration-polling`, beside the engine:

```xml
<dependency>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>integration-polling</artifactId>
</dependency>
```

Without the module a poll trigger is accepted (validated, listed on the Events page as *"runs where integration-polling is installed"*) and never polled.

## Where the call runs

The engine **never calls out**. Each poll is a task, `http-poll@1`, served by the HTTP worker — the same `worker-http` that runs `HTTP_CALL`:

- **embedded**: in the application's own pod, as `HTTP_CALL` is;
- **kafka**: on the `http-calls` topic, served by the orchestrator's built-in workers or by `http-worker-standalone-app`. Egress stays wherever HTTP calls already go.

So a poll goes through exactly the same guards as an `HTTP_CALL`: named connections, `workflow.http.allowed-hosts`, no internal addresses, credentials bound to hosts, `auth: { credential }` from the [credential store](/guides/credentials/), `${secret:NAME}` from `workflow.http.secrets`. A secret is never part of what is stored, logged or shown.

## Fields

| Field | Required | Meaning |
|---|---|---|
| `every` | yes | How often, as an ISO-8601 duration. At least `PT10S`. |
| `http` | yes | The request, as an `HTTP_CALL`'s `http` block — without `output` or `retryOn` (the poll's own back-off replaces retries). Templates see `cursor`, `lastRunAt` and `now`. |
| `items` | no | JEXL over `{status, headers, body, cursor}` giving the list of items. Absent: the body itself must be the list. |
| `itemId` | yes | A template over `item` that identifies an item. Two items with the same id are the same item. |
| `cursor` | no | A template over `items` (the items kept), `status`, `headers`, `body` and `cursor` (the previous one), rendered after each successful poll. Empty or absent keeps the previous cursor. |
| `initial` | no | `skip` (default): the first poll only learns what is already there — nothing starts. `start`: the first poll starts a process for every item it finds. |
| `maxItems` | no | Most items read per poll, the first ones of the answer (1–10000; default `workflow.poll.max-items`, 500). The rest are reached on the next polls **as the cursor moves past them** — so an API that can answer more than `maxItems` items needs a `cursor`, and should list oldest first. |

A poll trigger needs an `id` and has neither `destination` nor `type`.

## Polling a connector operation

`poll.http` can name a [connector](/guides/connectors/) operation instead of writing the request — a list endpoint, polled for what is new. It is expanded on import as a step's is: the operation's request, its credential types (`accepts`), its `errorWhen` and named errors (a named error fails the poll, which backs off); not its `output` or `retryOn`, which a poll does not take. The inputs are templates over `cursor`, `lastRunAt` and `now`.

```yaml
id: new-overbookings
name: Handle each overbooking issue
version: 1
triggers:
  - id: overbooking-issues
    poll:
      every: PT2M
      http:
        operation: jira/issues.search
        auth: { credential: jira-revenue }
        input:
          site: acme-hotels
          jql: "project = REV AND labels = overbooking AND statusCategory = 'To Do' ORDER BY created ASC"
      items: body.issues                  # the response, as the API answers it
      itemId: "${item.key}"
    businessKey: "overbooking-${data.key}"
    variables:
      issueKey: "${data.key}"
      summary: "${data.fields.summary}"
steps:
  - id: start
    type: START
    name: Start
  - id: handle
    type: USER_TASK
    name: Agree an option with the guest
    formId: overbooking-option
    preconditionStepId: start
  - id: end
    type: END
    name: End
    preconditionStepId: handle
```

`items` reads the raw response (`body.issues`), not the operation's named outputs. `eventconductor:validate` checks the operation and its inputs at build time, as for a step. The [example gallery](/guides/integration-examples/) has complete ones.

## Trying a poll

`POST /workflow/api/try/poll` with `{definition, triggerId, cursor, mode}` renders the poll's request for a sample cursor — or, with `mode: execute`, makes it through the HTTP worker and answers the items it would find (id and data), the next cursor and whether the list was cut. Nothing is recorded as seen and no process starts. Same switches and guards as [trying a step](/guides/trying-a-step/).

## Each item once

Two mechanisms, and you usually want both:

- **The cursor** makes the request small: `since=${cursor}`, an `updated_after`, a page token in a header (`cursor: "${headers['x-next-page']}"`). Use the item's own timestamp or sequence, never the clock.
- **The seen-items table** makes it exact. Every item id the trigger has started a process for is remembered (hashed) per trigger, and refreshed each time it is seen again; ids not seen for `workflow.poll.seen-retention` (30 days) are forgotten. An API that answers `>=` on a timestamp, or that has no cursor at all, still starts each item once.

On top of that, each item is handed to the engine as an inbound event whose id is the item id, so the usual receipts and `startPolicy` apply too.

### Items the trigger does not take

Only what the trigger has dealt with is remembered: an item that started a process, that already had, or that the `filter` left out.

- **The trigger is paused, or its workflow disabled, while a poll is on its way**: the items it brings start nothing, are not remembered, and the cursor stays where it was. They start once the trigger is back. (The first poll with `initial: skip` starts nothing in any case, and does learn what is there.)
- **The trigger refuses an item** — its `filter` or a template fails, its business key is over 255 characters or belongs to another workflow: an `ERROR` in *Received events*, with the reason. The other items start and the cursor moves on. The item is not tried again on every poll, but **once the trigger changes** (or the `version` or `startPolicy` of its workflow): the next poll goes back to the cursor the first refused item was read with and reads forward from there. What had started does not start again. For that the request must depend on `${cursor}`, not on `${lastRunAt}` or `${now}`, and the correction must come within `workflow.poll.seen-retention`; without a cursor, the item starts if the source still returns it.

## When it fails

A poll that fails — the API answers 5xx or 401, the items are not a list, an item has no id, the worker does not answer within `workflow.poll.reply-timeout` — changes nothing: no cursor moves, no item is marked seen. The next poll is **backed off**: `every × 2`, `× 4`, up to `× workflow.poll.max-backoff-factor` (8). After `workflow.poll.failure-threshold` (5) failures in a row the trigger raises an **incident**:

- the Events page shows it **Failing**, with the error and the count;
- an `ERROR` log line with `INCIDENT` and the trigger;
- the gauge `eventconductor.poll.incidents` counts triggers failing past the threshold (and `eventconductor.poll.runs{outcome}` counts every run).

The first successful poll clears it. The reason shown is the HTTP worker's, as for an `HTTP_CALL`: method, URL without its query, status and the start of the response body — never a request header.

## More than one node

Any number of engine nodes can run the module: a node **claims** a due poll with a conditional update on the trigger's row (only one wins), and a lease of `reply-timeout` covers a node that dies mid-poll. A late answer to an expired claim is ignored. The state — cursor, failures, seen items — is in the engine's database (tables `poll_trigger_state` and `poll_trigger_seen`, applied by the module's own migrations with history table `flyway_polling_history`), so a restarted node goes on where the last one stopped. Without a database (memory persistence) the state is the node's own.

## Operating

- **Pause / resume**: the Events page, as for any trigger. A paused poll trigger is not polled.
- **Poll now**: `POST /workflow/api/poll-triggers/{workflowId}/{triggerId}/run` makes it due immediately; `GET /workflow/api/poll-triggers` lists every poll trigger's state (cursor, last outcome, failures, next run).
- **In the console**: **Integrations → Polling** shows the same state per trigger — status, last and next poll, what the last one found, its cursor and last error — and **Run now** on the selected ones.
- **Change the definition**: the state is kept by trigger id. Changing `itemId` means previously seen items are no longer recognised — give the trigger a new id with `initial: skip` instead.

## A loop in a process instead

When the polling has a natural end — wait until *this* order ships — do not use a trigger: a process with an `HTTP_CALL`, a `CHOICE` and a `TIMER` that loops back polls for exactly as long as it needs to, and its history shows every attempt. A polling trigger is for "forever, for everything new".
