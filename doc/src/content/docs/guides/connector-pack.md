---
title: Connector Pack
description: The bundled connectors — Slack, Microsoft Teams, Google Sheets, Gmail, Jira, GitHub and Stripe — their operations, inputs, outputs and named errors, with an example definition for each.
---

The **connector pack** is the opt-in module `connectors`: a jar of [`.ecconnector`](/guides/connectors/) files for the APIs integrations use most, released with the engine. It holds data only — no code — so with it on the classpath beside `integration-connectors`, a step names an operation and the engine expands it on import into a plain `HTTP_CALL`:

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

Every call needs a [stored credential](/guides/credentials/) of a type the connector accepts, **bound to the API's host** (`slack.com`, `graph.microsoft.com`, `sheets.googleapis.com`, `gmail.googleapis.com`, `<site>.atlassian.net`, `api.github.com`, `api.stripe.com`).

## Credentials for each connector

| Connector | Usual credential | Notes |
|---|---|---|
| Slack | `bearer` — a bot token (`xoxb-…`) | Bot tokens do not expire unless you turn on token rotation; with rotation on, use an OAuth2 app instead |
| Microsoft Teams | `oauth2-authorization-code` | A user's (a service account's) delegated consent: Graph only lets a user post messages |
| Google Sheets, Gmail | `oauth2-authorization-code` | A Google OAuth client; a person of the Workspace consents once |
| Jira | `basic` — an account's e-mail + API token | Or OAuth 2.0 (3LO) with a `connection` to `https://api.atlassian.com/ex/jira/<cloudId>/rest/api/3` |
| GitHub | `bearer` — a fine-grained personal access token or an app installation token | |
| Stripe | `bearer` — a restricted key (`rk_…`) | Grant only the resources the processes use |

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
- **Sending is not retried blindly.** `gmail/messages.send` and `google-sheets/values.append` have `retryOn: []`: after a `5xx` or a lost answer the e-mail may have gone, the row may be there. The step fails into an incident a person can look at and retry. Set the step's own `retryOn` if you prefer duplicates to gaps.
- **Errors by name.** Slack answers `200` with `"ok": false`: `errorWhen` turns that into a failure and named errors (`channel_not_found`, `not_in_channel`, …) tell the common ones apart; Stripe's declined card is `card_declined`, Jira's refused transition is `transition_not_allowed`. A named error is the step's error code — what an incident shows and what a step's own `errors` can override.
- **Gmail** sends a raw RFC 822 message through the media-upload endpoint. Line breaks are removed from header values (a variable cannot add a `Bcc:`), the subject is encoded for any language, and `html: true` sends an HTML body. For SMTP — any provider, no OAuth — use `worker-mail`'s built-in `send-email@1` task instead.
- **Microsoft Teams**: Graph only lets a *user* post channel and chat messages (delegated `ChannelMessage.Send` / `ChatMessage.Send`; application permissions are for migrations), so the credential is a user's — a service account's — token.
- **Jira**: `site` is an input (`acme` → `https://acme.atlassian.net`); only letters, digits and `-` of it reach the host name. Descriptions and comments are plain text, wrapped in the one-paragraph Atlassian Document Format v3 expects. An OAuth 2.0 (3LO) app calls `https://api.atlassian.com/ex/jira/<cloudId>/rest/api/3` instead: give the step a `connection` with that base URL.
- **Google Sheets**: the A1 range goes into the path percent-encoded, so sheet names with spaces work (`Group register 2026!A:G`); `values` is a list of rows.
- **Stripe**: bodies are form-encoded with `formEncode` (nested members in brackets, inputs not given left out); amounts are integers in the smallest currency unit. `paymentIntents.cancel` releases a hold — it is not a refund, and it is not a booking cancellation.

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

## Versions

A connector of the pack changes only by a new version (`stripe@2`), shipped beside the old one: a definition is pinned to the version it was imported with, so upgrading the pack never changes a running process or a stored definition — re-import (or name `stripe@2/…`) to move to the new one.
