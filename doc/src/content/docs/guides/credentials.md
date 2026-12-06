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

With a data source the credentials are kept in the engine's database (tables `workflow_credential` and `workflow_credential_audit`, applied by the module's own migrations with their own history table, `flyway_credentials_history`); without one, in memory. `workflow.credentials.persistence` forces `jdbc` or `memory`.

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

An `oauth2-client-credentials` token is cached until a minute before it expires. When the token endpoint refuses the client (a 4xx), the credential becomes **`NEEDS_REAUTH`** and steps that name it fail at once until someone rotates it.

## Bound to hosts

Every credential lists the hosts it may be sent to — exact names or `*.suffix`; `*` is refused. The HTTP worker checks the request's host before it sends anything, whatever `credentials-to-any-host` says, and refuses with the non-retryable `HTTP_FORBIDDEN_AUTH`. A definition author can name a credential, but cannot point it at a server of their choosing.

## Managing credentials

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
| `PATCH /workflow/api/credentials/{name}` | Change description, hosts or settings |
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
| Credential disabled or needing re-authorisation | `HTTP_CREDENTIAL` | No |
| Store disabled (no master key) or not installed | `HTTP_CREDENTIAL` | No |
| Engine endpoint or token endpoint unreachable | `HTTP_CREDENTIAL` | Yes, per `retries` |
| Request host not in the credential's `hosts` | `HTTP_FORBIDDEN_AUTH` | No |
