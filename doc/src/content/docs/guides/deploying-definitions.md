---
title: Deploying Definitions over HTTP
description: Publish a workflow definition from the IDE ("Deploy to engine") or a CI job with PUT /workflow/api/definitions/{id} — authenticated with an API key, HTTP Basic or OAuth2, validated and versioned like an import.
---

An engine reads its definitions from directories and git repositories. The **deployment API** adds a third
way in: send the definition over HTTP. The IDE plugins use it for **Deploy to engine**, and a CI job can use
it to publish what passed its tests.

```http
PUT /workflow/api/definitions/{id}        the .ec / .ec.yaml / .json text → 201 new, 200 updated
DELETE /workflow/api/definitions/{id}     archive a definition deployed here → 200
```

It is **off by default** (`workflow.deployment.enabled=true` turns it on) and **never anonymous**.

## Same pipeline as an import

The body is what a definition file holds — YAML or JSON, written as in the repository. It goes through the
pipeline a directory or git import uses: source validation (an unknown key such as `retires:` is an error),
the schema, connector expansion, task-contract pinning and versioning. A new version is recorded only when
the content changed, so deploying the same text twice is a no-op (`"changed": false`).

```bash
curl -X PUT https://engine.example.com/workflow/api/definitions/hotel-booking \
  -H 'X-Api-Key: '"$EC_DEPLOY_KEY" -H 'Content-Type: application/yaml' \
  --data-binary @workflows/hotel-booking.ec.yaml
```

```json
{"id":"hotel-booking","name":"Reserva","version":4,"previousVersion":3,"created":false,"changed":true,"status":"ACTIVE"}
```

A definition that does not validate is a `400` whose `problems` list each problem on its own, which is what
the IDE shows:

```json
{"status":400,"detail":"Workflow definition file 'deployment of hotel-booking' is invalid:\n/steps/2/type: …","problems":["/steps/2/type: …"]}
```

The `{id}` in the path is the definition id. A document that declares another `id:` is refused (`400`); one
that declares none takes the path's. Running processes keep the version they started with.

## Who may deploy

The server decides, by configuration. Any of these, together or alone:

### API key

A named key, sent as `X-Api-Key`. The name is who deployed, in the audit log. Store the key's SHA-256 rather
than the key itself:

```properties
workflow.deployment.enabled=true
workflow.deployment.api-keys.ci={sha256}5f2b…            # echo -n "$KEY" | shasum -a 256
workflow.deployment.api-keys.laptop-ana=a-plain-key-also-works
```

A deployment key only deploys and archives: it is not the engine API key (`workflow.message-api.api-key`)
and does not open the rest of the API.

### HTTP Basic

A user the application authenticates, holding the deploy role. In the standalone orchestrator app, users
beyond the admin are configured with a **BCrypt hash** (a clear password is refused at startup):

```properties
workflow.deployment.enabled=true
workflow.deployment.required-roles=eventconductor-deployer
eventconductor.security.users.ci.password={bcrypt}$2a$10$…   # htpasswd -bnBC 10 '' "$PASSWORD" | tr -d ':'
eventconductor.security.users.ci.roles=eventconductor-deployer
```

In an application that embeds the engine, any Spring Security setup works: the caller's roles are its
`ROLE_` authorities.

### OAuth2 bearer token

A JWT from your identity provider, holding the required scopes and roles. The standalone app turns its
resource server on when an issuer or a JWK set is configured; scopes come from `scope`/`scp`, roles from
`workflow.security.claims.roles` (default `realm_access.roles,roles`):

```properties
workflow.deployment.enabled=true
workflow.deployment.required-scopes=eventconductor.deploy
spring.security.oauth2.resourceserver.jwt.issuer-uri=https://idp.example.com/realms/acme
```

A caller must hold **every** role in `required-roles` and **every** scope in `required-scopes`. With neither
configured, only API keys can deploy: an authenticated user is refused (`403`) rather than let in by an
empty requirement. No credentials at all is `401`.

### The IDE's local engine

`workflow.deployment.allow-unidentified=true` lets anybody deploy. The dev engine's `local` profile — the
engine the IDE plugins start on the fly, bound to `127.0.0.1` — sets it. Never on an engine reachable on a
network.

Every deployment and archive writes an `AUDIT deployment:` line to the log: who, which id, which version.

## Coexisting with directory and git imports

- Deployed definitions are recorded under their own source, `deployment-api`. No directory or git import
  prunes them: removing a file from a repository never archives a definition someone deployed.
- A definition a directory or git source holds is **managed there**: deploying over it is a `409` that names
  the source. Otherwise the next import would silently put the file's version back.
- `DELETE` archives only definitions deployed through this API (`409` for the others, `404` when the id does
  not exist). Deploying an archived definition again puts it back into service, as a file that comes back does.
- What the document declares (`status: DISABLED`) stays a floor that deploying does not lift.

## From the IDE

**EventConductor: Deploy to Engine** — in the editor's and the project view's context menus, the editor tab
menu and *Tools* in IntelliJ; the title bar of the graph editor, the explorer menu and the command palette in
VS Code. It deploys the file as it is in the editor, unsaved edits included, under the `id:` it declares or
its file name without the suffix (`reserva.ec.yaml` → `reserva`), after a confirmation naming the engine.

In IntelliJ it asks **Local** (the engine started on the fly) or **Remote** (the engine from *Configure Test
Engine*). The remote engine's authentication is one of:

| Method | What the IDE sends |
|---|---|
| API key | `X-Api-Key` |
| HTTP Basic | `Authorization: Basic …` |
| OAuth2 login (browser) | Authorization code + PKCE: the IDE opens the browser, the identity provider redirects to a one-shot listener on `127.0.0.1` (register `http://127.0.0.1/*` as a redirect URI of the client), and the refresh token is kept in the IDE's password store, so later calls need no browser. IntelliJ only |
| OAuth2 client credentials | A service account's token from the token endpoint (client id + secret), cached until it nearly expires |
| Bearer token | A token you paste |

Secrets, client secrets and refresh tokens are kept in the IDE's password store (IntelliJ PasswordSafe, VS
Code SecretStorage), never in settings. Credentials are only sent over HTTPS, except to `localhost`.
