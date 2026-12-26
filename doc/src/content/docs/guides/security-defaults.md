---
title: Secure by default
description: What EventConductor refuses until you say otherwise — anonymous callers, secrets from the environment, credentials to arbitrary hosts, unverified tokens, sensitive data without keys — and the switches that open each one.
---

Since 2.27 and 2.28 an EventConductor engine opens nothing to a caller it cannot identify, and a definition
cannot reach a secret, a credential or a host the operator did not hand it. This page lists each default, what
it refuses, and the switch that changes it. The switches that open things are for a laptop or an isolated
network; each says so.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/JJJTiJYDISY" title="EventConductor · 14. Secure and observable by default" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;">Chapter 14 of <em>EventConductor in N minutes</em> (2:39) · English, with English and Spanish subtitles</p>
</div>

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/b__JNjZabgc" title="EventConductor 27 · Secure defaults: secrets, sign-in, and who a process runs for" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 27 (2:24) · English, with English and Spanish subtitles</p>
</div>

## Nobody anonymous: the engine's REST API

`/workflow/api/**` — processes, messages, events, triggers, schedules, sync invocations, updates, operations,
incidents, batch operations — lets a request in when **one** of these holds:

1. `workflow.message-api.api-key` is set and the request sends it as `X-Api-Key`;
2. no key is set and a Spring Security filter chain of the application **covers the request** (its
   `securityMatcher` matches; a chain without one covers everything). What the chain then decides is yours: one that
   permits everything counts too;
3. no key is set and `workflow.message-api.allow-anonymous=true`.

Otherwise the answer is **401**. This holds in **embedded mode** too: an application that embeds the engine
without Spring Security and without a key refuses every API call (until 2.27.0 it answered anybody). The
startup log says which rule applies (`EngineApiAccess`).

```properties
# Choose one.
workflow.message-api.api-key=${ENGINE_API_KEY}          # callers send X-Api-Key
# ...or add Spring Security (a SecurityFilterChain that covers /workflow/api/**)
# ...or, on a laptop only:
workflow.message-api.allow-anonymous=true
```

:::caution[Chains limited to some paths]
Spring Security lets a request that no chain matches through **untouched**. An application whose only chain has
`securityMatcher("/private/**")` does not protect the engine's paths, and until 2.56.1 the engine took that chain as
protection and answered anybody there. Now it refuses what no chain covers: `401` at the API, `403` at the consoles and
MCP, `401` for unsigned webhooks. Cover the engine's paths with a chain of their own, or with a last chain without a
matcher.
:::

The standalone apps (`apps/*-standalone-app`) run Spring Security with HTTP Basic (`SECURITY_USER`,
`SECURITY_PASSWORD`); with `SECURITY_ENABLED=false` their filter chain permits everything, so their API is open —
set an api key if they are reachable.

## Requests a browser sends for another site

A browser attaches the credentials it holds for a site — the HTTP Basic credentials an operator typed at the
consoles' prompt, a session cookie — to the requests other sites make it send. The engine's API is for machines and
carries no CSRF tokens, so a request is judged by the headers browsers add and pages cannot forge:

- **The standalone apps** — with security on or off (`SECURITY_ENABLED=false` needs no credentials, so any page in
  a browser that reaches the app could otherwise post to it) — refuse (`403`) a request that changes state (anything but `GET`, `HEAD`, `OPTIONS`) when the
  browser says it comes from another site (`Sec-Fetch-Site: cross-site` or `same-site`), or — in a browser without
  fetch metadata — when its `Origin` is not the app's own host (`Host`, or `X-Forwarded-Host` / `Forwarded: host=`
  behind a proxy). Opening a worker task stream counts as a change. Requests that carry neither header pass: workers,
  the IDE plugins, scripts, webhooks. The consoles' own pages pass, and Mateu's endpoints (`/mateu/**`) are left to
  Mateu, which accepts only JSON there.
