# Security context: who a process runs for, and how that reaches workers, HTTP calls and events

Status: accepted (2026-12-17). Delivered in five phases, one pull request each.

## The problem

The engine authorizes the caller at the door: a token or a Spring Security login, the definition's
`requiredRoles`/`requiredScopes`, namespace isolation. After that, the identity is gone:

- The process records only `initiatingActor`, a bare subject string. There is nothing to answer "which
  roles did the person who started this hold?" a day later.
- A worker receives ids and variables. It cannot tell on whose behalf it is working, so it cannot
  authorize, audit or personalise anything by user.
- An `HTTP_CALL` authenticates with the platform's own credentials (a connection's auth profile or a
  stored credential). The service it calls never learns which user the call is for.
- An event published by `PUBLISH_EVENT` carries no actor, and a process started by an event has none.

## What is never done: forwarding the user's token

The obvious answer, passing the caller's JWT along, is rejected:

- **It expires.** An access token lives minutes. A process lives minutes to weeks: the token is dead long
  before a step a day later runs.
- **It is a credential at rest.** Stored on the process, in the outbox, on Kafka or in an HTTP worker's
  queue, a bearer token is a replayable credential sitting in places backups and operators can read.
- **It has the wrong audience.** A token issued for the engine's API is not a token for the payments
  service. Forwarding it trains every downstream service to accept tokens not meant for it.

**Raw user tokens are never stored, queued or sent by the engine.** What travels is the *identity*:
who, which roles and scopes, and a few claims the operator allows. Where a downstream service needs a
token, the engine obtains a fresh, short-lived one for that service at the moment of the call.

## The model

### Initiator

Captured once, when a process is created, and immutable afterwards:

| Field | Meaning |
|---|---|
| `type` | `user` (a person or client identified at the door), `system` (the engine acting for itself: cron, a timer-only start with no caller), `service` (a machine identity the engine verified: a signed webhook, a trusted event source) |
| `subject` | the caller's stable id (`sub`, or the login); `system` for the system identity |
| `roles`, `scopes` | what the caller held at creation |
| `claims` | the claims named in `workflow.security.context.claims` (default: none), as strings |

It is the snapshot `AuthorizationContext` already was at the door, now kept. The trade-off is the one
that class documents: revocation and mid-flight role changes do not take effect; the process runs with
the authority it was started with. A process that must re-check authority at a later step does so with
a human task (a form with `requiredRoles`), not by re-reading the initiator.

`initiatingActor` stays, equal to `initiator.subject`, so every existing reader keeps working.

**The rule: an initiator comes only from a verified credential, or is the system identity.** It never
comes from a field of a payload that nobody verified. A token the engine verified, a login, a signed
Kafka envelope from a registered producer, an HMAC-checked webhook and a signed CloudEvent all count.
A `caller` object in a JSON message does not count on its own. Phase 2 enforces this on every channel.
Until a channel enforces it, the initiator from that channel is only as trustworthy as that channel's
access control (see "Open risks").

Where it comes from:

| Start | Initiator |
|---|---|
| REST, console, MCP, synchronous invocation | the caller resolved at the door; a caller nobody identified (anonymous laptop mode) gives none |
| PROCESS step (sub-process), CONTINUE_AS_NEW, test runs | **inherited** from the parent / previous run, so a child runs for the same person |
| cron schedule | `system` |
| domain event / webhook (phase 5) | `service` for a verified webhook; the event's `authcontext` when its source is trusted; otherwise `system` |

### Actor

Who did a particular thing to a running process, which may differ from the initiator:

- **A human task:** the person who completed it. The forms engine names them on its reply
  (`user:<subject>`), and the step execution records it where it records the worker that held a task.
- **An operator:** already audited by `OperatorAudit` (`operator:<subject>` on the process log, with the
  reason). Unchanged.

The initiator is "for whom the process runs"; the actor is "who did this step". Workers receive the
initiator. A step a person completed was done by that person, and that is on the step, for audit.

### Claims allow-list

`workflow.security.context.claims` lists the token claims copied into the initiator (for example
`tenant, email, department`). Default empty: a deployment opts in claim by claim, because whatever is
listed is stored on every process and sent to every worker. Roles and scopes are always kept: flow
authorization and namespace isolation already depend on them.

## Where it goes

### Phase 1: workers in the engine's trust boundary

