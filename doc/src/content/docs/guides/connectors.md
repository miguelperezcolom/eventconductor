---
title: Connectors
description: Typed operations over an HTTP API — an .connector.yaml file describes the API once, and an HTTP_CALL step names an operation and gives its inputs. Expanded into a plain HTTP_CALL when the definition is imported, pinned to a version.
---

Calling a SaaS API from an [`HTTP_CALL`](/guides/http-calls/) means knowing its URL, its method, the shape of its body, where the useful part of the answer is, and how it says it failed — Slack, for one, answers `200` with `"ok": false`. A **connector** writes that down once, in an `.connector.yaml` file, and a step only names the operation it wants:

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
# connectors/frontdesk.connector.yaml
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

### In the graph editor

Select an `HTTP_CALL` step and its panel maps the data for you, from the connector catalogue:

- **Connector operation**: every operation of every connector the engine has loaded, grouped by connector. Choosing one turns a plain HTTP call into a connector step. It keeps the inputs the new operation also declares, and drops what the old request said about itself (URL, method, body, errors).
- **Credential**: the stored credential the call uses (`auth.credential`), with the material the connector accepts as a hint.
- **Inputs**: one row per declared input, with its type, `*` when required and its default as a placeholder. A value is a template over the process. **＋ var** inserts `${name}` at the caret, from the variables the definition writes (TRANSFORM `set`, HTTP outputs, agent and child-process outputs, forEach items) or already reads. A required input left empty is listed under the table. An input the step gives but the operation does not declare is struck through, with a button to remove it. A non-string input takes JSON (`true`, `3`, `["arrivals"]`); a template stays text.
- **Outputs → process variables**: the process variable each output is written to. Left empty, it is written under the output's own name, as without `output:`.

A step without an operation (**Plain HTTP call (no connector)** in the same select, which also turns a connector step back into a plain call) is edited field by field: **Method**; a **Connection** and **Path**, or a **URL**; **Query** and **Headers** as name → template rows; the **Body** — JSON, sent as JSON with its strings as templates (quote them: `"${amount}"`), or text, sent as is (`bodyTemplate`); **Output → process variables**, each a JEXL over `{status, headers, body}` (`body.id`); **Success statuses**; **Error when**; and the **Credential**. An inline `auth` block is shown read-only: edit it in the YAML.