- **Plain HTTP and reverse proxies.** Browsers send `Sec-Fetch-Site` only to HTTPS sites and `localhost`. On a
  plain-HTTP install under another name, every browser is judged by `Origin` against the host it used — the `Host`
  header, or `X-Forwarded-Host` / `Forwarded: host=` when a proxy rewrote `Host`. So a proxy that rewrites `Host` must
  forward one of those (or list the public origin among the trusted origins below); over HTTPS a rewritten `Host` does
  not matter to current browsers.
  Behind nginx: `proxy_set_header X-Forwarded-Host $http_host;` — `$host` drops the port.
- **The worker task stream** (`GET /workflow/api/workers/stream`, only with `workflow.workers.http.enabled=true`)
  leases tasks when it opens, and an image or a no-cors fetch from a page sends no `Origin` over plain HTTP. A
  browser's request there (its `User-Agent` starts with `Mozilla/`, which a page cannot change) is refused unless it
  is provably same-origin (`Sec-Fetch-Site: same-origin`) or comes from a trusted origin. `HEAD` on it answers `405`.
  Worker clients send their own `User-Agent` (Java's and Python's HTTP clients, curl, Node, Go, OkHttp…); a worker
  you wrote yourself must not send one that starts with `Mozilla/`.
- **A browser page on another origin that must call the API** (an operations portal, a gateway serving its own UI):
  list its origin in `eventconductor.security.trusted-origins` (`SECURITY_TRUSTED_ORIGINS`, Helm
  `<component>.security.trustedOrigins`). Origins in `mateu.cors.allowed-origins` are trusted too.
  A trusted origin passes this check only: to read the answers, its page also needs the API to send CORS headers for
  that origin (a gateway that serves the page and proxies the API under its own origin needs neither).