`TaskExecutionRequested` gains an `initiator` component, null and left off the wire when the process has
none (back-compatible: older workers ignore it, older engines do not send it). It is stamped at the single
point every task leaves through (the downstream publishers), from the process, so no call site can forget
it.

`TaskContext.initiator()` exposes it to handlers in `worker-embedded`, `worker-kafka` and the gRPC/HTTP
workers, and `RemoteTask` carries it to `worker-remote`. On its own the initiator
is only as trustworthy as the transport. Phase 3 makes it verifiable on every transport.

The process detail, REST (`initiator` on the process view) and MCP show it; the processes list filters by
*started by* (the subject).

### Phase 2: inbound authenticity (whatever the channel)

The engine checks that a command (start a process, update one, send a message or signal, complete a
task, an operator operation) comes from someone it can identify, on every channel it accepts commands from.

**REST, MCP, console and synchronous invocation.** The engine can verify bearer JWTs itself, as a Spring
resource server. It does not need a gateway, and it does not rely on the laptop-only `trust-forwarded-token`.

- Configuration: `workflow.security.jwt.issuer-uri` or `jwk-set-uri`, plus `audiences` and `clock-skew`.
- A verified token becomes the caller: subject, roles and scopes through the existing claim mappings,
  and claims cut to the allow-list.

There are three modes, documented side by side in the security-defaults guide:

- **engine-verified**: this phase.
- **application-verified**: the app's own Spring Security chain.
- **gateway-verified**: `trust-forwarded-token`, only behind a gateway that verified the token.

An unverifiable token is a 401, not an anonymous caller.

**Kafka upstream and ingress.** Today, anyone who can write to `upstream` can start processes as anyone.
That covers `ProcessCreationRequested` and every other inbound command: messages, signals, updates,
task reports from outside the engine. The fix is a producer-signed JWS envelope per message:

- The JWS goes in a record header, `ec-auth`, over a digest of the record value.
- Claims:
  - `iss`: the producing service, registered in `workflow.security.producers.<name>.jwks-uri` or a PEM key.
  - `aud`: the engine (`workflow.security.inbound.audience`).
  - `exp`, `jti`: the `jti` is checked against a replay cache sized to the `exp` window.
  - `ec_dig`: the value digest.
- Optionally, the end user, in one of two forms:
  - `ec_user_token`: the user's own JWT. The engine verifies it like a REST token, with a configurable
    grace for queue delay (`workflow.security.inbound.user-token-grace`).
  - `ec_user`: claims asserted by a producer marked `trusted-to-assert-users`.
- Otherwise the initiator is the producer itself (`service`, subject `producer:<name>`).

Modes are per topic: `workflow.security.inbound.topics.<topic>.mode` = `off`, `warn` or `enforce`.
`enforce` turns away an unsigned, badly signed, expired, replayed or tampered record: it goes to the
dead-letter topic with a `refused: <reason>` header and a log line and metric. It is never dropped
silently and never processed.

**Webhooks** keep their per-provider HMAC. A verified delivery is the `service` identity
`webhook:<endpoint>`.

**CloudEvents** are believed as identity in either of two cases. The source may be bound as trusted
(`workflow.events.trusted-authcontext-sources`, valid only on a topic whose ACLs the operator controls).
Or the event may carry a JWS (same envelope, as the `ecauth` extension attribute) from a registered
producer. Otherwise the event can still trigger a process, as `system`, but its `authcontext` is ignored.

**Engine-internal topics** (outbox to self, shard re-routing, `downstream` replies from the engine's own
built-in workers) are covered by mTLS and broker ACLs, not by signing. They carry the engine's own
traffic: a principal that can write there can already act as the engine, and signing every hop would
double the cost of the hot path for no new boundary. This is documented as a requirement of a Kafka
deployment (an ACL matrix in the guide). Task reports from external Kafka workers are the exception: they
come from outside, so they go under the per-topic modes above. A worker key is a registered producer.

### The two guarantees to workers

1. **A worker can verify that a task is legitimate**: the engine issued it, for this process, step and
   input, recently, once. This holds on every transport, not only remote HTTP. An embedded worker is
   trusted by construction but gets the same API. Anyone who can write to the tasks topic on Kafka
   could inject a task. A remote HTTP or gRPC task crosses a network.
2. **A worker can get a token for the initiator** to call another service from its own code, not only
   through the built-in `HTTP_CALL`. The token is minted for that audience, short-lived, and never persisted.

