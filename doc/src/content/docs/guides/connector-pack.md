---
title: Connector Pack
description: The bundled connectors — Slack, Microsoft Teams, Microsoft Outlook, Google Sheets, Gmail, Google Calendar, Jira, GitHub, Stripe, HubSpot, Salesforce, Shopify, Zendesk, Twilio, SendGrid, Notion and Airtable — their operations, inputs, outputs and named errors, with an example definition for each.
---

The **connector pack** is the opt-in module `connectors`: a jar of [`.connector.yaml`](/guides/connectors/) files for the APIs integrations use most, released with the engine. It holds data only — no code — so with it on the classpath beside `integration-connectors`, a step names an operation and the engine expands it on import into a plain `HTTP_CALL`:

```yaml
- id: hold
  type: HTTP_CALL
  name: Hold the deposit
  preconditionStepId: start
  http:
    operation: stripe/paymentIntents.create
    auth: { credential: stripe-hotel }
    input:
      amount: "${depositCents}"
      currency: eur
      customer: "${stripeCustomerId}"
      paymentMethod: "${stripePaymentMethodId}"
      captureMethod: manual
      metadata: { bookingId: "${bookingId}" }
    output:
      depositIntentId: paymentIntentId
```

Each operation is the most useful slice of its API, not all of it. For anything else, write your own connector (or let [`eventconductor:validate`](/reference/maven-plugin/) check it), or call the API with a plain [`HTTP_CALL`](/guides/http-calls/).

## Enabling

```xml
<dependency>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>integration-connectors</artifactId>
  <version>${eventconductor.version}</version>
</dependency>
<dependency>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>connectors</artifactId>
  <version>${eventconductor.version}</version>
</dependency>
```

To have `eventconductor:validate` check steps against the pack at build time, add `connectors` to the plugin's `<dependencies>` as well (see [Validation](/guides/connectors/#validation)).

Every call needs a [stored credential](/guides/credentials/) of a type the connector accepts, **bound to the API's host** (`slack.com`, `graph.microsoft.com`, `sheets.googleapis.com`, `gmail.googleapis.com`, `<site>.atlassian.net`, `api.github.com`, `api.stripe.com`, `api.hubapi.com`, `<instance>.my.salesforce.com`, `<shop>.myshopify.com`, `<subdomain>.zendesk.com`, `api.twilio.com`, `api.sendgrid.com`, `api.notion.com`, `api.airtable.com`, `www.googleapis.com`).

## Credentials for each connector

