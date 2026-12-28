---
title: Stored Credentials
description: Credentials an operator creates at runtime — encrypted, bound to the hosts they may reach, audited, rotated without a redeploy — and named by HTTP_CALL steps with auth { credential }.
---

An integration platform connects to dozens of SaaS APIs, and the people who own those accounts are rarely the people who deploy the workers. **Stored credentials** let an operator add, rotate and revoke an API's credential at runtime — in the console or over REST — while a definition only ever names it:

```yaml
- id: post
  type: HTTP_CALL
  name: Post to the channel
  http:
    connection: chat
    method: POST
    path: /chat.postMessage
    auth:
      credential: slack-acme          # a stored credential, by name
    body:
      channel: "#bookings"
      text: "Booking ${bookingId} confirmed"
```

The store is the opt-in module `integration-credentials`. The engine does not change: without the module, `auth: { credential }` fails the step with `HTTP_CREDENTIAL`, and [auth profiles and `${secret:NAME}`](/guides/http-calls/#connections-authorization-and-secrets) work exactly as before.

## When to use which

| | Auth profile (`workflow.http.auth.*`) | Stored credential |
|---|---|---|
| Who sets it | Whoever deploys the worker | An operator, at runtime |
| Where it lives | Worker configuration / environment | The engine's database, encrypted |
| Rotation | Redeploy or restart | `PUT …/secrets`, effective within minutes |
| Host binding | `hosts:` (optional) | Required, always enforced |
| Audit | — | Every create, rotate, change, disable, delete and refused use |

Use a profile for the handful of credentials that are part of the platform; use stored credentials for the many that belong to the business.

## Enabling the store

Add the module beside the engine and give it a **master key** — 32 random bytes, base64, from a secret:

```xml
<dependency>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>integration-credentials</artifactId>
</dependency>
```

```yaml
workflow:
  credentials:
    master-key: ${CREDENTIALS_MASTER_KEY}     # openssl rand -base64 32
```

Without a master key the store is **disabled**, never in clear: it starts, logs a WARN, lists nothing new, refuses to create, and steps that name a credential fail with `HTTP_CREDENTIAL`. A key of the wrong length stops the application at startup.

With a data source the credentials are kept in the engine's database (tables `workflow_credential` and `workflow_credential_audit`, applied by the module's own migrations with their own history table, `flyway_credentials_history`); without one, in MongoDB when the application has one configured (`workflow.persistence=mongo`: collections `ec_credential`, `ec_credential_audit`, `ec_credential_lock`, `ec_oauth2_app`, `ec_oauth2_authorization`), else in memory. `workflow.credentials.persistence` forces `jdbc`, `mongo` or `memory`.

## How a secret is kept

- Each credential's secrets are encrypted with **AES-256-GCM under a fresh data key**; the data key is wrapped by the master key. The credential's name is authenticated with the ciphertext, so a sealed value copied onto another credential does not open.
- Secrets go in once — at creation or rotation — and **never come back out** over the REST API, MCP or the console. Answers carry name, type, description, hosts, settings (the non-secret fields), status and timestamps.
- Only the HTTP worker receives them, at call time, as headers-ready material. For `oauth2-client-credentials` the store fetches the access token itself, so the worker gets a bearer token and never the client secret.
- The value is not written into the process: not into variables, the log or the task's input.

**Master-key rotation.** Configure several keys and name the active one; old credentials stay readable while their key is configured, and rotating a credential re-seals it under the active key:

```yaml
workflow:
  credentials:
    keys:
      k2025: ${CREDENTIALS_KEY_2025}
      k2026: ${CREDENTIALS_KEY_2026}
    active-key: k2026
```

To keep the master key out of the process altogether, implement `CredentialKeyProvider` (wrap/unwrap a data key) over Vault Transit or a cloud KMS and declare it as a bean.

## Types

