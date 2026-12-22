# Chapter 44 (security 4, Secure defaults: secrets, sign-in, and who a process runs for)

Written and run 2026-12-22 with the released local runner v2.55.0 (`eventconductor-runner-2.55.0.jar` from the GitHub
Release). **Re-recorded 2026-12-22 (review) so that every command on screen is exactly the one that ran**, no `show`
overrides: each terminal runs in its own empty `mkdtemp` folder, where the runner is downloaded (`gh release download … && ls`)
and the definition is written with `printf` as ordinary visible steps; stderr is merged with a visible `2>&1`. Off camera,
in the recorder's environment only (also said in the YouTube description, `standIns`): `JAVA_TOOL_OPTIONS` unset (otherwise
the JVM prints "Picked up JAVA_TOOL_OPTIONS") and `LANG`/`LC_ALL=en_US.UTF-8`. Render with
`env -u JAVA_TOOL_OPTIONS ~/IdeaProjects/agent-state/heavy ./render.sh 44 en`; `live.mjs` refuses to record if the variable is set.
The two definition files that used to sit next to this file are gone (the definitions are now written on screen).

Real results: the literal token → "HTTP_CALL step 'send' auth.token must be a ${secret:NAME} reference — never a literal
credential in a definition.", exit 2; the `${secret:PARTNER_TOKEN}` reference → step `send` fails "[non-retryable]
HTTP_FORBIDDEN_AUTH: an inline auth block's ${secret:…} credentials may not be sent to an absolute URL (host 'example.com')
while workflow.http.allowed-hosts is empty: restrict it, or call through a connection".

| Claim | Source |
|---|---|
| API: api key, Spring Security chain, or allow-anonymous; else 401; embedded too (since 2.27) | `doc/…/guides/security-defaults.md` "Nobody anonymous: the engine's REST API" |
| Consoles and MCP: 403 without a chain or allow-anonymous | same page, "the consoles and MCP" |
| Literal credentials fail validation | same page "Definitions cannot pick their own secrets"; `http-calls.md` "No secret literal in a definition"; the run above |
| `${secret:NAME}` only from `workflow.http.secrets` (2.27.0) | same section |
| Credentials bound to hosts (2.28.0); HTTP_FORBIDDEN_AUTH non-retryable | same section; `http-calls.md`; the run above |
| Initiator: identity not token; from a verified credential or system | security-defaults.md "Who a process runs for: the initiator" |
| Every task signed (JWS); worker verification off by default (opt-in, `eventconductor.worker.task-assertions.mode`) | `doc/…/guides/workers.md` "Is this task real?" |
| on-behalf-of = RFC 8693 token exchange, cached in memory, never stored; `ctx.tokenFor` | security-defaults.md "Tokens on behalf of the initiator"; `modules/worker-api/…/TaskContext.java` `tokenFor`; the YAML on screen is `modules/workflow-chaos/campaign/defs/c-obo.ec.yaml` (the chaos campaign's secure cells run it against Keycloak) |
| The four laptop switches, all false; demos set the first two and say so | security-defaults.md "The laptop switches, in one place" |