- **An application that embeds the engine** keeps whatever its own Spring Security does. With CSRF protection on
  (Spring Security's default for browser sessions), nothing changes. If it turns CSRF off for the engine's paths
  (so that machine clients can post) while browsers sign in with a cookie or HTTP Basic, set
  `workflow.security.cross-site-guard.enabled=true`: the same check then guards `/workflow/api/**`,
  `/workflow/internal/**`, `/forms/api/**` and `/rules/api/**`. Or add the filter to your own chain:

  ```java
  http.csrf(csrf -> csrf.ignoringRequestMatchers("/workflow/api/**"))
      .addFilterBefore(new io.mateu.workflow.security.browser.CrossSiteRequestGuard(List.of()),
              org.springframework.security.web.authentication.www.BasicAuthenticationFilter.class);
  ```

- **`workflow.message-api.allow-anonymous=true`** (a laptop) turns the check on by itself: an API that needs no
  credentials could otherwise be called by any page open in a browser on that machine.

An engine API key (`workflow.message-api.api-key`) is also out of a page's reach — a page cannot make the browser send
`X-Api-Key` without a CORS preflight — but it does not cover the forms task inbox or the consoles.

## Nobody anonymous: the consoles and MCP

The admin UI (`/_workflow`, `/_workflow-admin`, `/_forms…`, `/_rules`, and any Mateu UI of the application that
mounts the engine's menus), the MCP endpoints (Mateu's `/mateu/mcp` and a Spring AI MCP server exposing the
engine's tools), `GET /rules[/{id}]` and the task-project downloads follow the same rule **without** the api
key — a browser cannot send one: they need a Spring Security filter chain that covers the request or `allow-anonymous=true`, otherwise
**403** with a page saying what to do. One more way in, for the MCP endpoints only: a bearer token the engine
verified itself ([`workflow.security.jwt.*`](#http-the-engine-verifies-the-bearer-token-itself)). The application's own endpoints, the actuator and static resources are
not touched by this check.

- `workflow.ui.enabled=false` does not mount the admin UI at all (404).
- `spring.ai.mcp.server.enabled=false` switches an MCP server off. MCP is opt-in in the first place: it is a
  dependency (`spring-ai-starter-mcp-server-webmvc`) plus a `ToolCallbackProvider` publishing the engine's
  `McpTools`, which the standalone orchestrator has and an embedded application adds itself.

`allow-anonymous=true` opens the API **and** the consoles. It exists for a laptop, a workshop or a test suite:
never set it on anything reachable from a network.

## Tokens are verified by someone, or not trusted

The engine and the forms console can read the caller from a bearer token that something in front — an API
gateway, a service mesh — has already verified. They do not verify it themselves, so they read it only with
`workflow.security.trust-forwarded-token=true` (default `false`); the claims are named by
`workflow.security.claims.*` (Keycloak's by default). An identity the application authenticated itself (Spring
Security) always wins over a forwarded one.

Set it only behind a gateway that verifies every token. Where nothing does, the claims are whatever the caller
typed: on a laptop it lets a script act as "a manager" without a login server (the workshop and the series app
do exactly that, and say so), and nowhere else.

## Who a process runs for: the initiator

Every process records its **initiator**: the identity of whoever started it, taken from the caller the engine
identified when the process was created. It is an identity, **never a token**. The engine does not store, queue
or forward a caller's bearer token anywhere: a token expires long before a process that waits a day, and a
stored token is a credential anyone who reads the database could replay.

| Field | What it holds |
|---|---|
| `type` | `user` (a caller identified at the door), `system` (the engine itself: a cron start) or `service` (a machine identity the engine verified) |
| `subject` | the caller's id (`workflow.security.claims.subject`); `system` for the engine |
| `roles`, `scopes` | what the caller held when the process was created |
| `claims` | only the claims `workflow.security.context.claims` names (default: none) |

- Sub-processes, CONTINUE_AS_NEW runs and test runs inherit their origin's initiator, so a child runs for
  the same person. A cron start runs as `system`. A caller nobody identified (the laptop's
  `allow-anonymous`) leaves no initiator.
- Every task the engine dispatches carries it. A handler reads it as `TaskContext.initiator()` on every
  transport: embedded, Kafka, HTTP and gRPC workers.
- REST (`initiator` on `GET /workflow/api/processes/{id}`), MCP (`getProcessDetails`) and the console
  (*Started by*) show it. The listings filter by it (`startedBy`).
- The step a person completed records them as its `actor` (`user:<subject>`, a human task). Operators'
  manual operations stay in the process log (`OperatorAudit`).

Claims are opt-in one by one, for example `workflow.security.context.claims=tenant,department`. Whatever is
listed is stored on every process and sent to every worker, so leave out anything you would not put in a log
line. The claims not listed are dropped when the caller is identified, before a creation request reaches a
topic or the outbox.

The initiator is a snapshot: a role the person loses later does not change processes already running. A step
that must re-check authority is a human task whose form has `requiredRoles`.

An initiator comes **only from a verified credential** — a token the engine or the application verified, a
signed message (below) — or is the engine itself. Never from a field of a message: a creation request's
`caller` on a Kafka topic is replaced by what its envelope proves, or by nothing when the topic is not checked
and the payload is all there is (then it is as good as the broker ACLs on that topic, see the next section).
Every task carries the engine's signature for its worker to check (see
[Workers › Is this task real?](/guides/workers/#is-this-task-real)), and a worker or an `HTTP_CALL` can get a
token for the initiator (next section).

## Tokens on behalf of the initiator (token exchange)

A worker that must call another service **as the user** — so that service applies the user's own permissions —
asks for a token: `ctx.tokenFor("orders-api", "orders:read")` in a handler, or `auth: { type: on-behalf-of }` on an
`HTTP_CALL`. It is an OAuth 2.0 **Token Exchange** (RFC 8693): the *subject token* is the engine's signed statement
of who the process runs for (an **initiator token**: `iss` the engine, `sub` the user, `aud` the identity
provider, 15 minutes), and the client that asks is the *actor*. The identity provider decides — it must trust the
engine as an issuer and allow that client to exchange for that audience. No user token is ever stored or queued.

| Mode | Who exchanges | Worker settings | Engine settings |
|---|---|---|---|
| `direct` | the worker, with its own client | `eventconductor.worker.token-exchange.mode=direct`, `token-uri`, `client-id`, `client-secret` | `workflow.security.initiator-tokens.enabled=true`, `.audience` = the provider's issuer: every task of a user's process carries `initiatorToken` |
| `engine` | the engine, with its client, for audiences it lists | `eventconductor.worker.token-exchange.mode=engine` (a remote worker uses its engine url and key; others set `engine-url`, `api-key`) | `workflow.security.token-exchange.token-uri`, `client-id`, `client-secret`, `allowed-audiences`; the worker presents the task's assertion to `POST /workflow/api/workers/token-exchange` |

Workers embedded in the engine use the engine's exchange in process. Tokens are cached in memory, per user,
audience and scopes, until 30 seconds before they expire. A process with no user initiator (none, `system`, a
`service`) gets no token: `TaskTokens.NoInitiatorException` in a handler, `HTTP_NO_INITIATOR` on an `HTTP_CALL`
(final). A refusal by the provider is `HTTP_TOKEN_EXCHANGE` (final; retried when the provider could not be reached).

**Keycloak** (26, the token-exchange feature for external tokens; this setup is exercised against Keycloak 26.4 by
the chaos campaign's secure cells):

1. Start Keycloak with `--features=token-exchange,admin-fine-grained-authz:v1`. The `:v1` matters: in 26 a plain
   `admin-fine-grained-authz` is version 2, and the per-provider and per-client *Permissions* tabs used below
   (`…/management/permissions`) answer 501.
2. Keycloak fetches the engine's JWKS and checks the token's issuer itself. Over plain HTTP (a local setup) the realm
   needs *Require SSL* = `none`, or Keycloak refuses the provider's URLs.
3. In the realm, add an **OpenID Connect identity provider** `eventconductor`: *Issuer* = the engine's
   `workflow.security.signing.issuer` (default its `spring.application.name`), *Validate signatures* on, *Use JWKS URL*
   = `https://<engine>/workflow/.well-known/jwks.json`, *Sync mode* `import`. The JWKS is public, on the embedded
   engine and on the standalone orchestrator alike.
4. On that identity provider, *Permissions* → enabled → `token-exchange`: a client policy listing the clients that
   may exchange (the worker's client in `direct` mode, the engine's in `engine` mode). Enable the permissions
   *before* you create the policy: enabling them is what creates `realm-management`'s authorization settings, where
   the policy goes.
5. On each target client (`orders-api`), *Permissions* → `token-exchange`: the same clients.
6. Engine: `workflow.security.initiator-tokens.audience=https://<keycloak>/realms/<realm>` (the realm's issuer,
   which Keycloak expects as the subject token's `aud`). No `subject_issuer` is needed: Keycloak finds the provider
   by the token's `iss`.
7. **Users who already exist in the realm.** On an exchange, Keycloak imports the provider's user (`sub`) as a
   brokered user. If a realm user already has that username, the exchange is refused with `User already exists`.
   Keycloak does not run the first-login flow during a token exchange, so nothing links them automatically. This is
   the usual case when the same Keycloak also issues the users' tokens to the engine. Either link each such user to
   the provider ahead of time, with the engine's initiator subject as the provider's user id:
   `POST /admin/realms/<realm>/users/<id>/federated-identity/eventconductor` with
   `{"identityProvider": "eventconductor", "userId": "<subject>", "userName": "<subject>"}`. The subject is
   `preferred_username` by default; see `workflow.security.claims.subject`. Or add a *Username Template Importer*
   mapper to the provider, so its users are separate shadow users. The target service then sees the shadow user,
   not the realm user.

The initiator token carries a `typ` claim of `ID` in its payload. Keycloak refuses a subject token without one
(`token type not supported`); other providers ignore it.

Okta, Entra ID and Auth0 call it *token exchange* or *on-behalf-of* with their own setup; the request the engine
and workers send is the standard RFC 8693 form (`grant_type=urn:ietf:params:oauth:grant-type:token-exchange`,
`subject_token_type=urn:ietf:params:oauth:token-type:jwt`, `audience`, `scope`, client credentials as HTTP Basic).

## Every inbound command is authenticated, whatever the channel

A command — start a process, update it, a message, a signal, a task's completion, an operation — reaches the
engine over HTTP (REST, MCP, the consoles, synchronous invocation) or over Kafka (`upstream`,
`upstream-<shard>`, `messages`). Each channel has a way to prove who sent it.

### HTTP: the engine verifies the bearer token itself

Set the identity provider and the engine verifies every bearer token on `/workflow/api/**` and the MCP
endpoints (`/mcp`, `/sse`, `/workflow/mcp` and Mateu's `/mateu/mcp`), with no gateway and no Spring Security:

```properties
workflow.security.jwt.issuer-uri=https://idp.example.com/realms/acme
# or the keys directly:  workflow.security.jwt.jwk-set-uri=https://idp.example.com/realms/acme/protocol/openid-connect/certs
workflow.security.jwt.audiences=eventconductor
workflow.security.jwt.clock-skew=60s
```

| The request carries | The engine |
|---|---|
| a token that verifies (signature by a key of the issuer, `iss`, `aud` when audiences are set, `exp`/`nbf` within the skew) | lets it through the API's door (no `X-Api-Key` needed) and the MCP endpoints' (no Spring Security needed), and makes it the caller: the initiator of what it starts |
| a token that does not | answers **401** with `WWW-Authenticate: Bearer error="invalid_token"` and the reason. Never an anonymous caller, never passed on to be read unverified |
| no bearer token | applies the other rules: the api key, the application's Spring Security, `allow-anonymous` |

The keys are discovered from `<issuer-uri>/.well-known/openid-configuration` at the first token (an identity
provider that is down at start does not stop the engine) and refreshed when a token names a key not seen
yet, which is how a key rotation at the provider is picked up — at most once every 10 seconds, so tokens
naming made-up keys do not become a stream of requests to the provider. The claims are read with
`workflow.security.claims.*`, like a forwarded token. An identity the application's own Spring Security
authenticated still wins over this one, which wins over a forwarded token nobody verified.

| Mode | When |
|---|---|
| `workflow.security.jwt.*` | the engine faces callers with tokens directly |
| Spring Security in your application | you already have it (embedded engine) |
| `trust-forwarded-token=true` | a gateway in front verifies every token |
| `X-Api-Key` | service-to-service with one shared secret, no user |

### Kafka: producer-signed messages

A message on a command topic is believed when it carries a **signed envelope** in the `ec-auth` record
header: a JWS by a producer the engine knows, over a digest of the message, for this engine (`aud`), short
lived (`exp`) and once (`jti`, remembered until it expires). Every EventConductor component signs when
`workflow.security.signing.enabled=true`: a Kafka worker's replies, the forms engine's task completions, a
service using the engine's publishers. Any other producer can build the same envelope (a compact JWS, ES256
or RS256, `typ: ec-envelope+jwt`):

| Claim | Value |
|---|---|
| `iss` | the producer's name, as registered on the engine |
| `aud` | the engine's `workflow.security.inbound.audience` (`eventconductor`) |
| `iat`, `exp`, `jti` | issued, expiry (the longest a message may wait), a unique id |
| `ec_dig` | base64url SHA-256 of the message's canonical JSON: keys sorted, nulls, `false`, empty strings, arrays and objects left out |
| `ec_user` | optional: the end user, as the producer identified them (believed only from a producer trusted to assert users) |
| `ec_user_token` | optional: the end user's own token, which the engine verifies with `workflow.security.jwt.*` and a grace for the time in the queue |

An envelope without that `typ` is refused ("not an envelope"): a task assertion or an initiator token signed
with the same key is not one.

**"Once" is per engine process.** The `jti`s are remembered in the memory of the replica that verified them,
until they expire. Another replica, or the same one after a restart, has not seen them: a record copied — header
and value — to a partition another replica reads, or produced again after a restart, verifies again while its
`exp` holds. Whoever can do that already writes to the topic, and gains one more delivery of a message a
registered producer really signed — never a message of their own. Two things bound it: the envelope's lifetime
(the producer's `workflow.security.signing.ttl`, ten minutes by default — keep it as short as the topic's delay
allows) and the engine's own idempotence (a creation's idempotency key or business key, a report for a step
already settled). A message that is not idempotent by nature — a signal, or a correlated message without a `deliveryId` — is delivered
once more. Broker ACLs on the command topics remain the control against it.

On the engine, the producers and the mode of each topic:

```properties
workflow.security.inbound.mode=enforce               # off | warn | enforce, every command topic
workflow.security.inbound.topics.messages.mode=warn  # a topic of its own
workflow.security.inbound.producers.billing.jwks-uri=https://billing.internal/.well-known/jwks.json
workflow.security.inbound.producers.gateway.public-keys.gw-2026=-----BEGIN PUBLIC KEY-----...
workflow.security.inbound.producers.gateway.trusted-to-assert-users=true
workflow.security.inbound.user-token-grace=15m
```

| Mode | A message whose envelope is missing, forged, expired, replayed, for another engine or about another message |
|---|---|
| `off` (default) | is not checked: whoever can write to the topic is trusted, as before |
| `warn` | is logged (`would be refused (<reason>)`) and processed as it came: turn it on first, watch, then enforce |
| `enforce` | is **parked on the dead-letter topic** with the reason (`Refused on 'upstream': replayed`) and never processed |

A message that passes runs as the identity its envelope establishes: the end user whose token it carried,
the end user a trusted producer asserted, or else the producer itself — a `service` initiator
`producer:<name>`. The `caller` in the message's own fields is ignored.

The engine is always a producer of its own (its REST doors in Kafka mode, its re-routes between shards),
trusted to assert the users it verified, and signs with `workflow.security.signing.keys` — give **every engine
pod the same key**, or one replica refuses what another re-routes (the engine warns at start when the keys are
generated). Its public keys are at `/workflow/.well-known/jwks.json`.

**Key rotation.** Add the new key to `workflow.security.signing.keys` *after* the current one (the first
signs, all are published), roll it out, swap the order, roll it out again, and remove the old key once the
longest `ttl` has passed. A producer with a `jwks-uri` is re-read when an envelope names a key not seen yet.

### Webhooks, CloudEvents and the topics nobody signs

- **Webhooks** keep their HMAC signature (`X-Signature`, below): the sender is the endpoint's secret holder.
- **CloudEvents** carry who they are for in the CloudEvents *authcontext* extension (`authtype`, `authid`).
  A `PUBLISH_EVENT` writes the process's initiator there, and signs it (`ecauth`, a producer envelope over the
  event's id, source, type, subject, authcontext and data) when the sender signs
  (`workflow.security.signing.enabled`). A process an event trigger starts runs **for** that identity only
  when the `ecauth` signature verifies against a registered producer (`workflow.security.inbound.producers.*`;
  a producer trusted to assert users vouches for the user, any other for itself, `producer:<name>`) or the
  event's source matches `workflow.events.trusted-authcontext-sources` (exact, or a `prefix*`). Otherwise the
  authcontext is a claim: the process runs as the engine (`system`), as before. A signature that does not
  verify is logged and believed in nothing. The webhook gateway marks its events `service_account`
  `webhook:<endpoint>` — trust its sources to have processes run for the webhook sender.
- **The engine's internal topics** (`outbox`, domain events, task topics, replies between shards when they
  carry no command) are not signed: they are the engine talking to itself. Protect them with broker ACLs
  and mTLS: only the engine's principal writes `outbox`, `upstream*` and the task topics; workers read their
  task topics and write `upstream`; nobody else writes any of them.

## Definitions cannot pick their own secrets

A definition is written by whoever can write a definition; the credentials belong to the operator.

- **`${secret:NAME}` resolves only from `workflow.http.secrets.<NAME>`** (2.27.0). Before, a name not listed
  there fell back to any environment variable or Spring property — a definition could send a database password
  to a host of its choosing. `workflow.http.secrets-from-environment=true` restores the old lookup; don't.
- **Literal credentials in a definition fail validation**, as does `${secret:}` outside an inline `auth` block,
  and an LLM key in a definition: LLM keys live only in `workflow.llm.connections.<name>.api-key`.
- **Credentials are bound to hosts** (2.28.0). A named auth profile is applied through a `connection` (bound to
  its base URL), or on an absolute `url` only when the host is in `workflow.http.auth.<name>.hosts` — or, with no
  `hosts`, when `workflow.http.allowed-hosts` is set. Otherwise the step fails, not retryable, with
  `HTTP_FORBIDDEN_AUTH`. `workflow.http.credentials-to-any-host=true` restores the earlier behaviour.
- **Internal addresses are refused for absolute URLs** (`HTTP_FORBIDDEN_HOST`): reach an internal service
  through a `connection`.

```properties
workflow.http.connections.payments.base-url=https://payments.example.com
workflow.http.connections.payments.auth=payments-key
workflow.http.auth.payments-key.type=api-key
workflow.http.auth.payments-key.header=X-Api-Key
workflow.http.auth.payments-key.value=${PAYMENTS_API_KEY}
workflow.http.secrets.PARTNER_TOKEN=${PARTNER_TOKEN}    # the only ${secret:PARTNER_TOKEN} there is
```

See [HTTP calls](/guides/http-calls/) for connections, auth profiles and inline `auth` blocks.

## Webhooks are signed

- **Git-import webhooks** (`/workflow/webhooks/*`, and the forms, rules and tasks ones) make the engine clone a
  repository and replace definitions. With repositories configured and no `workflow.git-import.webhook-secret`
  (or `forms.`/`rules.`/`tasks.git-import.webhook-secret`), they answer **401** unless a
  Spring Security filter chain covers the request or `allow-anonymous=true` (2.28.0).
  On the standalone apps a webhook with its secret set is let past HTTP Basic, and only its signature or token
  check lets it in (2.57.0); without a secret it stays behind Basic.
- **The webhook gateway** checks each delivery's HMAC signature: required for GitHub, and for a `generic`
  endpoint whenever it has a `secret` — an endpoint without one accepts what it is sent, so keep it behind
  something that checks. See [Starting a workflow from a webhook](/guides/webhooks/).

## Sensitive variables need keys

Encryption is declared per definition: `sensitiveVariables: [cardNumber, "patient.*"]` (and `sensitiveOutputs:
true` on a step) marks what is sensitive. What is secure by default is what happens then (2.32.0):

- a definition that declares sensitive variables is **refused without encryption keys**
  (`workflow.encryption.keys.<id>`, the base64 of 32 bytes, and `workflow.encryption.active-key`), and an engine
  whose store already holds encrypted values does not start without them;
- the values are sealed with AES-256-GCM in process and step rows, the outbox, Kafka, the HTTP task queue,
  forms, batch parameters and rendered HTTP/LLM requests, shown as `••••` in the console, REST and MCP, and
  scrubbed from logs;
- revealing one needs a role in `workflow.security.sensitive.reveal-roles` (default: nobody) and a reason, and is
  audited; an api key alone never reveals;
- an `LLM_CALL` or `AGENT` step that reads one is refused at load unless it opts in with
  `allowSensitiveVariables: true`.

See [Sensitive data and encryption](/guides/sensitive-data-and-encryption/).

## Observability is opt-in

Nothing is exported until the host application asks: metrics need a `MeterRegistry` (Actuator + the Prometheus
registry gives `/actuator/prometheus`), and tracing is **off** — `management.tracing.sampling.probability`
defaults to `0.0` in the standalone apps. See [Observability](/reference/observability/).

## The laptop switches, in one place

| Setting | Default | What it opens | Where it belongs |
|---|---|---|---|
| `workflow.message-api.allow-anonymous` | `false` | the REST API, the consoles, MCP | a laptop, a workshop, a test suite |
| `workflow.security.trust-forwarded-token` | `false` | the caller read from an unverified bearer token | behind a gateway that verifies tokens; a laptop |
| `workflow.http.secrets-from-environment` | `false` | `${secret:NAME}` from any environment variable or property | nowhere new |
| `workflow.http.credentials-to-any-host` | `false` | credentials sent to absolute URLs outside `hosts` / `allowed-hosts` | nowhere new |
| `SECURITY_ENABLED` (standalone apps) | `true` | a permit-all filter chain: the API and consoles of that app | a laptop, or with an api key |

The repository's demos — `examples/workshop-hotel-booking` and `examples/video-series` — set
`allow-anonymous` and `trust-forwarded-token` so that they run with one command and no login server, and say so
next to each line. Copy their definitions, not those two lines.
