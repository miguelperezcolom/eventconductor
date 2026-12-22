---
title: Secure development lifecycle
description: "How EventConductor is built with security in mind: requirements, threat model (STRIDE), implementation rules, verification in CI, the release checklist and how vulnerabilities are handled."
---

This page describes how security is handled in each phase of EventConductor's development: what is
required of a change, which threats the design accounts for, what CI checks on every pull request, what a
release must pass, and how a reported vulnerability is handled. It is a working document. A pull request
that changes a threat or a mitigation updates it in the same pull request.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/gU8XWf0GiBM" title="EventConductor 24 · How EventConductor is built securely" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 24 (2:41) · English, with English and Spanish subtitles</p>
</div>

The operator's side (what the engine refuses by default and the switches that open it) is in
[Secure by default](/guides/security-defaults/). How to report a vulnerability is in
[`SECURITY.md`](https://github.com/miguelperezcolom/eventconductor/blob/main/SECURITY.md).

## 1. Requirements

A feature is not finished until it answers these:

- **Who may do this?** Every new endpoint, MCP tool, console page or task action names its caller. It goes
  through the same gates as its siblings: the engine API access rule (`EngineApiAccess`), the console and MCP
  rule (`ConsoleAccessInterceptor`), flow authorization (`workflow.security.flow-authorization.enabled`) and
  namespace isolation (`workflow.security.namespaces.enabled`). An endpoint that skips them is a bug.
- **What is untrusted?** Definitions, forms, rules, business keys, variables, submitted values, webhook bodies
  and anything an LLM returns are untrusted input ([`SECURITY.md`](https://github.com/miguelperezcolom/eventconductor/blob/main/SECURITY.md), "What is tested").
- **Which secrets does it touch?** Secrets belong to the operator: `workflow.http.secrets.*`,
  `workflow.http.auth.*`, `workflow.llm.connections.*` and stored credentials. A definition never carries a
  literal credential, and validation refuses one.
- **Is it closed by default?** Anything that opens access ships with a default of `false` and is listed in
  the table of laptop switches in [Secure by default](/guides/security-defaults/).

## 2. Design: threat model

The threat model uses STRIDE: **S**poofing, **T**ampering, **R**epudiation, **I**nformation disclosure,
**D**enial of service, **E**levation of privilege. Each row names the mitigation that exists today. "Open"
marks a risk that is not mitigated in the engine and is left to the deployment, or is still to be done.

### Trust boundaries

```text
 callers (apps, gateways, scripts) ──REST /workflow/api──┐
 people (browser) ──── admin console, forms, task inbox ─┤
 AI clients ─────────── MCP endpoints ───────────────────┤      ┌──────────────┐
 third parties ──────── webhooks (git import, gateway) ──┼────▶ │   engine     │──▶ database (state, outbox,
 workers ── embedded (in process) / Kafka / HTTP+gRPC ───┘      │ orchestrator │    credentials, audit)
                                                                └──────┬───────┘
                                       HTTP_CALL / LLM_CALL / AGENT ───┘──▶ external services, LLM providers
```

### Engine and REST API

| | Threat | Mitigation | Open |
|---|---|---|---|
| S | An anonymous caller starts or operates processes | 401 unless `workflow.message-api.api-key`, a Spring Security chain, or `allow-anonymous` (laptop only); embedded mode too since 2.27 | One shared api key has no per-caller identity: use Spring Security or a gateway for that |
| S | A forged bearer token claims roles | Forwarded tokens are read only with `workflow.security.trust-forwarded-token=true`; an identity the application authenticated wins | The engine never verifies a JWT itself: the gateway must |
| T | A definition with injected expressions | JEXL under `JexlPermissions.RESTRICTED`, no loops, assignment or instantiation, lambdas only as arguments of the function library, no interpolated strings, length and nesting ceilings (TESTING.md §8) | — |
| D | An expression — in a definition, or the `filter` of a trigger created over the API — that is short and loop-free but runs for minutes or takes the heap (nested `map` over ranges, `sum(1..2000000000)`, `'x'.repeat(…)`, a backtracking `matches`) | A per-evaluation work budget (steps, text produced, CPU time: [what one expression may cost](/guides/transforming-data/#what-one-expression-may-cost)); string, list, map and number methods limited to an allowlist, the regex ones on the linear-time engine; the evaluation fails closed | The budget bounds one evaluation, not how many a definition asks for: a definition with thousands of expressions still costs thousands of budgets |
| T | A variable interpolated into the `path` or `url` of an `HTTP_CALL` (a connector operation, a polling trigger) redirects the request — `../admin?x=` — under the connection's credential | Interpolated values are percent-encoded as one path segment; `.` and `..` are refused; the worker refuses a path that leaves the connection's base URL ([HTTP calls](/guides/http-calls/#values-in-the-path-and-the-url)) | An expression that calls `urlEncode` itself, and the expression an absolute `url` begins with, are used as written: they are the author's |
| T | SQL injection through keys and variables | Values are bound parameters, adversarial tests (TESTING.md §4, §8) | — |
| R | An operator denies a manual operation (set variables, complete a step, rerun, retry, migrate) | `OperatorAudit` writes who, when, what changed and the mandatory reason into the process log; reveals of sensitive values are audited | Audit rows live in the same database an admin can edit |
| I | Sensitive variables leak through storage, Kafka, logs or the UI | `sensitiveVariables` sealed with AES-256-GCM end to end, masked in the console, REST and MCP, scrubbed from logs; reveal needs a role and a reason | Variables not declared sensitive are stored in clear |
| I | A process or task of another team is visible | Namespace isolation (`namespace:<name>` roles or scopes), flow authorization on start and on tasks; both decided by one component (`ProcessAccess`) that every door asks — processes, synchronous invocations, updates, schedules, triggers, incidents, batches, analytics, on writes and on reads | Both are opt-in. Process *listings* are narrowed by namespace, not by `requiredRoles` |
| E | A caller completes a wait, or cancels the run holding a business key, in a process it may not operate | Under isolation a message is delivered only to waits in a namespace its sender is granted; a start is authorized before `terminateRunning` touches the holder; a creation record's `parentStepExecutionId` exempts from `requiredRoles` only when it is the PROCESS step of a live parent | A message is not judged against `requiredRoles`; with isolation off anyone who may post a message completes any wait; events published to a destination are not judged per namespace |
| D | Oversized or deeply nested bodies exhaust memory | `InputLimits`, `workflow.rest.max-body-bytes`, PROCESS nesting cap | No request rate limiting in the engine: put it at the gateway. Without a Spring Security filter chain, the API's own door (`X-Api-Key`, a verified token) is checked by the controller, after the body is parsed: an unauthenticated request can make the engine parse up to `workflow.rest.max-body-bytes` (16 MiB) before its 401. Lower that limit, or put a gateway or Spring Security in front, on an engine reachable from an untrusted network |
| E | A definition reaches a secret or host it should not | `${secret:}` only from `workflow.http.secrets`; credentials bound to hosts (2.28); internal addresses refused for absolute URLs (`HTTP_FORBIDDEN_HOST`) | Whoever may deploy definitions may still call any public host without credentials |

### Workers

| | Threat | Mitigation | Open |
|---|---|---|---|
| S | A rogue HTTP worker takes tasks | Per-worker keys in `workflow.workers.http.api-keys`, valid for the worker API only, limited to `workflow.workers.http.topics` | A worker key can take any task of its topics |
| I | Task payloads on the wire | gRPC TLS (`workflow.workers.grpc.tls.*`); HTTP behind TLS at the ingress; sensitive values stay sealed in the queue | Plain gRPC unless TLS is configured |
| T/S | Forged task results on Kafka | Broker authentication and ACLs (Spring Kafka properties) | The engine trusts its topics: Kafka ACLs are the operator's job |
| E | Embedded handlers run with the engine's privileges | By design: an embedded worker is application code | — |

### Admin console, forms and task inbox

| | Threat | Mitigation | Open |
|---|---|---|---|
| S | Anonymous access to the consoles | 403 without a Spring Security chain or `allow-anonymous`; `workflow.ui.enabled=false` removes them | — |
| T/I | Clickjacking, MIME sniffing, script injection amplified by missing browser headers | `SecurityHeadersFilter` (module `shared`, `workflow.security.headers.*`) sends a `Content-Security-Policy` without inline or `eval`'d scripts (script origins: `'self'` plus the `https://` modules of `forms.web-components`), `frame-ancestors 'self'`, `X-Frame-Options`, `X-Content-Type-Options`, `Referrer-Policy`, `Permissions-Policy`, `Cross-Origin-Opener-Policy` and `Cross-Origin-Resource-Policy`, with or without Spring Security; the ZAP baseline fails if one goes missing | Inline styles are still allowed (the UI components need them). No `Cross-Origin-Embedder-Policy` (it would block forms' `https:` images) |
| T | Stored XSS through values or form definitions | Values stored as sent and rendered inert; journeys tested in a real Chromium (TESTING.md §8d) | Any new renderer (markdown, HTML, web components) must keep that property, with its own browser test |
| T | A form submission overwrites variables it should not | Forms accept only declared fields, enforce `required`, each field's `dataType` and `options` on the server, and drop `output: true` fields (2.52) | — |
| E | Process data names who a task is for, or which form or rule it runs (`__task`, `formId`, `ruleId`, `__escalations`) | Names starting with `__` are reserved: dropped from everything a process is given, refused to operators; the engine's value is the one every consumer reads | — |
| E | Someone claims or completes a task of a form they may not see | `requiredScopes`/`requiredRoles` on forms, checked on claim and complete, not only in listings; the task page, Form Executions and the MCP tools show a task only to who may see it | — |

### MCP

| | Threat | Mitigation | Open |
|---|---|---|---|
| S | An anonymous MCP client | Same rule as the consoles; MCP is opt-in (dependency plus a `ToolCallbackProvider`) | — |
| I | Tools leak data across namespaces or sensitive values | Tools that read or command a process go through the same authorized operations as REST, for the caller of the MCP session: namespace isolation, flow authorization and masking | — |
| E | Prompt injection through process data drives an AI client to call destructive tools | The engine authorizes every tool call as the caller | The client's tool-approval policy decides what runs: keep destructive tools behind approval |

### Connectors, credentials, HTTP, LLM and agents

| | Threat | Mitigation | Open |
|---|---|---|---|
| I | Stored credentials read from the database | AES-256-GCM per credential under a data key wrapped by the master key, name bound to the ciphertext, rotation | The master key sits in the engine's configuration: use a secret store |
| E | SSRF through HTTP_CALL | Internal addresses refused for absolute URLs; `workflow.http.allowed-hosts`; credentials bound to hosts | DNS rebinding after the check is not covered |
| I | Sensitive variables sent to an LLM | LLM_CALL and AGENT steps that read sensitive variables are refused at load unless `allowSensitiveVariables: true` | — |
| T | An LLM output steers the flow | Outputs are data: they reach guards only through mappings the definition declares | A definition that routes on raw LLM output trusts that output |

### Webhooks

| | Threat | Mitigation | Open |
|---|---|---|---|
| S | Forged git-import webhooks replace definitions | 401 without `*.git-import.webhook-secret`, a Spring Security chain or `allow-anonymous` (2.28); per-provider signature check | — |
| S | Forged gateway deliveries start processes | HMAC check, required for GitHub and for `generic` endpoints that have a `secret`; `workflow.webhooks.max-body-bytes` | A `generic` endpoint without a `secret` accepts anything |
| R | A delivery processed twice | Idempotent triggers: the same source and id start at most one process per trigger | — |
| S | A captured signed delivery replayed under another id, subject or event name | The id of a signed delivery is the digest of what was signed, so a replay is the same event; `subject-pointer` takes the subject from the body; `timestamp-header` signs the time of sending and refuses a stale delivery (generic) | GitHub signs neither a time nor `X-GitHub-Event`: a capture is new again once its receipt is purged (`workflow.events.receipts.retention`), and can be relabelled as another event once per trigger. A generic endpoint without `timestamp-header` has the first limit too |

### Security context (who a process runs for)

Design: [`design/security-context.md`](https://github.com/miguelperezcolom/eventconductor/blob/main/design/security-context.md).
The engine never stores, queues or forwards a caller's token. It keeps the caller's *identity* (the
initiator: subject, roles, scopes and the claims `workflow.security.context.claims` allows) and hands
that to workers, HTTP calls and events. Workers get two guarantees: they can verify that a task is legitimate, and they can get a token for the
initiator. The engine also verifies every inbound command,
whatever the channel. The initiator comes only from a verified credential or is the system identity. It
lands in five steps after 2.52: initiator and workers; inbound authenticity (engine-verified JWTs,
producer-signed Kafka records); signed task assertions every worker can verify; tokens for the initiator
from worker code and `HTTP_CALL`; signed or trusted event `authcontext`; the CHANGELOG says which part a release carries.

| | Threat | Mitigation | Open |
|---|---|---|---|
| I | A user's bearer token leaks from the database, the outbox, Kafka or a worker queue | Tokens are never persisted or queued: only the initiator snapshot is, with claims opt-in one by one | The initiator is authorization data: protect the database like the rest of the state |
| S/T | A forged or replayed task reaches a worker (anyone with write access to the tasks topic, or a network attacker) | Every task carries a JWS the engine signs over its ids, initiator, input digest and expiry (JWKS at `/workflow/.well-known/jwks.json`). Workers verify it on every transport. In `enforce` mode they refuse unsigned, expired, replayed or mismatched tasks (`TASK_ASSERTION_INVALID`, non-retryable) | Verification is per worker and off by default. Whoever holds the signing key can forge tasks: keep it in a secret store and rotate it |
| E | Worker code calls another service with its own broad credentials instead of the user's | `TaskContext.tokenFor(audience)`: an RFC 8693 token exchange with the engine's assertion as subject token, cached in memory only, refused without a user initiator. An engine-mediated mode exists for setups where only the engine is an IdP client | The IdP must trust the engine as an issuer: its token-exchange policy is the real boundary |
| E | An `HTTP_CALL` runs with the platform's credentials where the user's own authority was meant | `auth: on-behalf-of` exchanges an engine assertion for a token for that audience and user (RFC 8693), cached in memory only, bound to hosts; refused (`HTTP_NO_INITIATOR`) for a process with no user initiator | The IdP's token-exchange policy decides which audiences the engine may obtain |
| S | A forged bearer token at REST, MCP or the console | The engine can verify JWTs itself (issuer, JWKS, audience, clock skew) instead of trusting a gateway; an unverifiable token is a 401. A token naming an unknown key id makes the engine re-read the issuer's JWKS at most once every 10 s, so made-up key ids cannot turn the engine into a stream of requests to the identity provider | `trust-forwarded-token` remains for gateway setups and verifies nothing itself |
| S | Anyone with write access to `upstream` starts processes, or sends messages, signals or task reports, as anyone | A producer-signed JWS per record (registered producer keys, audience, expiry, replay cache, value digest), optionally carrying a verified user token. Per-topic `off`, `warn` or `enforce`; enforce dead-letters what fails, with the reason | Off by default per topic. The replay cache is the memory of one engine process: a captured record verifies again on another replica or after a restart while its `exp` holds (bounded by `workflow.security.signing.ttl` and the engine's idempotence; see [Security defaults](/guides/security-defaults/#kafka-producer-signed-messages)). Engine-internal topics rely on mTLS and ACLs (documented matrix), not signing |
| S | A produced event claims an identity it does not have and starts a process as that user | `authcontext` is believed only from a trusted-source binding or with a valid JWS from a registered producer; otherwise the process runs as `system` | A trusted-source binding is as good as the broker ACLs behind it |
| S | A payload field claims an initiator | The initiator comes only from a verified credential (token, login, signed envelope, HMAC-checked webhook) or is the system identity | On a channel not yet enforcing, its ACLs are the boundary |
| R | Nobody can tell who started a process or completed a step | Initiator on the process (REST, MCP, console, "started by" filter); the person who completed a human task on its step; operators in `OperatorAudit` | — |
| E | A process keeps acting with authority its initiator has since lost | By design the initiator is a snapshot: a step that must re-check authority is a human task with `requiredRoles` | No revocation mid-flight |

### Supply chain

| | Threat | Mitigation | Open |
|---|---|---|---|
| T | A compromised dependency | Dependabot version and security updates; dependency review on pull requests; CodeQL; Trivy on images | — |
| T | A tampered image or jar | Published only by the release workflow, after a Trivy gate; images signed with cosign (keyless), SLSA build provenance for images and jars, CycloneDX SBOMs attached to each release ([Verifying a release](/guides/verifying-releases/)) | Signatures exist from the release after 2.52.0 |
| T | A compromised GitHub Action | Actions pinned by commit SHA; OpenSSF Scorecard | — |

## 3. Implementation

- Secrets never go into the repository: secret scanning with push protection is on. The one committed
  keystore (`demo/api-gw`) is a documented throwaway.
- New configuration that opens access defaults to closed, logs at startup which rule applies, and is added to
  the table of laptop switches.
- Everything a definition or a caller sends is validated as written. A misspelled key fails validation
  instead of being ignored.
- Sensitive values never reach a log line, an exception message or an MCP answer unmasked.
- GitHub Actions are pinned by SHA. `pull_request_target` never checks out or runs pull request code.

### Security review checklist

A pull request that touches authentication or authorization, sensitive data or encryption, credentials or
connectors, webhooks, MCP tools, a renderer of user content, or a workflow under `.github/` ticks the box in
the pull request template and answers:

1. Which caller reaches the new code, and which gate stops one who should not?
2. Is it closed by default? Is the switch that opens it in the table of laptop switches?
3. Does any untrusted value reach an expression, a query, a URL, a file path, a shell or HTML unescaped?
4. Can a sensitive value or a credential reach a log, an error, a response or an LLM?
5. Is there a test that fails without the mitigation (an adversarial case in TESTING.md §8 for a new door)?
6. Did this page's threat model change? If so, it is updated in this pull request.

## 4. Verification

On every pull request:

| Check | What it catches |
|---|---|
| Build and test, distributed suite, browser suite | Functional and adversarial tests, including stored-XSS journeys in Chromium (TESTING.md §8) |
| CodeQL (Java/Kotlin, JavaScript/TypeScript) | Injection, unsafe deserialization, path traversal and similar patterns |
| Dependency review | New dependencies with a known high or critical vulnerability, or a licence outside the allow-list |
| Trivy IaC and secret scan | Misconfigured Helm, Kubernetes and Docker files; committed secrets |
| Helm chart lint | Broken charts |

On a schedule:

| Check | What it catches |
|---|---|
| OpenSSF Scorecard (weekly) | Repository hygiene: branch protection, pinned actions, token permissions |
| OWASP ZAP baseline (weekly) | Missing security headers, cookie flags and information leaks on the running series app (passive; accepted findings with their reasons in `.zap/rules.tsv`) |
| CodeQL (weekly) | New queries against unchanged code |
| Dependabot | New advisories against existing dependencies |

## 5. Release

Releases are cut by publishing a `vX.Y.Z` GitHub Release, which runs *Build and publish*. Before publishing it:

- [ ] All required checks on `main` are green, and there are no open CodeQL or Dependabot alerts of high or
      critical severity without a written decision.
- [ ] Trivy run locally on the application jars reports no HIGH/CRITICAL findings.
- [ ] The CHANGELOG states security-relevant changes, and any change to a default is marked as breaking.
- [ ] This page's threat model matches the release.

The workflow then publishes to Maven Central, scans the Docker images with Trivy before pushing any of them,
and pushes them. It then attaches the CycloneDX SBOMs to the release, signs the images with cosign and records
SLSA build provenance for the images and jars. A separate job does the image part, so a failure there can be
re-run without publishing again. How to check all of it: [Verifying a release](/guides/verifying-releases/).
After publishing, check that the *supply-chain* job is green and that the SBOMs are attached to the release.

## 6. Response

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/TSou3pQtA0E" title="EventConductor 25 · Reporting a vulnerability, and how advisories work" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 25 (1:49) · English, with English and Spanish subtitles</p>
</div>

- Reports arrive through GitHub private vulnerability reporting (see `SECURITY.md`). They are acknowledged
  within 72 hours.
- Severity is assessed with CVSS. Target time to a fixed release: **critical 7 days, high 30 days, medium 90
  days**, low at the next convenient release.
- The fix is developed in a private advisory fork, released, then the advisory is published with a CVE when
  one applies, crediting the reporter unless they decline.
- Every fixed vulnerability adds a regression test and, where it changes, an update to this page.

## 7. Practice map (NIST SSDF)

How the practices above line up with the [NIST Secure Software Development Framework (SP 800-218)](https://csrc.nist.gov/pubs/sp/800/218/final),
with an honest status for each. **Done** is in place and enforced or routinely followed. **Partial** exists but
has a known gap. **Planned** is not there yet. The maintainers' working plan behind this table is
[`design/secure-development-lifecycle.md`](https://github.com/miguelperezcolom/eventconductor/blob/main/design/secure-development-lifecycle.md).
It is a companion to the plan shared with Mateu and Modux, which adds the OWASP SAMM view and the acceptance criteria of each item.

| SSDF practice | What EventConductor does | Status |
|---|---|---|
| **PO.1** Security requirements | §1 above: every feature names its caller, its untrusted input and its secrets, and is closed by default | Done |
| **PO.2** Roles and training | One maintainer reviews and releases; AI agents work under written security rules in `AGENTS.md` | Partial: roles are not yet written down |
| **PO.3** Toolchains | CodeQL, Trivy (configuration, secrets, images), dependency review, Dependabot, Scorecard, ZAP baseline, chaos harness | Done. A second analyser (Semgrep, SpotBugs + FindSecBugs) is planned |
| **PO.4** Criteria for checks | Required checks on `main` include CodeQL and Trivy; release checklist (§5); a release is refused unless the latest nightly chaos run passed | Done |
| **PO.5** Secure environments | Actions pinned by SHA; read-only default token; self-hosted runner only for the repository's own events, never for publishing; fork pull requests need approval | Partial: three publishing workflows still rely on the default token permissions instead of declaring their own |
| **PS.1** Protect the code | Branch protection with required checks; secret scanning with push protection | Partial: one maintainer, so no second reviewer |
| **PS.2** Release integrity | cosign image signatures, SLSA build provenance for jars and images, GPG on Maven Central | Done. `SHA256SUMS` on releases is planned |
| **PS.3** Archive and SBOM | CycloneDX SBOMs (Maven and per image) on every release | Done. SBOMs for the IDE plugins are planned |
| **PW.1** Threat modelling | The STRIDE model in §2 with trust boundaries; design notes such as the security context | Done. A STRIDE section for each new feature's design note is being introduced |
| **PW.2** Design review | The security review checklist (§3) in the pull request template | Done |
| **PW.4** Dependencies | Dependabot; dependency review with a licence allow-list | Partial: a written record of advisories we cannot fix by upgrading is planned |
| **PW.5** Secure coding | The rules in §3: one gate per decision, validation as written, no secrets in definitions | Partial: a written coding standard is planned |
| **PW.6** Build configuration | Builds only by the release workflow | Planned: compiler and bug-pattern gates (Error Prone, SpotBugs) |
| **PW.7** Code review and analysis | CodeQL (required) on every pull request; review against the checklist | Partial: the backlog of open findings is being cleared |
| **PW.8** Testing | The adversarial suite (`TESTING.md §8`) and stored-XSS browser journeys in CI; chaos campaign; ZAP baseline | Partial: fuzzing of definition loading and the expression sandbox, and an active API scan, are planned |
| **PW.9** Secure defaults | [Secure by default](/guides/security-defaults/): nobody anonymous, verified tokens, secrets only from configuration | Done |
| **RV.1** Find vulnerabilities | Private vulnerability reporting; Dependabot; CodeQL; bug-hunting rounds | Done |
| **RV.2** Fix and disclose | Targets in §6; private fixes, then advisories ([Security](/guides/security/#how-a-vulnerability-is-handled)) | Done. CVE IDs for the December 2026 advisories are pending at GitHub |
| **RV.3** Root causes | A regression test per fix, often an adversarial case; a search for the same class of bug | Partial: the variant search is not yet recorded per fix |
