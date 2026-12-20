# Chapter 31 (deep dive 14) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| HTTP_CALL calls an endpoint and maps the response into variables, no worker | `reference/step-types.md` HTTP_CALL ¶1; `guides/http-calls.md` |
| Palette: Integrations & messages = HTTP_CALL, SEND_MESSAGE, PUBLISH_EVENT | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts:938 |
| Panel: Method, Connection, Path, Query, Headers, Body, Output rows (variable ← expression) | `renderPlainHttpFields`, eventconductor-workflow-graph.ts; filmed |
| The engine renders the request; the built-in `http-call@1` task (worker-http) sends it: in the app (embedded, `builtin-workers` here) or on topic `http-calls` (kafka mode, served by the orchestrator) | http-calls.md "How it runs"; examples/video-series/pom.xml `builtin-workers` |
| A connection holds base URL and timeouts in configuration | http-calls.md "Connections…"; application.properties `workflow.http.connections.pms.*` |
| Inline auth credential fields accept only `${secret:NAME}`; a literal is refused (import, Maven plugin, try) | http-calls.md "No secret literal"; filmed: try/step 400 "auth.value must be a ${secret:NAME} reference" |
| Since 2.27 `${secret:NAME}` resolves only from `workflow.http.secrets` unless `secrets-from-environment=true` | http-calls.md "Which values a definition can reach"; `SecretResolver`; filmed: `${secret:HOME}` → `HTTP_CONFIG: Secret 'HOME' is not configured…` |
| `output`: variable ← JEXL over `{status, headers, body}` | http-calls.md "Responses…"; filmed (pmsStayId, roomNumber, floor) |
| `retryOn` default `[5xx, io]`; a 4xx is not retried and fails the step at once | http-calls.md; filmed: 503 → retried → COMPLETED (attemptCount 1); 422 → `[non-retryable] HTTP_422`, attemptCount 0 |
| Every retry sends the same `Idempotency-Key` (the step execution id) | http-calls.md "Responses…" last bullet; FakeHotelPms honours it |
| Trying a step over REST executes it through the same handler, credentials shown as `••••`; no process started | `guides/trying-a-step.md`; filmed |

Recording setup: the app runs with `--workflow.timeout-scan-interval-ms=1000` (script.json `appArgs`) so a retry goes
out as its 0.5–2 s backoff ends (the default scan is 10 s). Trying a step is on in the series app for a laptop with no
login (`workflow.try.enabled`, `workflow.try.allow-unidentified`), like the dev-app.

The PMS is a local stand-in (`fakes/FakeHotelPms`): `scripts/http-pms-busy.sh N` makes its next N calls answer 503.

Not shown: named `errors` / `errorWhen`, `awaitReply`, auth profiles, stored credentials, on-behalf-of tokens,
`allowed-hosts` and the SSRF guard (mentioned in the guide, linked).
