---
title: Integrations (iPaaS)
description: The integration platform built on top of EventConductor — stored credentials and OAuth2, connectors and the bundled pack, polling triggers, TRANSFORM and trying a step — how the pieces fit, what is engine and what is opt-in.
---

EventConductor is a workflow engine. On top of it sits an **integration layer** — the part of an iPaaS that connects SaaS APIs: *"when a row is added to this sheet, look it up in the PMS, tell the front desk on Slack, let a person decide, write the result back"*. It reaches the use cases people use n8n or Zapier for, without giving up what those tools lack: durable state, sagas with compensation, human tasks, a distributed mode, and running processes you can operate.

```yaml
id: partner-bookings
name: Look after the bookings a partner adds to its sheet
version: 1
triggers:
  - id: partner-rows
    poll:                                              # polling trigger: one process per new row
      every: PT5M
      http:
        operation: google-sheets/values.get            # a connector operation…
        auth: { credential: partner-sheet }            # …with a stored OAuth2 credential
        input: { spreadsheetId: 1AbCdPartnerBookings, range: "Bookings!A2:E" }
      items: body.values
      itemId: "${item[0]}"
    businessKey: "partner-booking-${data[0]}"
    variables: { bookingId: "${data[0]}", guestName: "${data[1]}", arrival: "${data[2]}", nights: "${data[3]}" }
steps:
  - { id: start, type: START, name: New partner booking }
  - id: shape
    type: TRANSFORM                                    # reshape data, no worker
    name: Prepare the announcement
    preconditionStepId: start
    set:
      arrivalText: "${formatDate(arrival, 'EEEE d MMMM')}"
  - id: announce
    type: HTTP_CALL
    name: Tell the front desk
    preconditionStepId: shape
    http:
      operation: slack/chat.postMessage                # from the bundled connector pack
      auth: { credential: slack-frontdesk }
      input:
        channel: "#front-desk"
        text: "${guestName} arrives ${arrivalText} for ${nights} nights (partner booking ${bookingId})"
  - id: welcome
    type: USER_TASK                                    # a person stays in the loop
    name: Prepare the welcome
    formId: partner-welcome
    preconditionStepId: announce
  - { id: end, type: END, name: End, preconditionStepId: welcome }
```

More complete ones are in the [example gallery](/guides/integration-examples/).

## The pieces