| `type` | `settings` (shown) | `secrets` (never shown) |
|---|---|---|
| `basic` | — | `username`, `password` |
| `bearer` | — | `token` |
| `api-key` | `header` (name), `in` (`header` or `query`) | `value` |
| `oauth2-client-credentials` | `tokenUri` (https), `scope` | `clientId`, `clientSecret` |
| `oauth2-authorization-code` | `app`, `scope` (granted) | `refreshToken`, `accessToken` — see [OAuth2 authorization code](#oauth2-authorization-code) |

An `oauth2-client-credentials` token is cached until a minute before it expires. When the token endpoint refuses the client (400 or 401), the credential becomes **`NEEDS_REAUTH`** and steps that name it fail at once until someone rotates it. Anything else — a 408, 429 or 5xx, a 403 or 404 of something in between, a page that is not JSON — fails the step with a retryable `HTTP_CREDENTIAL`, and the credential stays as it is.

## OAuth2 authorization code

Google Sheets, Gmail, Microsoft 365, Slack user tokens, HubSpot, Salesforce… act **on behalf of a person** who consents in a browser. That consent becomes an `oauth2-authorization-code` credential, and a definition names it like any other:

```yaml
- id: append-booking
  type: HTTP_CALL
  name: Append the booking row
  http:
    connection: sheets
    method: POST
    path: /v4/spreadsheets/${sheetId}/values/Bookings!A1:append?valueInputOption=RAW
    auth:
      credential: sheets-acme         # granted by the hotel's admin, refreshed by the engine
    body:
      values: [["${bookingId}", "${guestName}", "${checkIn}"]]
```

With the [connector pack](/guides/connector-pack/#credentials-for-each-connector), the same credential is what `google-sheets/values.append`, `gmail/messages.send` or `microsoft-teams/channels.postMessage` name in `auth`.

### 1. Register the OAuth2 app

An **OAuth2 app** is the client you registered with the provider (a Google Cloud OAuth client, a Slack app, an Entra app registration): its authorize and token URIs, its client id and secret, default scopes. Many credentials share one app. Register `https://<engine>/workflow/oauth2/callback` as its redirect URI with the provider, and tell the engine its public URL:

```yaml
workflow:
  credentials:
    master-key: ${CREDENTIALS_MASTER_KEY}
    oauth2:
      redirect-uri: https://engine.acme.com/workflow/oauth2/callback
      apps:                                   # apps in configuration (read-only over the API)
        google:
          authorization-uri: https://accounts.google.com/o/oauth2/v2/auth
          token-uri: https://oauth2.googleapis.com/token
          client-id: ${GOOGLE_CLIENT_ID}
          client-secret: ${GOOGLE_CLIENT_SECRET}
          scopes: [https://www.googleapis.com/auth/spreadsheets]
          authorization-parameters: { access_type: offline, prompt: consent }   # Google: ask for a refresh token
          hosts: [sheets.googleapis.com]      # what its credentials are bound to by default
```

Or create it at runtime — the client id and secret are sealed like a credential's secrets and never returned:

```bash
curl -X POST $ENGINE/workflow/api/oauth2/apps -H "X-Api-Key: $KEY" -H 'Content-Type: application/json' -d '{
  "name": "slack", "authorizationUri": "https://slack.com/oauth/v2/authorize",
  "tokenUri": "https://slack.com/api/oauth.v2.access", "clientAuthentication": "post",
  "scopes": ["chat:write"], "hosts": ["slack.com"],
  "clientId": "…", "clientSecret": "…"
}'
```

Both URIs must be https. `pkce` is on by default (S256); a public client (no secret) must use it. `clientAuthentication` is `basic` (client_secret_basic, the default) or `post`.

### 2. Consent

Start a flow for a new credential, then open the returned `authorizationUrl` in a browser and consent:

```bash
curl -X POST $ENGINE/workflow/api/oauth2/authorizations -H "X-Api-Key: $KEY" -H 'Content-Type: application/json' -d '{
  "credential": "sheets-acme", "app": "google", "description": "Front desk sheets, ACME hotel"
}'
# → { "credential": "sheets-acme", "authorizationUrl": "https://accounts.google.com/…", "expiresAt": "…" }
```

`hosts` and `scopes` default to the app's. The provider redirects the browser to `GET /workflow/oauth2/callback`, which exchanges the code and stores the credential. The callback answers a small page — or, with `completion-url` set, redirects there with `?result=authorized&credential=…` (or `result=failed&error=…`).

The flow is CSRF-safe: its `state` is 256 random bits, **single-use**, valid for `authorization-ttl` (10 minutes) and kept only as its SHA-256; the PKCE verifier never leaves the engine, so a code obtained in another flow cannot be redeemed. It is **bound to the person who started it**: when the callback request is authenticated (your security filter chain covers the path), it must be the same person. The callback needs no API key — the state is its authorisation — so permit `/workflow/oauth2/callback` in your filter chain, or let the browser sign in first.

Have a refresh token from somewhere else (moving from another tool)? Import it: `POST /workflow/api/credentials` with `"type": "oauth2-authorization-code"`, `"settings": { "app": "google" }`, `"secrets": { "refreshToken": "…" }`.

### 3. The engine refreshes

A worker only ever receives the **access token** — as a bearer, through the same in-process resolver or internal endpoint as every other credential — never the refresh token or the client secret. When the access token has less than a minute to live, the engine refreshes it:

- **One refresher.** Within a node, one thread; across nodes, one node — the credential is locked while it refreshes (its row, `SELECT … FOR UPDATE` in a transaction of its own; on MongoDB a lease in `ec_credential_lock`), and the others then read what it stored. An edit, a rotation or a disable asked meanwhile waits for it: about 10 seconds at most, the longest a token request takes. On MongoDB, when the node that was refreshing has died, it waits for its lease to run out, up to 30 seconds. Providers that **rotate refresh tokens** invalidate the old one at each refresh, so two concurrent refreshes would leave one of them holding a dead token; this cannot happen.
- **Rotation.** A new refresh token in the answer replaces the old one in the same write.
- **Transient failures** (unreachable, 5xx, 429): the still-valid access token is used meanwhile; once it has expired the step fails with a retryable `HTTP_CREDENTIAL`.
- **Permanent failures** (`invalid_grant` — the user revoked the app, the refresh token expired — or `invalid_client`): the credential becomes **`NEEDS_REAUTH`**.

### NEEDS_REAUTH

Steps that name a `NEEDS_REAUTH` credential fail at once, **final** (not retried), with `HTTP_CREDENTIAL` and a message that says what to do — which is what their [incident](/guides/operating-running-processes/#incidents) shows:

```text
HTTP_CREDENTIAL: credential 'sheets-acme' needs re-authorisation (the provider refused its refresh token: … invalid_grant: Token has been expired or revoked.): re-authorise it (POST /workflow/api/credentials/sheets-acme/reauthorize, then open the authorizationUrl it returns), then retry the step
```

Re-authorise — `POST /workflow/api/credentials/{name}/reauthorize` (optional `{"scopes": [...], "hosts": [...]}`) returns a new `authorizationUrl` for the same credential — and retry the incident. The credential keeps its name, hosts and audit trail. With a Micrometer registry, `workflow.credentials.needs.reauth` counts the credentials waiting for a person, and `workflow.credentials.oauth2.refresh{outcome}` every refresh attempt (`refreshed`, `rotated`, `needs_reauth`, `unreachable`…).

### Audit

The credential's trail records `authorization-started`, `authorized`, `reauthorized`, `authorization-failed` (denied consent, a replayed or expired state, someone else's callback), `refreshed` (and whether the refresh token rotated), `needs-reauth` and `use-denied`. An app's trail (`GET /workflow/api/oauth2/apps/{name}/audit`) records its creation, changes, client rotations and deletion.

| Call | Does |
|---|---|
| `GET /workflow/api/oauth2/apps` | Every app, from configuration and the store (no client id or secret) |
| `GET /workflow/api/oauth2/apps/{name}` | One, and the credentials granted to it |
| `POST /workflow/api/oauth2/apps` | Register an app |
| `PATCH /workflow/api/oauth2/apps/{name}` | Change its endpoints, scopes, parameters or hosts. Another `tokenUri` needs `clientSecret` in the same request, and no credential granted to the app |
| `PUT /workflow/api/oauth2/apps/{name}/client` | Rotate its client secret (and id) |
| `DELETE /workflow/api/oauth2/apps/{name}` | Delete — refused (409) while credentials are granted to it |
| `POST /workflow/api/oauth2/authorizations` | Start a consent flow for a new credential |
| `POST /workflow/api/credentials/{name}/reauthorize` | Start one that renews an existing credential |
| `GET /workflow/oauth2/callback` | Where the provider sends the browser back |

Over MCP, `listOAuth2Apps` and `getOAuth2App` are read-only, like the credential tools: consent is given by a person, in a browser.

## Bound to hosts

Every credential lists the hosts it may be sent to — exact names or `*.suffix`; `*` is refused. The HTTP worker checks the request's host before it sends anything, whatever `credentials-to-any-host` says, and refuses with the non-retryable `HTTP_FORBIDDEN_AUTH`. A definition author can name a credential, but cannot point it at a server of their choosing.

Neither can someone who may edit the credential. Changing **where the secret goes** — the `hosts`, or an OAuth2 client's token endpoint — **needs the secret entered again**, over REST and in the console alike; without it the change is refused (`400`) and nothing is saved. Any other change keeps the stored secret.

- `basic`, `bearer`, `api-key`, `oauth2-client-credentials`: send all the type's `secrets` with the change.
- `oauth2-authorization-code`: nobody has typed its tokens, so its hosts change with another consent: `POST /workflow/api/credentials/{name}/reauthorize` with `{"hosts": [...]}`. The new hosts apply once it is granted.
- An OAuth2 **app**: another `tokenUri` needs its `clientSecret`, and is refused (`409`) while credentials are granted to it — their refresh tokens would be sent there. Consents under way are discarded.

MCP tools only read credentials; they cannot change one.

## Managing credentials

In the console, **Integrations → Credentials** (the administration console and the standalone orchestrator; see
[The Integrations menu](/guides/integrations/#the-integrations-menu)): the list with each credential's status — a
*Needs re-authorisation* badge is a person's job — and how many definitions use it. **New** creates one: fill the
fields your type uses (the help under each says which) and leave the rest empty. **Edit** changes description,
hosts and settings; the secret fields come up empty, a secret left empty keeps its value, and one typed is a
rotation. A credential's page shows where it may go, who uses it and its audit, with **Disable**, **Enable**,
**Delete** and, for an OAuth2 consent, **Re-authorise**. Creating one of type `oauth2_authorization_code` (an app
and, optionally, scopes) lands on a link to the provider's consent page; the credential appears once the provider
has sent the browser back. **Integrations → OAuth2 apps** lists the apps, registers new ones and shows the
credentials granted through each.

Over REST, under the same access rule as the rest of `/workflow/api/**`:

```bash
curl -X POST $ENGINE/workflow/api/credentials -H "X-Api-Key: $KEY" -H 'Content-Type: application/json' -d '{
  "name": "slack-acme", "type": "bearer", "description": "Slack bot, ACME workspace",
  "hosts": ["slack.com", "*.slack.com"],
  "secrets": { "token": "xoxb-…" }
}'
```

| Call | Does |
|---|---|
| `GET /workflow/api/credentials` | Every credential (no secrets) |
| `GET /workflow/api/credentials/{name}` | One, and the definitions that name it |
| `GET /workflow/api/credentials/{name}/audit` | Its audit trail |
| `POST /workflow/api/credentials` | Create |
| `PATCH /workflow/api/credentials/{name}` | Change description, hosts or settings. Other `hosts`, or another `settings.tokenUri`, need all of its `secrets` in the same request |
| `PUT /workflow/api/credentials/{name}/secrets` | Rotate: replace all its secrets |
| `POST /workflow/api/credentials/{name}/disable` | Switch off (optional `reason`) — steps fail at once, not retried |
| `POST /workflow/api/credentials/{name}/enable` | Switch back on |
| `DELETE /workflow/api/credentials/{name}` | Delete — refused (409) while a definition names it |

Over MCP, `listCredentials` and `getCredential` let an assistant write a definition that names an existing credential. They are read-only: MCP never receives or sets a secret.

## Standalone HTTP workers

An HTTP worker that runs beside the engine reads the store directly. One that runs on its own (kafka mode) asks the engine over an internal endpoint, authenticated with a service key:

```yaml
# engine
workflow:
  credentials:
    master-key: ${CREDENTIALS_MASTER_KEY}
    service-key: ${CREDENTIALS_SERVICE_KEY}
```

```yaml
# standalone HTTP worker
workflow:
  http:
    credentials:
      engine-url: http://orchestrator:8080
      service-key: ${CREDENTIALS_SERVICE_KEY}
      cache-ttl: 5m          # a rotated or disabled credential takes effect within this time
```

The endpoint is `POST /workflow/internal/credentials/{name}/access`. Without a `service-key` it does not exist (404). Keep `/workflow/internal/**` off the public ingress.

## Failures

| Situation | Step fails with | Retried |
|---|---|---|
| No credential of that name | `HTTP_CREDENTIAL` | No |
| Credential disabled or needing re-authorisation (an OAuth2 refresh refused) | `HTTP_CREDENTIAL` | No |
| Store disabled (no master key) or not installed | `HTTP_CREDENTIAL` | No |
| Engine endpoint or token endpoint unreachable (and the access token expired) | `HTTP_CREDENTIAL` | Yes, per `retries` |
| Request host not in the credential's `hosts` | `HTTP_FORBIDDEN_AUTH` | No |
