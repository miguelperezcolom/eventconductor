# Security context: who a process runs for, and how that reaches workers, HTTP calls and events

Status: accepted (2026-12-17). Delivered in four phases, one pull request each (see the end).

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

Where it comes from:

| Start | Initiator |
|---|---|
| REST, console, MCP, synchronous invocation | the caller resolved at the door; a caller nobody identified (anonymous laptop mode) gives none |
| PROCESS step (sub-process), CONTINUE_AS_NEW, test runs | **inherited** from the parent / previous run, so a child runs for the same person |
| cron schedule | `system` |
| domain event / webhook (phase 4) | `service` for a verified webhook; the event's `authcontext` when its source is trusted; otherwise `system` |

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
workers, and `RemoteTask` carries it to `worker-remote`. Kafka workers and the embedded worker are inside
the engine's trust boundary (the topics are trusted transport, as for every other field of the task).

The process detail, REST (`initiator` on the process view) and MCP show it; the processes list filters by
*started by* (the subject).

### Phase 2: remote HTTP workers get a verifiable assertion

An HTTP worker sits outside the engine's boundary: the task it leases could be read off the queue or
replayed. With `workflow.security.context.worker-tokens.enabled`, the engine signs a short-lived JWT per
dispatch: `iss` = the engine, `aud` = the worker's topic, `sub` = the initiator, its roles, scopes and
allowed claims, `exp` minutes, `jti` = the task execution and attempt. The key is configured
(`workflow.security.context.signing-key`, a PKCS#8 RSA/EC key) or generated at start (dev only: it changes
on restart). The public keys are served at `/workflow/.well-known/jwks.json`.

`worker-remote` verifies it (signature against the JWKS, `iss`, `aud`, `exp`) and exposes the verified
identity as `TaskContext.initiator()`; an unverifiable token is refused, not ignored. Off by default.

### Phase 3: HTTP_CALL on behalf of the initiator

A new auth type, `on-behalf-of`, for a connection's auth profile:

```yaml
workflow.http.auth.payments-obo:
  type: on-behalf-of
  token-uri: https://idp.example/oauth2/token
  client-id: eventconductor
  client-secret: ${PAYMENTS_CLIENT_SECRET}
  audience: payments-api
  scope: payments.write
```

At call time the worker performs an OAuth 2.0 Token Exchange (RFC 8693): `grant_type=…token-exchange`,
`subject_token` = an assertion of the initiator signed by the engine (phase 2's key; the IdP trusts the
engine's JWKS) or, where the IdP supports it, the configured subject-token type; the client authenticates
as the engine (the actor). The result is a token for that audience, for that user, for minutes. It is
cached per (subject, audience) until it expires and **never persisted**. Bound to hosts like every other
credential (2.28). A process without a `user` initiator is refused with the non-retryable
`HTTP_NO_INITIATOR`: a call on behalf of nobody must not silently fall back to the platform's identity.

### Phase 4: events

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
| Caller → engine | the caller's token or login | verified by Spring Security or a gateway (`trust-forwarded-token` only behind one); never stored |
| Engine → its database | the initiator (identity, roles, scopes, allowed claims) | no secret; still authorization data: allow-list the claims, protect the database |
| Engine → Kafka/embedded worker | the initiator on the task | trusted transport (broker ACLs), as for the variables |
| Engine → HTTP worker | the initiator plus a signed, short-lived assertion | signature, audience, expiry; the worker verifies against the JWKS |
| Worker → downstream service | a token-exchange token for that audience | minted at call time, cached in memory only, bound to hosts |
| Engine → event consumers | `authcontext` | informational for consumers; believed by EventConductor triggers only from trusted sources |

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
- Event identities are as trustworthy as the configured sources and the broker ACLs behind them.
- The engine's signing key is a high-value secret: whoever holds it can impersonate any initiator to
  HTTP workers and, through token exchange, to downstream services. Keep it in a secret store and rotate
  it (the JWKS can serve the previous key during a rotation).