### Phase 3: engine-signed task assertions (guarantee 1)

With `workflow.security.task-assertions.enabled`, every `TaskExecutionRequested` carries an `assertion`.
It is a compact JWS the engine signs at dispatch:

| Claim | Value |
|---|---|
| `iss` | the engine's issuer (`workflow.security.task-assertions.issuer`) |
| `aud` | the task's topic (the worker pool it was dispatched to) |
| `sub` | the initiator's subject (absent when the process has none) |
| `ec_init` | the initiator: type, roles, scopes, allowed claims |
| `ec_task` | task execution id, process id, step id, workflow definition id, task id, attempt |
| `ec_in` | SHA-256 over the task's variables (canonical: sorted by name), as base64url |
| `iat`, `exp` | now, now + `ttl` (default 10 minutes) |
| `jti` | task execution id + attempt: one per dispatch |

Keys:

- **Configured:** `workflow.security.task-assertions.keys`, PKCS#8 PEM, RSA or EC, each with a `kid`.
  The first key signs. Every listed key is published, so a rotation is: add the new key second, then
  move it first, then drop the old one once its tasks have expired.
- **Generated:** an EC P-256 key generated at start when none is configured. This is for development:
  it changes on restart, and with several engine replicas each replica has its own key.

The public keys are served at `/workflow/.well-known/jwks.json`, without authentication: they are public keys.

The verifier is `TaskAssertionVerifier` in `worker-api`. `worker-kafka`, `worker-remote` and
`worker-embedded` use it through the shared `TaskDispatcher`. It is configured per worker with
`workflow.worker.task-assertions.mode`:

- **`off`** (default): the assertion is not checked.
- **`warn`**: the worker logs a task that fails verification and runs it anyway.
- **`enforce`**: the worker refuses a task that is unsigned, badly signed, expired, replayed (a `jti` seen
  before within its lifetime, in an in-memory window), or whose claims do not match it (different ids,
  attempt or input digest, or an `aud` that is not the topic it arrived on). The handler never runs. The
  task fails as non-retryable with `TASK_ASSERTION_INVALID: <reason>`, so the operator sees an incident
  rather than a silent drop.

The worker reads the keys from `workflow.worker.task-assertions.jwks-uri` (cached, and refreshed on an
unknown `kid`), or from static PEM keys. A verified task's initiator is the one `TaskContext.initiator()`
returns.

The re-signed copy is made at the single point every task leaves through (the downstream publishers,
and the lease of an HTTP or gRPC task, so the expiry counts from the hand-over and a redelivery gets a
fresh one). Sealed sensitive variables are hashed sealed, as the worker receives them.

### Phase 4: a token for the initiator (guarantee 2)

`TaskContext.tokenFor(audience[, scopes])` returns an access token for the initiator, for that audience.
It uses OAuth 2.0 Token Exchange (RFC 8693):

- `grant_type`: `urn:ietf:params:oauth:grant-type:token-exchange`
- `subject_token`: the task's engine-signed assertion
- `subject_token_type`: `urn:ietf:params:oauth:token-type:jwt`
- `audience`, `scope`: as asked
- The worker authenticates with its own client credentials (`workflow.worker.token-exchange.client-id`
  and `client-secret`). The token records that the engine-issued subject is acting through that worker.

The IdP must trust the engine as an issuer of subject tokens: in Keycloak, an identity provider of type
"JSON Web Key Set" pointing at the engine's JWKS, plus token-exchange permission for the worker's client.
The guide documents the setup.

The token is cached in memory per (subject, audience, scopes) until shortly before it expires, and is
never persisted or logged. A task without a `user` initiator is refused with
`TokenUnavailableException(NO_USER_INITIATOR)`, so code cannot silently fall back to its own identity.

**Engine-mediated mode** (`workflow.worker.token-exchange.mode=engine`) is for setups where only the
engine is a client of the IdP. The worker calls the engine instead:
`POST /workflow/api/worker/token-exchange`, with the task's assertion and the audience. The engine checks
the assertion and performs the exchange with its own credentials. The engine refuses audiences outside
`workflow.security.token-exchange.allowed-audiences`.

`HTTP_CALL` gets the same exchanger as an auth type for a connection's profile:

