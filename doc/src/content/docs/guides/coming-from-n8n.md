---
title: Coming from n8n
description: n8n nodes and concepts mapped to EventConductor — triggers, the HTTP Request node, app nodes, Edit Fields, Code, If/Switch/Merge, Wait, sub-workflows, error workflows, credentials, pinned data — and where the models differ.
---

If you build automations in [n8n](https://n8n.io), most of what you know carries over: a trigger starts a run, nodes call APIs and reshape data, branches decide. This page maps n8n's nodes and concepts to EventConductor's triggers, steps and connectors, and says where the two differ on purpose.

The short version: an n8n workflow is a **definition** (`*.ec.yaml`, kept in git, edited in VS Code or IntelliJ with a live graph); an n8n execution is a **process** — durable, resumable after a crash, and operable while it runs (retry, skip, migrate, update its variables).

## Triggers

| n8n | EventConductor |
|---|---|
| Webhook | [`webhook-gateway`](/guides/webhooks/) (generic, GitHub, signature checks) feeding a trigger, or `POST /workflow/api/...` to start a process |
| Schedule Trigger | [`schedules`](/guides/scheduling-and-deadlines/) — cron on the definition |
| App triggers that poll an API (a new row, a new issue…) | [Polling trigger](/guides/polling-triggers/): `poll:` with a request — raw or a [connector operation](/guides/polling-triggers/#polling-a-connector-operation) — `items`, `itemId`, a cursor. One process per new item, each item once, back-off and an incident when it keeps failing |
| App triggers that receive the SaaS's webhooks | The webhook gateway, as above |
| Execute Sub-workflow Trigger | A `PROCESS` step calls the definition; or a [domain-event trigger](/guides/domain-event-triggers/) |
| n8n Form Trigger | A [form](/guides/form-definitions/) and a `USER_TASK`, or start the process from your own UI |
| Kafka / RabbitMQ / MQTT triggers | [Domain-event triggers](/guides/domain-event-triggers/) (Kafka), [Camel triggers](/guides/camel-integration/) for the rest |

## Nodes

| n8n | EventConductor |
|---|---|
| HTTP Request | [`HTTP_CALL`](/guides/http-calls/) — connections, auth, `${secret:…}`, SSRF host guard, `errorWhen` and named errors |
| App nodes (Slack, Google Sheets, Gmail, Jira, GitHub, Stripe…) | [Connector](/guides/connectors/) operations — `http: { operation: slack/chat.postMessage, input: {...} }`. The [pack](/guides/connector-pack/) covers the first ones; generate more from an OpenAPI document, or write an `.ecconnector.yaml` |
| Edit Fields (Set), Rename Keys | [`TRANSFORM`](/guides/transforming-data/) — `set:` / `unset:` |
| Filter, Sort, Limit, Remove Duplicates, Aggregate, Summarize, Split Out | Function library in any template: `filter`, `sortBy`, `distinct`, `groupBy`, `sum`, `count`, `map`, `flatten`, `chunk` |
| Date & Time | `formatDate`, `parseDate`, `addDuration` |
| Code (JavaScript / Python) | No code step in the engine, by design. The function library covers data shaping; anything more is a [worker](/guides/workers/) in any language — Java, or Python/Node over [HTTP](/guides/http-workers/) — tested and deployed like code |
| If | `CHOICE` with guarded branches, or a precondition `expression` |
| Switch | `CHOICE`: first satisfied guard wins, an unguarded branch is the default |
| Merge | `JOIN` (`AND` waits for every branch, `XOR` for the one taken) |
| Loop Over Items (Split in Batches) | [`forEach`](/guides/loops-and-multi-instance/) on a step — sequential or parallel, with limits — or a sub-process per item |
| Wait | `TIMER` (a duration or a date), `WAIT_FOR_MESSAGE` (an event, a webhook), a `USER_TASK` |
| Send and Wait for Response (approval in Slack, e-mail…) | A `USER_TASK` with [assignment and escalation](/guides/human-tasks-assignment-and-escalation/); post to Slack/Teams with a connector so people know there is a task |
| Execute Sub-workflow | `PROCESS` (another definition, or an inline one) |
| Respond to Webhook | [Synchronous invocation](/guides/synchronous-invocation/) with `REPLY` |
| Stop And Error | An `END` step, or a step that fails into an incident |
| AI Agent, LLM chains | [`LLM_CALL`](/guides/llm-calls/) (structured output into variables), [agents in workflows](/guides/workflow-agents/) |
| No Operation | Not needed: `JOIN` or a direct edge |

## Concepts

| n8n | EventConductor |
|---|---|
| Expressions `{{ $json.total }}` | Templates `${total}` over process variables; [JEXL](/guides/payload-templates/), sandboxed, with the function library |
| Items: each node runs once per item | Not copied. A process has variables; a list is a variable, and `forEach` is the explicit "once per item" |
| Credentials (encrypted with the instance's encryption key) | [Stored credentials](/guides/credentials/): encrypted under a master key, **bound to the hosts they may reach**, audited, rotated at runtime; MCP and REST never return a secret |
| OAuth2 credentials ("Connect my account") | `oauth2-authorization-code` credentials: a person consents, the engine refreshes the tokens (once across nodes, rotated refresh tokens kept), `NEEDS_REAUTH` becomes an incident with the fix in its message |
| Run a single node, pinned data | [Try a step](/guides/trying-a-step/): ▶ on a step in the IDE, render or execute it against samples in `<name>.ec.samples.yaml` (kept in git); chain mode feeds one try's output into the next |
| Node settings: retry on fail, continue on error | `retries` on the step (with backoff), `HTTP_CALL` `retryOn` and named errors retried only when marked `retryable`; a timeout can route on (`onTimeoutStepId`); a failure stops the process at an incident instead of continuing with bad data |
| Error workflow (Error Trigger) | Incidents on the failed step: retry, skip or fix and resume the **same** process; [compensation](/guides/retries-timeouts-compensation/) to undo what was done |
| Executions list | Processes: search, history of every step, variables, incidents, [bulk operations](/guides/searching-and-bulk-operations/) |
| Workflow versions / activation | Definition versions (running processes keep theirs, or are [migrated](/guides/migrating-running-processes/)); pause/resume a definition or a trigger |
| Queue mode (Redis + workers) | `kafka` mode: the engine, built-in workers and your workers over Kafka, Postgres for state; [sharding](/guides/sharding/) beyond one database |
| Editor canvas | IDE plugins with a live graph next to the YAML; the admin console shows definitions and running processes read-only |

## The same automation, both ways

*"When a partner adds a booking to the shared sheet, tell the front desk on Slack and have someone prepare the welcome."*

In n8n: a Google Sheets trigger (row added), an Edit Fields node, a Slack node, and a Slack *Send and Wait for Response* for the person. In EventConductor:

```yaml
id: partner-welcome
name: Welcome the guests a partner adds to its sheet
version: 1
triggers:
  - id: partner-rows
    poll:
      every: PT5M
      http:
        operation: google-sheets/values.get
        auth: { credential: partner-sheet }        # oauth2-authorization-code, consented once
        input: { spreadsheetId: 1AbCdPartnerBookings, range: "Bookings!A2:D" }
      items: body.values
      itemId: "${item[0]}"
    businessKey: "partner-booking-${data[0]}"
    variables: { bookingId: "${data[0]}", guestName: "${data[1]}", arrival: "${data[2]}", roomType: "${data[3]}" }
steps:
  - { id: start, type: START, name: New row }
  - id: shape
    type: TRANSFORM
    name: Edit fields
    preconditionStepId: start
    set:
      arrivalText: "${formatDate(arrival, 'EEE d MMM')}"
      roomLabel: "${upper(roomType)}"
  - id: notify
    type: HTTP_CALL
    name: Tell the front desk
    preconditionStepId: shape
    http:
      operation: slack/chat.postMessage
      auth: { credential: slack-frontdesk }
      input:
        channel: "#front-desk"
        text: "${guestName} arrives ${arrivalText} (${roomLabel}) — task 'Prepare the welcome' is waiting"
  - id: prepare
    type: USER_TASK
    name: Prepare the welcome
    formId: partner-welcome
    preconditionStepId: notify
    assignment:
      candidateGroups: [front-desk]
      dueDate: PT4H
  - { id: end, type: END, name: End, preconditionStepId: prepare }
```

What you get beyond the n8n version: the row is never processed twice (seen-items), a Slack outage is retried and then an incident on that one booking rather than a failed execution, the person's task survives restarts and escalates when overdue, and the whole run is a process you can find by its business key.

## Where they differ, on purpose

- **Definitions are files.** Reviewed in pull requests, validated at build time (`eventconductor:validate` checks connector operations and their inputs), deployed like code. There is no browser canvas that edits them.
- **No code step in the engine.** Data shaping is the function library; code is a worker, so it gets tests, a deployment and its own scaling — and the engine's sandbox stays small.
- **State is durable.** A process waits for days on a person or a timer at no cost, survives restarts, and is operated where it failed — not re-run from the start.
- **Egress is controlled.** Every HTTP call and poll goes through the HTTP worker's host guard, and a credential is only ever sent to the hosts it is bound to — a definition author can name a credential but cannot aim it elsewhere.

See [Integrations](/guides/integrations/) for how the pieces fit, and the [example gallery](/guides/integration-examples/) for complete integrations.
