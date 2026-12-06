---
title: Connectors
description: Typed operations over an HTTP API — an .ecconnector file describes the API once, and an HTTP_CALL step names an operation and gives its inputs. Expanded into a plain HTTP_CALL when the definition is imported, pinned to a version.
---

Calling a SaaS API from an [`HTTP_CALL`](/guides/http-calls/) means knowing its URL, its method, the shape of its body, where the useful part of the answer is, and how it says it failed — Slack, for one, answers `200` with `"ok": false`. A **connector** writes that down once, in an `.ecconnector` file, and a step only names the operation it wants:

```yaml
- id: notify
  type: HTTP_CALL
  name: Tell the front desk
  http:
    operation: slack/chat.postMessage        # pinned to slack@1/chat.postMessage on import
    auth: { credential: slack-frontdesk }    # a stored credential
    input:
      channel: "#front-desk"
      text: "New booking ${bookingId} for ${guestName}"
    output:
      messageTs: ts                          # an output of the operation, by name
```

Connectors are the opt-in module `integration-connectors`. **Nothing new runs**: when the definition is imported, the step is expanded into the plain `HTTP_CALL` it stands for — method, URL, body template, output mapping, error rules — and that is what is stored and what runs. Retries, the SSRF guard, metrics, logs, the synchronous fast path and the [stored credentials](/guides/credentials/) are `HTTP_CALL`'s. A running process never needs the connector again.

## A connector file

```yaml
# connectors/frontdesk.ecconnector
id: frontdesk
version: 1
title: Front desk
description: The hotel's front-desk API — guest messages and room notes.
baseUrl: https://frontdesk.example.com/api
auth:
  types: [api-key, oauth2-client-credentials]
operations:
  guests.message:
    title: Message a guest
    method: POST
    path: /guests/${guestId}/messages
    input:
      guestId: { type: string, required: true }
      text: { type: string, required: true }
      channel: { type: string, default: email, description: "email, sms or app" }
      replyTo: { type: string, description: "A message this one answers" }
    body:
      text: "${text}"
      channel: "${channel}"
      inReplyTo: "${replyTo}"
    successStatus: [201]
    output:
      messageId: { type: string, from: "body.id" }
    errors:
      guest_not_found: { when: "status == 404" }
      guest_opted_out: { when: "status == 409 && body.code == 'OPTED_OUT'" }
      throttled: { when: "status == 429", retryable: true }
```