```yaml
workflow.http.auth.payments-obo:
  type: on-behalf-of
  token-uri: https://idp.example/realms/acme/protocol/openid-connect/token
  client-id: eventconductor
  client-secret: ${secret:PAYMENTS_CLIENT_SECRET}
  audience: payments-api
  scope: payments.write
```

The profile is bound to hosts like every other credential (2.28). A process without a `user` initiator
is refused with the non-retryable `HTTP_NO_INITIATOR`.

### Phase 5: events (signed or trusted)

`PUBLISH_EVENT` adds the CloudEvents [`authcontext`](https://github.com/cloudevents/spec/blob/main/cloudevents/extensions/authcontext.md)
extension: `authtype` (`user`, `system`, `service_account`), `authid` (the subject) and `authclaims`
(a JSON object of roles, scopes and allowed claims). A consumer can audit who caused the event.

An inbound event is a claim about identity made by whoever produced it, so it is believed only from
sources the operator trusts: `workflow.events.trusted-authcontext-sources` (CloudEvents `source` values).
From a trusted source, a trigger starts its process with that identity as initiator; from any other, as
`system`. A webhook the gateway verified (HMAC) starts as `service`, subject `webhook:<endpoint>`.

## Trust boundaries

| Boundary | What crosses | Protection |
|---|---|---|
| Caller → engine (REST, MCP, console) | the caller's token or login | verified by the engine itself (resource server), the app's Spring Security chain, or a gateway (`trust-forwarded-token` only behind one); never stored |
| Producer → engine (Kafka upstream/ingress) | commands, optionally the end user's identity | a producer-signed JWS per record (audience, expiry, replay cache, value digest). `enforce` dead-letters what fails, with the reason |
| Engine ↔ its own internal topics | the engine's own traffic | mTLS and broker ACLs: the principal that can write there is the engine |
| Engine → its database | the initiator (identity, roles, scopes, allowed claims) | no secret; still authorization data: allow-list the claims, protect the database |
| Engine → any worker (embedded, Kafka, HTTP, gRPC) | the task, its initiator and a signed, short-lived assertion over both | signature, audience (topic), expiry, replay window and input digest. With `enforce`, a forged or replayed task is refused before the handler runs |
| Worker → IdP → downstream service | the assertion as `subject_token`; a token for that audience back | minted at call time, cached in memory only. The IdP decides which audiences each worker may get |
| Event producer → engine (CloudEvents) | `authcontext` | believed only from a trusted-source binding or with a valid JWS from a registered producer; otherwise ignored (`system`) |
| Engine → event consumers | `authcontext` | informational for consumers |

## Versioning

- Wire records gain optional components (`initiator` on `TaskExecutionRequested`, `RemoteTask`), left off
  the JSON when null, with the previous constructors kept. Mixed versions keep working: an old worker
  ignores the field, an old engine never sends it.
- `initiatingActor` keeps its meaning and value.
- Processes created before this release have no initiator; everything that reads it treats null as
  "unknown", never as `system`.

## Open risks

- No revocation: the initiator is a snapshot (by design, see above).
- The claims allow-list is the operator's: a claim listed is stored on every process.
- Event identities from a trusted-source binding are as trustworthy as the broker ACLs behind it; a
  signed CloudEvent does not have that limit.
- Inbound signing is per topic and off by default. On a topic left `off`, whoever can write to it can
  start processes as anyone, as before. Turning it on is a coordinated change with the producers.
- A user JWT carried in a Kafka message must outlive the queue delay. The grace setting trades how stale
  a token may be against messages refused after a backlog.
- The engine's signing key is a high-value secret. Whoever holds it can forge tasks and impersonate any
  initiator to workers and, through token exchange, to downstream services. Keep it in a secret store and
  rotate it (the JWKS serves the previous key during a rotation).
- Task verification is per worker and off by default. A worker left on `off` or `warn` still runs an
  injected task.
- The engine's replay cache for inbound envelopes is in memory and per engine process too: a record
  copied to a partition another replica reads, or produced again after a restart, verifies again until
  its `exp`. It is one more delivery of a genuinely signed message by someone who can already write to
  the topic; the envelope's ttl and the engine's idempotence bound it. A shared store was left out on
  purpose: it would put a database write in front of every command.
- The replay window is in memory and per worker process. Two replicas of a worker can each accept the
  same task once, which is the same at-least-once delivery the engine already tolerates.
- Generated keys are per replica. Several engine replicas need configured keys, or workers will see
  unknown `kid`s.