| Connector | Usual credential | Notes |
|---|---|---|
| Slack | `bearer` — a bot token (`xoxb-…`) | Bot tokens do not expire unless you turn on token rotation; with rotation on, use an OAuth2 app instead |
| Microsoft Teams | `oauth2-authorization-code` | A user's (a service account's) delegated consent: Graph only lets a user post messages |
| Google Sheets, Gmail | `oauth2-authorization-code` | A Google OAuth client; a person of the Workspace consents once |
| Jira | `basic` — an account's e-mail + API token | Or OAuth 2.0 (3LO) with a `connection` to `https://api.atlassian.com/ex/jira/<cloudId>/rest/api/3` |
| GitHub | `bearer` — a fine-grained personal access token or an app installation token | |
| Stripe | `bearer` — a restricted key (`rk_…`) | Grant only the resources the processes use |
| HubSpot | `bearer` — a private app's access token (`pat-…`) | Or an OAuth2 app (`oauth2-authorization-code`; HubSpot's access tokens last 30 minutes, the engine refreshes them). Grant `crm.objects.contacts.read/write` and `crm.objects.deals.write` |
| Salesforce | `oauth2-client-credentials` — a connected (or external client) app's run-as user | Or `oauth2-authorization-code` (a user's consent, scopes `api refresh_token`). Token URI `https://<domain>.my.salesforce.com/services/oauth2/token`; a sandbox needs a `connection` to its host |
| Shopify | `api-key` — header `X-Shopify-Access-Token`, the app's Admin API token (`shpat_…`) | Shopify does not take `Authorization: Bearer`. Grant `read_customers`, `write_customers`, `read_orders`, `write_orders`, `write_gift_cards` as needed |
| Zendesk | `basic` — an agent's e-mail + `/token` as the user, an API token as the password | Or an OAuth2 app (`oauth2-authorization-code`, scopes `tickets:read tickets:write users:read`) |
| Twilio | `basic` — an API key's SID (`SK…`) + secret, or the Account SID + Auth Token | `accountSid` (`AC…`) is an input of every operation — it is in the path — also with an API key |
| SendGrid | `bearer` — an API key (`SG.…`) | Restricted to Mail Send and Marketing; the `from` must be a verified sender or on an authenticated domain |
| Microsoft Outlook | `oauth2-authorization-code` (a mailbox user's consent, acts on `/me`) or `oauth2-client-credentials` (application `Mail.Send`, `Mail.Read`, `Calendars.ReadWrite`) | With application credentials give `mailbox` (a UPN) and restrict the app to the hotel's mailboxes with an Exchange application access policy |
| Notion | `bearer` — an internal integration's secret (`ntn_…`) | Share each database with the integration (⋯ → Connections), or it answers `object_not_found`. A public integration uses `oauth2-authorization-code` (Notion has no scopes) |
| Airtable | `bearer` — a personal access token (`pat…`) with `data.records:read` / `data.records:write` on the base | Or an Airtable OAuth integration (`oauth2-authorization-code`, same scopes) |
| Google Calendar | `oauth2-authorization-code` | The same Google OAuth client as Sheets and Gmail, scope `https://www.googleapis.com/auth/calendar.events`, host `www.googleapis.com` |

A connector that lists `oauth2-authorization-code` also accepts a `bearer` credential holding a token you obtained elsewhere — fine for a test, but nobody refreshes it.

For the OAuth2 ones, register the app once and have the account's owner consent ([OAuth2 authorization code](/guides/credentials/#oauth2-authorization-code)); the engine refreshes the token from then on, and a revoked consent becomes an incident that says how to re-authorise:

```yaml
workflow:
  credentials:
    master-key: ${CREDENTIALS_MASTER_KEY}
    oauth2:
      redirect-uri: https://engine.acme-hotels.example/workflow/oauth2/callback
      apps:
        google:                                    # Google Sheets and Gmail
          authorization-uri: https://accounts.google.com/o/oauth2/v2/auth
          token-uri: https://oauth2.googleapis.com/token
          client-id: ${GOOGLE_CLIENT_ID}
          client-secret: ${GOOGLE_CLIENT_SECRET}
          scopes: [https://www.googleapis.com/auth/spreadsheets, https://www.googleapis.com/auth/gmail.send]
          authorization-parameters: { access_type: offline, prompt: consent }   # so Google returns a refresh token
          hosts: [sheets.googleapis.com, gmail.googleapis.com]
        microsoft:                                 # Microsoft Teams (Graph, delegated)
          authorization-uri: https://login.microsoftonline.com/${AZURE_TENANT_ID}/oauth2/v2.0/authorize
          token-uri: https://login.microsoftonline.com/${AZURE_TENANT_ID}/oauth2/v2.0/token
          client-id: ${AZURE_CLIENT_ID}
          client-secret: ${AZURE_CLIENT_SECRET}
          scopes: [offline_access, ChannelMessage.Send, ChatMessage.Send]
          hosts: [graph.microsoft.com]
```

```bash
# the account owner opens the returned authorizationUrl and consents
curl -X POST $ENGINE/workflow/api/oauth2/authorizations -H "X-Api-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{ "credential": "partner-sheet", "app": "google", "description": "Tour operator booking sheet" }'
```

Microsoft rotates refresh tokens at every refresh: the engine keeps the new one in the same write and refreshes once across all nodes, so a credential is never left holding a dead token.

## Behaviour worth knowing

- **Retries are safe where the API makes them safe.** Every attempt of an `HTTP_CALL` carries the same `Idempotency-Key` (the step execution's id); Stripe honours it, so a retried charge is never charged twice. A rate limit (`429`, GitHub's `403` with `x-ratelimit-remaining: 0`, Gmail's `rateLimitExceeded`) is a named error with `retryable: true` — the request was refused, so retrying it is safe.
- **Sending is not retried blindly.** What posts, sends or creates and has no way to be told apart from a repeat has `retryOn: [connect]`: Slack and Teams messages, GitHub issues, comments and workflow runs, Jira issues and comments, `gmail/messages.send`, `google-sheets/values.append` and the others named below. After a `5xx` or a lost answer the message may be there, the e-mail may have gone. The step fails into an incident a person can look at and retry. What was certainly not sent (connection refused, DNS, TLS) or was refused by a rate limit is retried. Set the step's own `retryOn: [5xx, io]` if you prefer duplicates to gaps.
- **Errors by name.** Slack answers `200` with `"ok": false`: `errorWhen` turns that into a failure and named errors (`channel_not_found`, `not_in_channel`, …) tell the common ones apart; Stripe's declined card is `card_declined`, Jira's refused transition is `transition_not_allowed`. A named error is the step's error code — what an incident shows and what a step's own `errors` can override.
- **Gmail** sends a raw RFC 822 message through the media-upload endpoint. Line breaks are removed from header values (a variable cannot add a `Bcc:`), the subject is encoded for any language, and `html: true` sends an HTML body. For SMTP — any provider, no OAuth — use `worker-mail`'s built-in `send-email@1` task instead.
- **Microsoft Teams**: Graph only lets a *user* post channel and chat messages (delegated `ChannelMessage.Send` / `ChatMessage.Send`; application permissions are for migrations), so the credential is a user's — a service account's — token.
- **Jira**: `site` is an input (`acme` → `https://acme.atlassian.net`); only letters, digits and `-` of it reach the host name. Descriptions and comments are plain text, wrapped in the one-paragraph Atlassian Document Format v3 expects. An OAuth 2.0 (3LO) app calls `https://api.atlassian.com/ex/jira/<cloudId>/rest/api/3` instead: give the step a `connection` with that base URL.
- **Google Sheets**: the A1 range goes into the path percent-encoded, so sheet names with spaces work (`Group register 2026!A:G`); `values` is a list of rows.
- **Stripe**: bodies are form-encoded with `formEncode` (nested members in brackets, inputs not given left out); amounts are integers in the smallest currency unit. `paymentIntents.cancel` releases a hold — it is not a refund, and it is not a booking cancellation.
- **HubSpot**: `contacts.upsert` goes through the batch upsert endpoint keyed by e-mail, so repeating it never makes a second contact — it is retried like a read; `deals.create` and `notes.create` are not idempotent and have `retryOn: [connect]`. Properties go by their internal names (`firstname`, `lifecyclestage`, `dealstage`…); a deal is associated with its contact (type 3), a note with its contact (type 202).
- **Salesforce**: `instance` is an input — the org's My Domain name (`acme-hotels` → `https://acme-hotels.my.salesforce.com`); only letters, digits and `-` of it reach the host name. The API version is pinned (`v62.0`). A sandbox (`…--uat.sandbox.my.salesforce.com`) takes a `connection` with `https://<host>/services/data/v62.0`. `sobjects.create` has `retryOn: [connect]`; `sobjects.upsert` keyed by an External ID field is the repeatable way to create. `REQUEST_LIMIT_EXCEEDED` (the org's 24-hour API limit) is the named error `api_limit_exceeded`, not retried. SOQL has no parameters: keep values put into `soql` to ids and e-mails.
- **Shopify**: the Admin GraphQL API, version pinned (`2026-07`); `shop` is an input (`acme-hotels` → `https://acme-hotels.myshopify.com`), only letters, digits and `-` of it reach the host name. GraphQL answers `200` even when it fails: `errorWhen` fails the step on top-level `errors` (the `THROTTLED` cost limit is `throttled`, retried) and on the mutation's `userErrors` (`user_errors`). Values go as GraphQL variables, never into the query text. Ids are global ids (`gid://shopify/Order/…`). `giftCards.create` has `retryOn: [connect]` — a second card is money; its full code is only in that answer.
- **Zendesk**: `subdomain` is an input (`acme-hotels` → `https://acme-hotels.zendesk.com`); only letters, digits and `-` of it reach the host name. `tickets.create` is retried safely — Zendesk honours the `Idempotency-Key` every attempt carries; `tickets.update` usually adds a comment and has `retryOn: [connect]`, except a `409` (another update won, nothing written), which is `update_conflict` and retried. Comments are plain text; `publicComment: false` makes an internal note.
- **Twilio**: SMS and WhatsApp share the Messages resource and are form-encoded with `formEncode`; `messages.sendWhatsApp` adds the `whatsapp:` prefix itself. Outside WhatsApp's 24-hour window only an approved template goes (`contentSid` + `contentVariables`). A `201` means *accepted*, not delivered: read `twilio/messages.get` (`status`, `errorCode`) or set a `statusCallback`. Sends have `retryOn: [connect]` — the Messages API has no idempotency key.
- **SendGrid**: `mail.send` sends to one recipient, from a dynamic template (`templateId` `d-…` + `templateData`) or from `subject` + `text`/`html`; it answers `202` with no body, and `messageId` comes from the `X-Message-Id` header. Accepted is not delivered (bounces arrive through the Event Webhook, with your `customArgs`). It has `retryOn: [connect]`; `contacts.upsert` is keyed by e-mail, so it is retried, and is asynchronous (`contacts.importStatus`).
- **Microsoft Outlook**: every operation takes an optional `mailbox` — without it the call is on `/me` (delegated), with it on `/users/<mailbox>` (application credentials, where `/me` does not exist). `to`, `cc` and `attendees` are comma-separated addresses. `mail.send` answers `202` with no message id and has `retryOn: [connect]`; `events.create` requires a `transactionId`, with which Graph does not create the same event twice, so it is retried. `messages.list` filters with OData `$filter`; with `orderBy` too, Graph wants that property first in the filter (`InefficientFilter`).
- **Notion**: every request carries `Notion-Version: 2022-06-28` — the database endpoints (`parent.database_id`, `/databases/{id}/query`). Properties, filters and blocks are Notion's own JSON shapes, given as objects (`Status: { status: { name: Resolved } }`). `pages.create` and `blocks.children.append` have `retryOn: [connect]` (Notion takes no idempotency key); a `409 conflict_error` (a concurrent edit) and a `429` are retried.
- **Airtable**: `baseId` (`app…`) and `table` (name or `tbl…` id) are inputs, percent-encoded into the path, so table names with spaces work (`Function rooms`). `records.list` filters with an Airtable formula (`filterByFormula: "AND({Status} = 'Pending', {Guests} >= 40)"`); `typecast: true` lets Airtable turn strings into select options and dates. Airtable allows 5 requests a second per base: a `429` is retried (`rate_limited`); `records.create` has `retryOn: [connect]`.
- **Google Calendar**: the calendar id goes into the path percent-encoded (`primary`, `spa@acme.example`, `…@group.calendar.google.com`); times are RFC 3339 with an optional IANA `timeZone`. `events.insert` has `retryOn: [connect]` — give it an `eventId` of your own (5–1024 of `a-v`, `0-9`) and a repeat answers `409` (`already_exists`) instead of booking twice. `events.delete` treats `410 Gone` (deleted already) as success. `sendUpdates` defaults to `none`: Google e-mails nobody unless the step asks.

## Example definitions

Each connector has a complete example in [`modules/connectors/examples`](https://github.com/miguelperezcolom/eventconductor/tree/main/modules/connectors/examples), validated and expanded by the module's tests:

| Example | Connector | What it does |
|---|---|---|
| `vip-arrival-slack.ec.yaml` | Slack | Tells the front desk channel, DMs the guest's concierge, marks the post done when the room is ready. |
| `overbooking-teams.ec.yaml` | Microsoft Teams | Alerts the duty managers; a manager agrees an option with the guest (upgrade, partner hotel); the decision goes in the thread. |
| `booking-register-sheets.ec.yaml` | Google Sheets | Prices a group booking from a rate sheet, appends it to the register, marks the deposit received. |
| `booking-confirmation-gmail.ec.yaml` | Gmail | Sends the confirmation, then the check-in details three days before arrival. |
| `room-maintenance-jira.ec.yaml` | Jira | Opens a maintenance ticket; if it is not done in two hours, guest relations offer the guest a room move. |
| `website-incident-github.ec.yaml` | GitHub | Opens an incident issue, runs a diagnostics workflow, closes the issue once the fix is confirmed. |
| `deposit-hold-stripe.ec.yaml` | Stripe | Holds an incidentals deposit at check-in; at check-out captures the extras or releases the hold. |
| `group-inquiry-hubspot.ec.yaml` | HubSpot | Upserts the organiser of a group inquiry, opens a deal, logs the inquiry and the offer sales sent on the contact. |
| `corporate-booking-salesforce.ec.yaml` | Salesforce | Finds the company's account by its corporate rate code (sales links one when none has it) and upserts the booking as a `Booking__c` record. |
| `goodwill-voucher-shopify.ec.yaml` | Shopify | After a disrupted stay, the duty manager decides on a voucher; the guest is found (or created) as a shop customer and gets a gift card. |
| `lost-property-zendesk.ec.yaml` | Zendesk | Opens a ticket for a guest's lost item, housekeeping searches, the result is replied on the ticket. |
| `arrival-message-twilio.ec.yaml` | Twilio | On the arrival day sends the check-in details on WhatsApp (a template); if WhatsApp could not deliver them, sends them by SMS. |
| `returning-guest-sendgrid.ec.yaml` | SendGrid | At check-out adds a guest who opted in to the returning-guests list and sends a thank-you e-mail from a dynamic template. |
| `group-proposal-outlook.ec.yaml` | Microsoft Outlook | Sends a group proposal from the groups mailbox, books a call with the organiser, and two days later looks for a reply: a sales agent answers it, or a reminder goes out — the rooms stay on option. |
| `guest-complaint-notion.ec.yaml` | Notion | Logs a guest complaint in the guest-relations database, records what the duty manager agreed with the guest on the page, marks the case resolved. |
| `event-enquiry-airtable.ec.yaml` | Airtable | Adds a website event enquiry to the sales base, lists the function rooms that seat the party, records the proposal sales prepared. |
| `spa-appointment-google-calendar.ec.yaml` | Google Calendar | Puts a spa treatment in the therapist's calendar; the spa desk confirms with the guest, and the appointment is moved, or removed only when the guest decides to drop it. |

The Stripe one, whole:

```yaml
id: deposit-hold-stripe
name: Hold and settle an incidentals deposit
version: 1
steps:
  - id: start
    type: START
    name: Guest checks in
  - id: hold
    type: HTTP_CALL
    name: Hold the deposit
    preconditionStepId: start
    http:
      operation: stripe/paymentIntents.create
      auth: { credential: stripe-hotel }
      input:
        amount: "${depositCents}"
        currency: eur
        customer: "${stripeCustomerId}"
        paymentMethod: "${stripePaymentMethodId}"
        captureMethod: manual
        description: "Incidentals deposit, booking ${bookingId}"
        metadata:
          bookingId: "${bookingId}"
          room: "${roomNumber}"
      output:
        depositIntentId: paymentIntentId
        depositStatus: status
  - id: checkout-review
    type: USER_TASK
    name: Review the stay at check-out
    formId: checkout-extras
    preconditionStepId: hold
    assignment:
      candidateGroups: [front-desk]
  - id: owes
    type: CHOICE
    name: Extras to charge?
    preconditionStepId: checkout-review
  - id: capture
    type: HTTP_CALL
    name: Charge the extras
    preconditions:
      - stepId: owes
        expression: "extrasCents > 0"
    http:
      operation: stripe/paymentIntents.capture
      auth: { credential: stripe-hotel }
      input:
        paymentIntentId: "${depositIntentId}"
        amountToCapture: "${extrasCents}"
      output:
        chargedCents: amountReceived
  - id: release
    type: HTTP_CALL
    name: Release the hold
    preconditions:
      - stepId: owes
    http:
      operation: stripe/paymentIntents.cancel
      auth: { credential: stripe-hotel }
      input:
        paymentIntentId: "${depositIntentId}"
        reason: requested_by_customer
  - id: settled
    type: JOIN
    name: Settled
    joinType: XOR
    preconditionStepIds: [capture, release]
  - id: end
    type: END
    name: Stay settled
    preconditionStepId: settled
```

A declined card fails `hold` with `card_declined`: the incident tells the front desk to ask the guest for another card. The booking is never touched by the process.

## Connectors and operations

Inputs in **bold** are required; `= value` is the default when a step does not give it. Outputs are written under their own names unless the step maps them (`variable: outputName`). *(retried)* marks a named error with `retryable: true`.

### Slack

`slack@1` — Post, update and thread messages in Slack channels, and find a member by e-mail (Web API). Base URL `https://slack.com/api`; credentials: `bearer`, `oauth2-authorization-code`; [API reference](https://api.slack.com/methods).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `slack/chat.postMessage` — Post a message | `POST /chat.postMessage` | **channel**, **text**, blocks, thread_ts, reply_broadcast, unfurl_links | ts, channel | ratelimited (retried), channel_not_found, not_in_channel, is_archived, invalid_auth |
| `slack/chat.update` — Update a message | `POST /chat.update` | **channel**, **ts**, **text**, blocks | ts | ratelimited (retried), message_not_found, cant_update_message |
| `slack/reactions.add` — React to a message | `POST /reactions.add` | **channel**, **timestamp**, **name** | — | ratelimited (retried) |
| `slack/users.lookupByEmail` — Find a member by e-mail | `GET /users.lookupByEmail` | **email** | userId, realName | ratelimited (retried), users_not_found |

### Microsoft Teams

`microsoft-teams@1` — Post to Teams channels and chats, and reply in a channel thread (Microsoft Graph v1.0). Base URL `https://graph.microsoft.com/v1.0`; credentials: `oauth2-authorization-code`, `bearer`; [API reference](https://learn.microsoft.com/graph/api/channel-post-messages).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `microsoft-teams/channels.postMessage` — Post to a channel | `POST /teams/${teamId}/channels/${channelId}/messages` | **teamId**, **channelId**, **content**, contentType = html, subject, importance | messageId, webUrl | throttled (retried), forbidden, not_found |
| `microsoft-teams/channels.replyToMessage` — Reply in a channel thread | `POST /teams/${teamId}/channels/${channelId}/messages/${messageId}/replies` | **teamId**, **channelId**, **messageId**, **content**, contentType = html | messageId, webUrl | throttled (retried), forbidden, not_found |
| `microsoft-teams/chats.postMessage` — Post to a chat | `POST /chats/${chatId}/messages` | **chatId**, **content**, contentType = html, importance | messageId | throttled (retried), forbidden, not_found |

### Google Sheets

`google-sheets@1` — Append rows to, read and update ranges of a Google spreadsheet (Sheets API v4). Base URL `https://sheets.googleapis.com/v4`; credentials: `oauth2-authorization-code`, `bearer`; [API reference](https://developers.google.com/workspace/sheets/api/reference/rest/v4/spreadsheets.values).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `google-sheets/values.append` — Append rows | `POST /spreadsheets/${spreadsheetId}/values/${urlEncode(range)}:append` | **spreadsheetId**, **range**, **values**, valueInputOption = USER_ENTERED | updatedRange, updatedRows | quota_exceeded (retried), invalid_range, permission_denied, spreadsheet_not_found |
| `google-sheets/values.get` — Read a range | `GET /spreadsheets/${spreadsheetId}/values/${urlEncode(range)}` | **spreadsheetId**, **range**, valueRenderOption = FORMATTED_VALUE | values, range | quota_exceeded (retried), invalid_range, permission_denied, spreadsheet_not_found |
| `google-sheets/values.update` — Update a range | `PUT /spreadsheets/${spreadsheetId}/values/${urlEncode(range)}` | **spreadsheetId**, **range**, **values**, valueInputOption = USER_ENTERED | updatedRange, updatedCells | quota_exceeded (retried), invalid_range, permission_denied, spreadsheet_not_found |

### Gmail

`gmail@1` — Send an e-mail from a Gmail or Google Workspace mailbox (Gmail API). Base URL `https://gmail.googleapis.com`; credentials: `oauth2-authorization-code`, `bearer`; [API reference](https://developers.google.com/workspace/gmail/api/guides/sending).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `gmail/messages.send` — Send an e-mail | `POST /upload/gmail/v1/users/me/messages/send` | **to**, **subject**, **text**, html = false, cc, replyTo | messageId, threadId | rate_limited (retried), invalid_message, permission_denied |

### Jira

`jira@1` — Open, read, comment on, transition and search Jira Cloud issues (REST API v3). Base URL `https://${regexReplace(site, '[^A-Za-z0-9-]', '')}.atlassian.net/rest/api/3`; credentials: `basic`, `bearer`, `oauth2-authorization-code`; [API reference](https://developer.atlassian.com/cloud/jira/platform/rest/v3/api-group-issues/).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `jira/issues.create` — Open an issue | `POST /issue` | **site**, **project**, issueType = Task, **summary**, **description**, labels, priority | issueKey, issueId | rate_limited (retried), invalid_issue, forbidden |
| `jira/issues.get` — Read an issue | `GET /issue/${issueKey}` | **site**, **issueKey** | status, statusCategory, summary, assignee, resolution | rate_limited (retried), issue_not_found, forbidden |
| `jira/issues.comment` — Comment on an issue | `POST /issue/${issueKey}/comment` | **site**, **issueKey**, **text** | commentId | rate_limited (retried), issue_not_found, forbidden |
| `jira/issues.transition` — Move an issue | `POST /issue/${issueKey}/transitions` | **site**, **issueKey**, **transitionId** | — | rate_limited (retried), transition_not_allowed, issue_not_found, forbidden |
| `jira/issues.search` — Search issues (JQL) | `GET /search/jql` | **site**, **jql**, fields = summary,status,assignee, maxResults = 50, nextPageToken | issues, nextPageToken, isLast | rate_limited (retried), invalid_jql, forbidden |

### GitHub

`github@1` — Issues, comments and workflow runs on GitHub repositories (REST API, version 2022-11-28). Base URL `https://api.github.com`; credentials: `bearer`, `oauth2-authorization-code`; [API reference](https://docs.github.com/rest).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `github/issues.create` — Open an issue | `POST /repos/${owner}/${repo}/issues` | **owner**, **repo**, **title**, body, labels, assignees | issueNumber, issueUrl | rate_limited (retried), repository_not_found, validation_failed |
| `github/issues.comment` — Comment on an issue | `POST /repos/${owner}/${repo}/issues/${number}/comments` | **owner**, **repo**, **number**, **body** | commentUrl | rate_limited (retried), issue_not_found, forbidden |
| `github/issues.update` — Update an issue | `PATCH /repos/${owner}/${repo}/issues/${number}` | **owner**, **repo**, **number**, state, state_reason, title, labels, assignees | state | rate_limited (retried), issue_not_found, validation_failed |
| `github/actions.dispatchWorkflow` — Run a workflow | `POST /repos/${owner}/${repo}/actions/workflows/${workflow}/dispatches` | **owner**, **repo**, **workflow**, **ref**, inputs | — | rate_limited (retried), workflow_not_found, validation_failed |

### Stripe

`stripe@1` — Customers, payment intents (charge or hold a card), captures, releases and refunds (Stripe API v1). Base URL `https://api.stripe.com/v1`; credentials: `bearer`, `basic`; [API reference](https://docs.stripe.com/api).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `stripe/customers.create` — Create a customer | `POST /customers` | email, name, phone, description, metadata | customerId | rate_limited (retried), invalid_request, authentication_failed |
| `stripe/paymentIntents.create` — Charge or hold a card | `POST /payment_intents` | **amount**, **currency**, customer, paymentMethod, captureMethod = automatic, description, receiptEmail, metadata | paymentIntentId, status, clientSecret | rate_limited (retried), card_declined, invalid_request, authentication_failed, idempotency_conflict |
| `stripe/paymentIntents.capture` — Capture a held amount | `POST /payment_intents/${paymentIntentId}/capture` | **paymentIntentId**, amountToCapture | status, amountReceived | rate_limited (retried), invalid_request, not_found |
| `stripe/paymentIntents.cancel` — Release a hold | `POST /payment_intents/${paymentIntentId}/cancel` | **paymentIntentId**, reason | status | rate_limited (retried), invalid_request, not_found |
| `stripe/paymentIntents.retrieve` — Read a payment intent | `GET /payment_intents/${paymentIntentId}` | **paymentIntentId** | status, amount, amountReceived | rate_limited (retried), not_found |
| `stripe/refunds.create` — Refund a payment | `POST /refunds` | **paymentIntentId**, amount, reason, metadata | refundId, status | rate_limited (retried), already_refunded, invalid_request, not_found |

### HubSpot

`hubspot@1` — Upsert, update and find contacts, open deals and log notes in HubSpot CRM (CRM API v3). Base URL `https://api.hubapi.com`; credentials: `bearer`, `oauth2-authorization-code`; [API reference](https://developers.hubspot.com/docs/api-reference/crm-contacts-v3/guide).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `hubspot/contacts.upsert` — Create or update a contact by e-mail | `POST /crm/v3/objects/contacts/batch/upsert` | **email**, properties | contactId, created | rate_limited (retried), validation_error, unauthorized |
| `hubspot/contacts.update` — Update a contact | `PATCH /crm/v3/objects/contacts/${urlEncode(contactId)}` | **contactId**, idProperty, **properties** | contactId | rate_limited (retried), contact_not_found, email_conflict, validation_error, unauthorized |
| `hubspot/contacts.searchByEmail` — Find a contact by e-mail | `POST /crm/v3/objects/contacts/search` | **email**, properties = [email, firstname, lastname, phone, lifecyclestage] | found, contactId, contact | rate_limited (retried), validation_error, unauthorized |
| `hubspot/deals.create` — Open a deal | `POST /crm/v3/objects/deals` | **contactId**, **dealname**, amount, pipeline = default, **dealstage**, closedate, description | dealId | rate_limited (retried), validation_error, contact_not_found, unauthorized |
| `hubspot/notes.create` — Log a note on a contact | `POST /crm/v3/objects/notes` | **contactId**, **text**, **timestamp** | noteId | rate_limited (retried), validation_error, contact_not_found, unauthorized |

### Salesforce

`salesforce@1` — Create, upsert, update and read records of any sObject, and run SOQL queries (Salesforce REST API v62.0). Base URL `https://${regexReplace(instance, '[^A-Za-z0-9-]', '')}.my.salesforce.com/services/data/v62.0`; credentials: `oauth2-authorization-code`, `oauth2-client-credentials`, `bearer`; [API reference](https://developer.salesforce.com/docs/atlas.en-us.api_rest.meta/api_rest/resources_list.htm).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `salesforce/sobjects.create` — Create a record | `POST /sobjects/${sobject}` | **instance**, **sobject**, **fields** | recordId | duplicates_detected, invalid_record, session_invalid, api_limit_exceeded, forbidden, sobject_not_found |
| `salesforce/sobjects.upsert` — Create or update a record by external id | `PATCH /sobjects/${sobject}/${externalIdField}/${urlEncode(externalId)}` | **instance**, **sobject**, **externalIdField**, **externalId**, **fields** | recordId, created | several_matches, invalid_record, session_invalid, api_limit_exceeded, forbidden, not_found |
| `salesforce/sobjects.update` — Update a record | `PATCH /sobjects/${sobject}/${recordId}` | **instance**, **sobject**, **recordId**, **fields** | — | invalid_record, session_invalid, api_limit_exceeded, forbidden, record_not_found |
| `salesforce/sobjects.get` — Read a record | `GET /sobjects/${sobject}/${recordId}` | **instance**, **sobject**, **recordId**, fields | record, recordId | invalid_field, session_invalid, api_limit_exceeded, forbidden, record_not_found |
| `salesforce/query` — Run a SOQL query | `GET /query` | **instance**, **soql** | records, totalSize, done, nextRecordsUrl, firstId | malformed_query, session_invalid, api_limit_exceeded, forbidden |

### Shopify

`shopify@1` — Find and create customers, read and tag orders, and issue gift cards in a Shopify store (Admin GraphQL API 2026-07). Base URL `https://${regexReplace(shop, '[^A-Za-z0-9-]', '')}.myshopify.com/admin/api/2026-07`; credentials: `api-key`; [API reference](https://shopify.dev/docs/api/admin-graphql).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `shopify/customers.findByEmail` — Find a customer by e-mail | `POST /graphql.json` | **shop**, **email** | found, customerId, firstName, lastName, numberOfOrders | throttled (retried), invalid_query, unauthorized, shop_unavailable |
| `shopify/customers.create` — Create a customer | `POST /graphql.json` | **shop**, **email**, firstName, lastName, phone, tags, note | customerId | throttled (retried), invalid_query, user_errors, unauthorized, shop_unavailable |
| `shopify/orders.get` — Read an order | `POST /graphql.json` | **shop**, **orderId** | found, name, email, financialStatus, fulfillmentStatus, totalAmount, currency, customerId | throttled (retried), invalid_query, unauthorized, shop_unavailable |
| `shopify/orders.addTags` — Tag an order | `POST /graphql.json` | **shop**, **id**, **tags** | — | throttled (retried), invalid_query, user_errors, unauthorized, shop_unavailable |
| `shopify/giftCards.create` — Issue a gift card | `POST /graphql.json` | **shop**, **amount**, customerId, note, expiresOn | giftCardId, giftCardCode, lastCharacters | throttled (retried), invalid_query, user_errors, unauthorized, shop_unavailable |

### Zendesk

`zendesk@1` — Open, update and read Zendesk Support tickets, and find a user by e-mail (Ticketing API v2). Base URL `https://${regexReplace(subdomain, '[^A-Za-z0-9-]', '')}.zendesk.com/api/v2`; credentials: `basic`, `bearer`, `oauth2-authorization-code`; [API reference](https://developer.zendesk.com/api-reference/ticketing/tickets/tickets/).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `zendesk/tickets.create` — Open a ticket | `POST /tickets` | **subdomain**, **subject**, **comment**, publicComment = true, requesterEmail, requesterName, priority, type, tags, externalId, groupId | ticketId, status, requesterId | rate_limited (retried), invalid_ticket, unauthorized |
| `zendesk/tickets.update` — Update a ticket | `PUT /tickets/${ticketId}` | **subdomain**, **ticketId**, comment, publicComment = true, status, priority, assigneeId, additionalTags | status | rate_limited (retried), update_conflict (retried), ticket_not_found, invalid_update, unauthorized |
| `zendesk/tickets.get` — Read a ticket | `GET /tickets/${ticketId}` | **subdomain**, **ticketId** | status, subject, priority, assigneeId, updatedAt | rate_limited (retried), ticket_not_found, unauthorized |
| `zendesk/users.searchByEmail` — Find a user by e-mail | `GET /users/search` | **subdomain**, **email** | found, userId, name, role | rate_limited (retried), invalid_query, unauthorized |

### Twilio

`twilio@1` — Send SMS and WhatsApp messages and read their delivery status (Twilio Programmable Messaging). Base URL `https://api.twilio.com/2010-04-01`; credentials: `basic`; [API reference](https://www.twilio.com/docs/messaging/api/message-resource).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `twilio/messages.sendSms` — Send an SMS | `POST /Accounts/${accountSid}/Messages.json` | **accountSid**, **to**, from, messagingServiceSid, **body**, mediaUrl, statusCallback | messageSid, status | rate_limited (retried), invalid_recipient, recipient_opted_out, invalid_sender, invalid_request, authentication_failed, not_found |
| `twilio/messages.sendWhatsApp` — Send a WhatsApp message | `POST /Accounts/${accountSid}/Messages.json` | **accountSid**, **to**, from, messagingServiceSid, body, contentSid, contentVariables, mediaUrl, statusCallback | messageSid, status | rate_limited (retried), invalid_recipient, recipient_opted_out, invalid_sender, invalid_template, invalid_request, authentication_failed |
| `twilio/messages.get` — Read a message's status | `GET /Accounts/${accountSid}/Messages/${messageSid}.json` | **accountSid**, **messageSid** | status, errorCode, errorMessage, dateSent, price | rate_limited (retried), not_found, authentication_failed |

### SendGrid

`sendgrid@1` — Send transactional e-mail (with dynamic templates) and keep marketing contacts up to date (Twilio SendGrid v3). Base URL `https://api.sendgrid.com/v3`; credentials: `bearer`; [API reference](https://www.twilio.com/docs/sendgrid/api-reference/mail-send/mail-send).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `sendgrid/mail.send` — Send an e-mail | `POST /mail/send` | **to**, toName, **from**, fromName, replyTo, subject, text, html, templateId, templateData, categories, customArgs, sendAt | messageId | rate_limited (retried), invalid_recipient, invalid_sender, invalid_request, unauthorized, forbidden, payload_too_large |
| `sendgrid/contacts.upsert` — Add or update a marketing contact | `PUT /marketing/contacts` | **email**, firstName, lastName, phoneNumber, city, country, customFields, listIds | jobId | rate_limited (retried), invalid_request, unauthorized, forbidden |
| `sendgrid/contacts.importStatus` — Check a contacts job | `GET /marketing/contacts/imports/${jobId}` | **jobId** | status, createdCount, updatedCount, erroredCount | rate_limited (retried), not_found, unauthorized |

### Microsoft Outlook

`microsoft-outlook@1` — Send e-mail, create calendar events and list messages in an Outlook / Exchange Online mailbox (Microsoft Graph v1.0). Base URL `https://graph.microsoft.com/v1.0`; credentials: `oauth2-authorization-code`, `bearer`, `oauth2-client-credentials`; [API reference](https://learn.microsoft.com/graph/api/user-sendmail).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `microsoft-outlook/mail.send` — Send an e-mail | `POST /me/sendMail` or `/users/${mailbox}/sendMail` | mailbox, **to**, **subject**, **content**, contentType = html, cc, replyTo, importance, saveToSentItems = true | — | throttled (retried), invalid_recipients, invalid_request, unauthorized, forbidden, mailbox_not_found |
| `microsoft-outlook/events.create` — Create a calendar event | `POST /me/events` or `/users/${mailbox}/events` | mailbox, **transactionId**, **subject**, **start**, **end**, timeZone = UTC, content, location, attendees, isOnlineMeeting, showAs | eventId, webLink, iCalUId, joinUrl | throttled (retried), invalid_request, unauthorized, forbidden, mailbox_not_found |
| `microsoft-outlook/messages.list` — List messages | `GET /me/mailFolders/${folder}/messages` or `/users/${mailbox}/mailFolders/${folder}/messages` | mailbox, folder = inbox, filter, orderBy, select = id,subject,from,receivedDateTime,isRead,bodyPreview,conversationId,webLink, top = 25 | messages, nextLink | throttled (retried), inefficient_filter, invalid_request, unauthorized, forbidden, mailbox_not_found |

### Notion

`notion@1` — Create and update pages in a Notion database, query a database, append blocks to a page (Notion API). Base URL `https://api.notion.com/v1`; credentials: `bearer`, `oauth2-authorization-code`; [API reference](https://developers.notion.com/reference/intro).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `notion/pages.create` — Add a page to a database | `POST /pages` | **databaseId**, **properties**, children | pageId, url | rate_limited (retried), conflict (retried), validation_failed, unauthorized, database_not_found |
| `notion/pages.update` — Update page properties | `PATCH /pages/${pageId}` | **pageId**, properties, archived | pageId, lastEditedTime | rate_limited (retried), conflict (retried), validation_failed, unauthorized, page_not_found |
| `notion/databases.query` — Query a database | `POST /databases/${databaseId}/query` | **databaseId**, filter, sorts, pageSize = 100, startCursor | results, nextCursor, hasMore | rate_limited (retried), invalid_filter, unauthorized, database_not_found |
| `notion/blocks.children.append` — Append content to a page | `PATCH /blocks/${blockId}/children` | **blockId**, **children** | results | rate_limited (retried), conflict (retried), validation_failed, unauthorized, block_not_found |

### Airtable

`airtable@1` — Create, update, list (with a formula filter) and read records of an Airtable base (Web API v0). Base URL `https://api.airtable.com/v0`; credentials: `bearer`, `oauth2-authorization-code`; [API reference](https://airtable.com/developers/web/api/introduction).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `airtable/records.create` — Create records | `POST /${urlEncode(baseId)}/${urlEncode(table)}` | **baseId**, **table**, **records**, typecast = false | records, recordId | rate_limited (retried), invalid_request, authentication_failed, table_not_found_or_forbidden, not_found |
| `airtable/records.update` — Update a record | `PATCH /${urlEncode(baseId)}/${urlEncode(table)}/${urlEncode(recordId)}` | **baseId**, **table**, **recordId**, **fields**, typecast = false | recordId, fields | rate_limited (retried), invalid_request, authentication_failed, table_not_found_or_forbidden, record_not_found |
| `airtable/records.list` — List records | `GET /${urlEncode(baseId)}/${urlEncode(table)}` | **baseId**, **table**, filterByFormula, view, maxRecords, pageSize = 100, offset | records, offset | rate_limited (retried), invalid_formula, authentication_failed, table_not_found_or_forbidden, not_found |
| `airtable/records.get` — Read a record | `GET /${urlEncode(baseId)}/${urlEncode(table)}/${urlEncode(recordId)}` | **baseId**, **table**, **recordId** | recordId, fields, createdTime | rate_limited (retried), authentication_failed, table_not_found_or_forbidden, record_not_found |

### Google Calendar

`google-calendar@1` — Create, change, delete and list events of a Google calendar (Calendar API v3). Base URL `https://www.googleapis.com/calendar/v3`; credentials: `oauth2-authorization-code`, `bearer`; [API reference](https://developers.google.com/workspace/calendar/api/v3/reference/events).

| Operation | Request | Inputs (**required**) | Outputs | Named errors |
|---|---|---|---|---|
| `google-calendar/events.insert` — Create an event | `POST /calendars/${urlEncode(calendarId)}/events` | **calendarId**, **summary**, **start**, **end**, timeZone, description, location, attendees, eventId, sendUpdates = none | eventId, htmlLink | rate_limited (retried), already_exists, invalid_event, forbidden, calendar_not_found |
| `google-calendar/events.patch` — Change an event | `PATCH /calendars/${urlEncode(calendarId)}/events/${urlEncode(eventId)}` | **calendarId**, **eventId**, summary, start, end, timeZone, description, location, attendees, sendUpdates = none | eventId, updated, htmlLink | rate_limited (retried), invalid_event, forbidden, event_not_found, event_deleted |
| `google-calendar/events.delete` — Delete an event | `DELETE /calendars/${urlEncode(calendarId)}/events/${urlEncode(eventId)}` | **calendarId**, **eventId**, sendUpdates = none | — | rate_limited (retried), forbidden, event_not_found |
| `google-calendar/events.list` — List events in a time window | `GET /calendars/${urlEncode(calendarId)}/events` | **calendarId**, **timeMin**, **timeMax**, q, maxResults = 250, pageToken, timeZone | events, nextPageToken | rate_limited (retried), invalid_time_range, forbidden, calendar_not_found |

## Versions

A connector of the pack changes only by a new version (`stripe@2`), shipped beside the old one: a definition is pinned to the version it was imported with, so upgrading the pack never changes a running process or a stored definition — re-import (or name `stripe@2/…`) to move to the new one.