- **`id`** and **`version`**: a step names `<id>/<operation>`; a change that alters a request or an output is a new version. Several versions coexist, and a step is pinned to the latest one **when its definition is imported** (or to the one it names: `frontdesk@1/guests.message`), so a definition never changes behaviour without an edit — as with [task contracts](/reference/versioning/).
- **`baseUrl`**: where the API is. The operation's `path` goes under it.
- **`auth.types`**: the credential types the API takes (`basic`, `bearer`, `api-key`, `oauth2-client-credentials`, `oauth2-authorization-code`). A step that names a stored credential of another kind is refused when the credential is opened, before anything is sent (`HTTP_CREDENTIAL`). `scopes` documents what an OAuth2 credential needs.
- **`input`**: what a step gives — `type` (`string`, `number`, `integer`, `boolean`, `object`, `array`), `required`, `default`, `description`.
- **`path`, `query`, `headers`, `body` / `bodyTemplate`**: [payload templates](/guides/payload-templates/) over the **inputs only** — never over process variables, so an operation cannot read something the step did not give it. An input that is not given (and has no default) is **left out**: its body member, query parameter or header is not sent at all, rather than sent as `null`.
- **`output`**: what a step can write into process variables — each a JEXL `from` over `{status, headers, body}`.
- **`successStatus`, `retryOn`, `errorWhen`, `errors`**: as on any [HTTP_CALL](/guides/http-calls/#responses-failures-and-retries). Named errors fail the step with their name as the error code (`guest_opted_out`), retried only with `retryable: true`; `errorWhen` fails a response the status accepted.

A connector holds **no credential and no secret** (`${secret:…}` is refused in it): the credential is always the step's `auth`.

## Using an operation

```yaml
id: welcome-guest
name: Welcome a guest
version: 1
steps:
  - id: start
    type: START
    name: Start
  - id: post
    type: HTTP_CALL
    name: Tell the front desk
    preconditionStepId: start
    http:
      operation: slack/chat.postMessage
      auth: { credential: slack-frontdesk }
      input:
        channel: "#front-desk"
        text: "${guestName} arrives today (booking ${bookingId})"
      output:
        announcementTs: ts
  - id: track
    type: HTTP_CALL
    name: Open a follow-up issue
    preconditionStepId: post
    http:
      operation: github/issues.create
      auth: { credential: github-ops }
      input:
        owner: acme-hotels
        repo: front-desk
        title: "Prepare room for ${guestName}"
        labels: ["arrivals"]
      errors:
        repository_not_found: { when: "status == 404", retryable: false }
  - id: end
    type: END
    name: End
    preconditionStepId: track
```

In the step:

| Field | |
|---|---|
| `operation` | `<connector>/<operation>`, or `<connector>@<version>/<operation>` to pin it yourself. |
| `input` | The operation's inputs, as templates over the process. Every `required` input must be given; an unknown one is an error. A literal is checked against the input's `type`. |
| `auth` | Usually `{ credential: NAME }`; a profile name or an inline block work too. |
| `connection` | Optional: a [connection](/guides/http-calls/#connections-authorization-and-secrets) whose base URL replaces the connector's — a proxy, a sandbox, a tenant's own host. Its default headers and auth apply as for any call through it. |
| `output` | Optional. Without it, every output of the operation is written under its own name. With it, `variable: <output name>` takes that output, anything else is a JEXL over `{status, headers, body}`. |
| `successStatus`, `retryOn`, `errorWhen` | Optional: override the operation's. |
| `errors` | Optional: added before the operation's (the step's win on the same name). |

The step **does not** set `method`, `url`, `path`, `query`, `headers`, `body` or `bodyTemplate` — the operation does; setting one is an error.

### What is stored

The imported definition keeps `operation` (pinned) and gains the request it stands for, plus an `operationTitle` the graph shows as **Slack · Post a message**:

```yaml
http:
  operation: slack@1/chat.postMessage
  operationTitle: Slack · Post a message
  method: POST
  url: https://slack.com/api/chat.postMessage
  input: { channel: "#front-desk", text: "${guestName} arrives today (booking ${bookingId})" }
  body: { channel: "${channel}", text: "${text}", thread_ts: "${thread_ts}" }
  output: { announcementTs: body.ts }
  auth: { credential: slack-frontdesk, accepts: [bearer] }
  errorWhen: "body.ok == false"
  errors: { channel_not_found: { when: "..." }, ratelimited: { when: "status == 429", retryable: true } }
```

`input` is a generic `HTTP_CALL` field: when present, the inputs are rendered from the process first and the request's templates see **only** them. `accepts` limits the material a stored credential may be (`basic`, `bearer`, `api-key`; an OAuth2 credential is `bearer`).

## Where connectors come from

The engine loads, at start:

1. **The classpath** — every `connectors/**/*.ecconnector`, in any jar. Your application's own `src/main/resources/connectors/`, and a connector pack (a jar of `.ecconnector` resources) on the classpath, both contribute this way. The [bundled pack](/guides/connector-pack/) (`io.mateu.workflow:connectors` — Slack, Microsoft Teams, Google Sheets, Gmail, Jira, GitHub, Stripe) is one.
2. **Directories** — `workflow.connectors.directories`, walked for `*.ecconnector`.

```yaml
workflow:
  connectors:
    enabled: true                                  # default, with the module on the classpath
    directories: [/etc/eventconductor/connectors]  # besides the classpath
```

A file that does not load is logged and skipped — never fatal to the engine; a definition that names its connector fails its import with the file's problems in the message. The same `id@version` twice must be the same connector: a different one is refused (give it a new version).

Connectors are kept in memory and read again at every start. That is enough: a definition keeps its expansion once imported, so a process — and a definition already in the database — never needs a connector to run.

## Validation

The same rules hold at build time and at import (`ConnectorRules` in `definition-analysis`):

- **The connector**: id, version, `baseUrl`, operations; known fields only; every `${input}` in a request template is a declared input; templates and expressions parse; no secrets.
- **The step**: the operation exists; every required input is given and none is unknown; literals fit their type; the step does not redefine the request.

`eventconductor:validate` checks `.ecconnector` files in `src/main/resources/connectors` (`connectorsDirectory`) and every step that names an operation against them **and** against the connectors on the plugin's own classpath — add a connector pack to the plugin's `<dependencies>` to validate against it:

```xml
<plugin>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>workflow-maven-plugin</artifactId>
  <executions><execution><goals><goal>validate</goal></goals></execution></executions>
  <dependencies>
    <dependency>
      <groupId>com.acme</groupId>
      <artifactId>acme-connectors</artifactId>
      <version>1.4.0</version>
    </dependency>
  </dependencies>
</plugin>
```

The definition schema describes `http.operation` and `http.input`; `connector-schema.json` (in `integration-connectors`) describes the `.ecconnector` file.

## Listing connectors

- **MCP**: `listConnectors` (id, version, title, base URL, accepted credential types, operations) and `describeConnectorOperation` (inputs, outputs, named errors, and an example step) — so an assistant writes the step.
- **REST** (read-only, behind the engine API key): `GET /workflow/api/connectors`, `/workflow/api/connectors/{id}`, `/workflow/api/connectors/{id}/operations/{operation}`, and `/workflow/api/connectors/failures` for files that did not load.

## Enabling

```xml
<dependency>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>integration-connectors</artifactId>
  <version>${eventconductor.version}</version>
</dependency>
```

Without it, a step that names an `operation` fails its import with a message that says so; every other `HTTP_CALL` is unchanged.