The editor reads the catalogue from `GET /api/workflow-connectors`, on its own origin and under the [consoles' access rule](/guides/security-defaults/). That response has each connector's operations, inputs and outputs, and no base URL, header or credential. An engine without `integration-connectors` answers 404, and the panel then shows the step as before. The [IDE plugins](/guides/ide-plugins/) read the bundled pack and the project's own `*.connector.yaml` files instead.

## Where connectors come from

The engine loads, at start:

1. **The classpath** — every `connectors/**/*.connector.yaml`, in any jar. Your application's own `src/main/resources/connectors/`, and a connector pack (a jar of `.connector.yaml` resources) on the classpath, both contribute this way. The [bundled pack](/guides/connector-pack/) (`io.mateu.workflow:connectors` — Slack, Microsoft Teams, Microsoft Outlook, Google Sheets, Gmail, Google Calendar, Jira, GitHub, Stripe, HubSpot, Salesforce, Shopify, Zendesk, Twilio, SendGrid, Notion, Airtable) is one.
2. **Directories** — `workflow.connectors.directories`, walked for `*.connector.yaml`.

```yaml
workflow:
  connectors:
    enabled: true                                  # default, with the module on the classpath
    directories: [/etc/eventconductor/connectors]  # besides the classpath
```

A file that does not load is logged and skipped — never fatal to the engine; a definition that names its connector fails its import with the file's problems in the message. The same `id@version` twice must be the same connector: a different one is refused (give it a new version).

Connectors are kept in memory and read again at every start. That is enough: a definition keeps its expansion once imported, so a process — and a definition already in the database — never needs a connector to run.

## Generating a connector from OpenAPI

Most APIs already describe themselves in an OpenAPI document — a SaaS's published spec, or your own services'. The generator turns one into an `.connector.yaml` you then edit: **generation is a starting point, the file is the source of truth**. Pick the operations your processes use (all of a large spec is noise):

```bash
mvn io.mateu.workflow:workflow-maven-plugin:generate-connector \
    -Deventconductor.connector.spec=https://api.acme-hotels.example/openapi.yaml \
    -Deventconductor.connector.id=acme-reservations \
    -Deventconductor.connector.operations=createReservation,getReservation
```

It writes `src/main/resources/connectors/acme-reservations.connector.yaml` — where the engine and [`eventconductor:validate`](/reference/maven-plugin/#generating-a-connector-the-generate-connector-goal) find it — and never overwrites an existing file (your edits) unless you pass `force`. The same generator runs without Maven:

```bash
java -jar connector-generator-<version>-cli.jar connector import \
    --spec openapi.yaml --id acme-reservations --operations createReservation,getReservation
```

(`--tags`, `--paths '/v2/reservations*'`, `--base-url`, `--version`, `--out`, `--stdout`; `--help` lists them all.)

What it maps:

| OpenAPI | Connector |
|---|---|
| `operationId` (without one: method and path, `GET /pets/{id}` → `getPetsById`); `summary` | operation name; `title` |
| path, query and header parameters | inputs, and the `path` / `query` / `headers` templates over them (path parameters are `required`). One named as a word of the expression language — `size`, `empty`, `new`… — is the input `sizeValue`, and is still sent as `size` |
| a JSON request body that is an object | one input per top-level property and a `body` template; any other JSON body is one input, `body`. A JSON type other than `application/json` (`application/merge-patch+json`, `application/vnd.api+json`) is its `Content-Type` |
| a form (`application/x-www-form-urlencoded`) body that is an object | one input per field and a `bodyTemplate` of `${formEncode({...})}` with its `Content-Type`: values are percent-encoded, fields not given are left out |
| a text/XML body (or a form that is not an object) | one input, `body`, sent as given, and its `Content-Type` |
| the first `servers` entry (variables at their defaults; relative to the document's URL) | `baseUrl` |
| the security schemes the chosen operations require | `auth.types`: `basic`, `bearer`, `api-key`, `oauth2-client-credentials`, `oauth2-authorization-code` (an OAuth2 API also takes a `bearer` token) and the OAuth2 `scopes` |
| the first 2xx response's top-level properties (required first, at most 12) | `output`, each `from: body.<property>`; any other body is one output, `result` |
| documented 4xx responses | named `errors` (`404` → `not_found`, `409` → `conflict`, `422` → `validation_failed`, `429` → `rate_limited`, retryable) |

From a reservations API with OAuth2 (an excerpt of what it writes):

```yaml
# Generated from openapi.yaml (Acme Hotels Reservations API 2024-06-01, OpenAPI 3.1.0) by the EventConductor connector generator.
# A starting point: this file is now the source of truth. Review it, keep the operations and
# outputs your processes use, and give it a new version when a request or an output changes.
#
# Credentials (a step's auth: { credential: NAME } names one):
#   - acmeOAuth: oauth2-authorization-code — authorization URL https://auth.acme-hotels.example/oauth/authorize, token URL https://auth.acme-hotels.example/oauth/token.
#   - acmeService: an oauth2-client-credentials credential with tokenUrl https://auth.acme-hotels.example/oauth/token.
id: acme-reservations
version: 1
title: Acme Hotels Reservations API
baseUrl: https://api.acme-hotels.example/reservations/v2
auth:
  types: [oauth2-authorization-code, bearer, oauth2-client-credentials]
  scopes: [reservations:write]
operations:
  createReservation:
    title: Create a reservation
    method: POST
    path: /reservations
    headers:
      Idempotency-Key: "${idempotencyKey}"
    input:
      idempotencyKey: { type: string, required: true }
      propertyId: { type: string, required: true }
      guest: { type: object, required: true }
      arrival: { type: string, required: true }
      departure: { type: string, required: true }
      notes: { type: string }
    body:
      propertyId: "${propertyId}"
      guest: "${guest}"
      arrival: "${arrival}"
      departure: "${departure}"
      notes: "${notes}"
    output:
      reservationId: { type: string, from: body.reservationId }
      status: { type: string, from: body.status }
    errors:
      conflict: { when: "status == 409" }
      validation_failed: { when: "status == 422" }
```

The header says how to create the credential (an API key's header name, an OAuth2 token URL) and lists what was left out and why: operations whose body `HTTP_CALL` does not send (multipart, binary), cookie parameters, `OPTIONS`/`TRACE`, deprecated operations (`includeDeprecated` keeps them), response properties past `maxOutputs`, other servers, a response that is not JSON (no outputs). The generated connector passes the same rules as a hand-written one before it is written.

**Fetching a document by URL** treats the URL as untrusted input, as `HTTP_CALL` does: `https` only (`allowHttp` for plain http), the host must resolve to public addresses only — loopback, private, link-local (cloud metadata) and similar are refused unless `allowInternalHosts` (for your own internal API: or download its document and pass the file) — redirects are followed by hand and each target checked again, no credentials or cookies are sent (a URL with user info is refused; the query is never written into the file), and the size and time are capped. Only the one document is read: its `$ref`s to other files or URLs are not followed (what they describe is left untyped, with a note). Swagger 2.0 documents are refused — convert them to OpenAPI 3 first.

## Validation

The same rules hold at build time and at import (`ConnectorRules` in `definition-analysis`):

- **The connector**: id, version, `baseUrl`, operations; known fields only; every `${input}` in a request template is a declared input; templates and expressions parse; no secrets.
- **The step**: the operation exists; every required input is given and none is unknown; literals fit their type; the step does not redefine the request.

`eventconductor:validate` checks `.connector.yaml` files in `src/main/resources/connectors` (`connectorsDirectory`) and every step that names an operation against them **and** against the connectors on the plugin's own classpath — add a connector pack to the plugin's `<dependencies>` to validate against it:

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

The definition schema describes `http.operation` and `http.input`; `connector-schema.json` (in `integration-connectors`) describes the `.connector.yaml` file.

## Listing connectors

- **Console**: **Integrations → Connectors** lists every connector loaded (the latest version of each, or all), with
  its operations — each as the `operation:` a step writes — and the files that failed to load.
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

## Beyond steps

- A [polling trigger](/guides/polling-triggers/#polling-a-connector-operation) can name an operation in its `poll.http` — a list endpoint polled for new items — and is expanded the same way.
- [Trying a step](/guides/trying-a-step/) expands the definition as an import does, so an operation step is tried as the request it becomes.
- With [OAuth2 authorization-code credentials](/guides/credentials/#oauth2-authorization-code) the engine refreshes the token an operation's call carries; see [credentials for each connector](/guides/connector-pack/#credentials-for-each-connector).