| Piece | What it gives you | Where it lives | Guide |
|---|---|---|---|
| **`TRANSFORM` + function library** | Reshape data in the engine: `map`, `filter`, `sum`, `groupBy`, `formatDate`, `urlEncode`, `formEncode`… in any template and guard | engine | [Transforming Data](/guides/transforming-data/) |
| **Stored credentials** | API keys, tokens, basic and OAuth2 client credentials created and rotated at runtime, encrypted, bound to hosts, audited; a step names one: `auth: { credential: NAME }` | `integration-credentials` | [Stored Credentials](/guides/credentials/) |
| **OAuth2 authorization code** | A person consents in a browser; the engine refreshes the token (one refresher, rotated refresh tokens kept); `NEEDS_REAUTH` becomes an incident | `integration-credentials` | [OAuth2](/guides/credentials/#oauth2-authorization-code) |
| **Connectors** | `.ecconnector.yaml` files describing an HTTP API's typed operations; a step names `slack/chat.postMessage` and is expanded on import into a plain `HTTP_CALL`, pinned to a version | `integration-connectors` | [Connectors](/guides/connectors/) |
| **Connector generator** | An `.ecconnector.yaml` from an OpenAPI 3 document: Maven goal `generate-connector` or a CLI jar | `connector-generator`, Maven plugin | [Generating from OpenAPI](/guides/connectors/#generating-a-connector-from-openapi) |
| **Connector pack** | Slack, Microsoft Teams, Microsoft Outlook, Google Sheets, Gmail, Google Calendar, Jira, GitHub, Stripe, HubSpot, Salesforce, Shopify, Zendesk, Twilio, SendGrid, Notion, Airtable | `connectors` | [Connector Pack](/guides/connector-pack/) |
| **Polling triggers** | One process per new item of an API that cannot push: cursor, de-duplication, back-off, incidents; a poll can name a connector operation | `integration-polling` (+ `http-poll@1` in `worker-http`) | [Polling Triggers](/guides/polling-triggers/) |
| **`errorWhen` and named errors** | An API's own failures by name (`channel_not_found`, `card_declined`), retried only when the rule says so | engine + `worker-http` | [HTTP Calls](/guides/http-calls/#responses-failures-and-retries) |
| **Try a step** | Render or execute one step — or a poll's call — of the definition you are editing, from a ▶ in the IDE | engine (+ IDE plugins) | [Trying a Step](/guides/trying-a-step/) |

## The Integrations menu

The modules bring their pages to the console as one more top-level menu, **Integrations**: *Credentials*,
*OAuth2 apps*, *Connectors* and *Polling*, each present when its module is. The administration console
(`/_workflow-admin`) and the standalone orchestrator show it; with none of the modules it is not there.

An application that embeds the engine's menu (`@Menu WorkflowMenu workflow`) adds it beside it:

```java
@UI("")
@Service
public class Home {

    @Menu
    WorkflowMenu workflow;

    @Menu
    Menu integrations;   // io.mateu.uidl.data.Menu

    public Home(ObjectProvider<ConsoleMenuEntry> entries) {
        integrations = ContributedMenus.integrations(entries);
    }
}
```

Beside, not inside: a menu three levels deep makes Mateu draw the application as tiles instead of a menu bar. A
module of your own adds a page the same way the iPaaS modules do: declare the page on a field of a small class, and
publish a `ConsoleMenuEntry` bean (`ConsoleMenuEntry.integration(order, label, holderClass, fieldName)`).

## Engine below, integration layer on top

The engine only gained **generic primitives** any workflow benefits from: `TRANSFORM` and the function library, a credential-resolution port, `errorWhen` / named errors on `HTTP_CALL`, an import hook that expands definitions (`WorkflowDefinitionExpander`), the hooks a poll feeds (detached tasks, `receiveForTrigger`, trigger health), and the try-a-step endpoint. Everything that makes it an integration platform is an **opt-in module** — nothing on the classpath, nothing changes:

```xml
<!-- the iPaaS layer: add the ones you use -->
<dependency><groupId>io.mateu.workflow</groupId><artifactId>integration-credentials</artifactId></dependency>
<dependency><groupId>io.mateu.workflow</groupId><artifactId>integration-connectors</artifactId></dependency>
<dependency><groupId>io.mateu.workflow</groupId><artifactId>connectors</artifactId></dependency>
<dependency><groupId>io.mateu.workflow</groupId><artifactId>integration-polling</artifactId></dependency>
```

Two consequences worth knowing:

- **Nothing new runs.** A connector step is an `HTTP_CALL` once imported; a poll is an `http-poll@1` task served by the same HTTP worker. Retries, the SSRF host guard, metrics, logs and the kafka topology are those of `HTTP_CALL` — in kafka mode egress stays on the `http-calls` workers, and the engine pod never calls out.
- **Secrets never reach a definition or a process.** A definition names a credential; the HTTP worker receives the material at call time (an OAuth2 credential: only the access token), always bound to the credential's hosts. Nothing is written to variables, the outbox or a log.

The standalone orchestrator image (`orchestrator-standalone-app`, the compose demo) and the `dev-app` ship with the four modules; the credential store stays off until it has a master key (`WORKFLOW_CREDENTIALS_MASTER_KEY`, 32 random bytes in base64).

## How an integration is built

1. **Credentials** — an operator creates them (`POST /workflow/api/credentials`), or a person consents to an OAuth2 app (`POST /workflow/api/oauth2/authorizations`, open the URL).
2. **Connectors** — use the pack, generate one from the API's OpenAPI document, or write an `.ecconnector.yaml` by hand. `eventconductor:validate` checks steps against them at build time.
3. **The definition** — a trigger (polling, [domain event](/guides/domain-event-triggers/), [webhook](/guides/webhooks/), [schedule](/guides/scheduling-and-deadlines/)), then steps: connector calls, `TRANSFORM`, `CHOICE`, `USER_TASK`, `LLM_CALL`, compensation where something must be undone.
4. **Try it** — ▶ on a step in VS Code or IntelliJ, against samples kept next to the definition; or `POST /workflow/api/try/poll` for a poll's call.
5. **Operate it** — incidents (a refused OAuth2 refresh, a named error), retries, the Events page (a failing poll), the audit of every credential.

## Coming from another tool

- [Coming from n8n](/guides/coming-from-n8n/) — n8n nodes and concepts, and what each becomes here.
- [Integration over Apache Camel](/guides/camel-integration/) — for protocols that are not HTTP APIs (SFTP, JMS, AMQP, MQTT, SOAP…) and for Camel or MuleSoft users.
- [Batch Data Automation](/guides/batch-data-automation/) — files, SQL and scheduled batches.
