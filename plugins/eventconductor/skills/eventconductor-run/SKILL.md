---
name: eventconductor-run
description: Run and debug EventConductor workflows to see them actually execute — one definition with the local workflow runner and no app (java -jar eventconductor-runner-<v>.jar, eventconductor-dev.properties, answers at the console, --no-input, --save-scenario/--scenario, --debug over DAP; the IDE's Run / Debug Workflow Locally), your own embedded app (spring-boot:run) with a remote worker (worker-remote), a repo testbench, or the distributed docker-compose stack — then drive and inspect a process over REST, MCP or the admin UI. Use when asked to run or debug a workflow, start the engine or a demo, step through a process, reproduce a run end to end, or verify a change against a running process (not just tests). Triggers on workflow-runner, eventconductor-runner, Run Workflow Locally, Debug Workflow Locally, breakpoint on a step, run the app, spring-boot:run, remote worker, docker compose up, verify the workflow runs, 401/403 from the engine.
---

# Running & debugging an EventConductor process

Smallest first: a `workflow-test` test pins behaviour down (`eventconductor` skill, `reference/testing.md`); the
**local runner** runs one definition like a `main` (no app, real HTTP calls, you answer at the console, timers
skip); the **app** gives the real transport, your handlers, persistence, UI.

## A. One workflow, no app — the local runner (2.49)

```bash
java -jar eventconductor-runner-2.57.0.jar src/main/resources/workflows/greeting.ec.yaml \
     --variables '{"name": "Ana"}' --config eventconductor-dev.properties
```
- The jar is a release asset (`eventconductor-runner-<version>.jar` + `.sha256` on the GitHub release; built from
  `modules/workflow-runner`). It is the test kit's engine in memory, driven to the end of one process; exit code
  0 completed · 1 ended otherwise (ERROR/COMPENSATED/CANCELLED) · 2 invalid · 3 waits for input it cannot get · 4 timeout.
- `HTTP_CALL`/`LLM_CALL` go out **for real** (`--offline` = stub-or-fail); reach local services through a named
  connection in `eventconductor-dev.properties` (`workflow.http.connections.<name>.base-url=…`) — an absolute
  `localhost` URL is refused.
- `USER_TASK`s, ACTION tasks (your handlers are **not** in the run) and awaited messages are **asked at the
  console**: `approved=true`, `{"json": 1}`, empty = no values, `:fail CODE [final]`, `:wait`, `:abort`.
- TIMERs, timeouts, retry backoffs, deadlines happen at once (`⏩ clock …`).
- `--no-input` (CI: never ask, exit 3), `--timeout PT2M`, `--save-scenario src/test/scenarios/x.yaml` (the run as a
  test-kit scenario), `--scenario file.yaml[#name]` (replay answers, then the console; checks `expect`).
- `--debug <port>`: a DAP debug adapter — breakpoints on steps, step over/into/out, editable variables.

Details, every option and the debugger: [local-runner.md](reference/local-runner.md).

**In the IDE** (VS Code / IntelliJ plugin 2.49): right-click an `*.ec.yaml` (or the ▶ / CodeLens on its first line,
or the graph's toolbar) → **Run Workflow Locally** / **Debug Workflow Locally**. Breakpoints: a YAML line inside a
step, or the dot left of a graph node (F9); *Step failures* stops before a retry/compensation. Answers are typed in
the Debug Console (VS Code) / Run console (IntelliJ). It reads `eventconductor-dev.properties` and downloads the
runner jar once. In the graph, an ACTION's `</>` badge goes to — or creates — its `TaskHandler`
(*Go to / Create Step Implementation…*).

## B. Your embedded app

```bash
mvn spring-boot:run                       # app from the eventconductor-scaffold skill; port 8080
curl 'localhost:8080/greet?name=Ana'      # your own controller starts the process
```
Debug it like any Spring app: ▶/Debug the `main`, a breakpoint in `TaskHandler.handle` stops inside the process.
- Engine REST API: `workflow.message-api.allow-anonymous=true` (local only) or `workflow.message-api.api-key=dev-key`
  + header `X-Api-Key: dev-key`; otherwise 401 on `/workflow/api/**`, 403 on `/_workflow` and MCP.
- Admin UI `/_workflow` needs `workflow.persistence=jpa` + `spring-boot-starter-data-jpa` + `@EnableWorkflowUi`.
- Retries/TIMERs fire on a 10 s scan (`workflow.timeout-scan-interval-ms`; set `1000` for demos).

```bash
E=http://localhost:8080/workflow/api
curl -s -X POST "$E/processes" -H 'X-Api-Key: dev-key' -H 'Content-Type: application/json' \
     -d '{"definitionId":"greeting","businessKey":"greet-1","variables":{"name":"Ana"}}'
curl -s "$E/processes/by-key?businessKey=greet-1" -H 'X-Api-Key: dev-key'
curl -s "$E/processes/<id>/steps" -H 'X-Api-Key: dev-key'          # step execution ids, statuses
curl -s "$E/processes/<id>/logs"  -H 'X-Api-Key: dev-key'
curl -s -X POST "$E/processes/<id>/steps/<stepExecutionId>/complete" -H 'X-Api-Key: dev-key' \
     -H 'Content-Type: application/json' -d '{"variables":{"approved":"true"},"reason":"approved"}'   # a USER_TASK by hand
curl -s -X POST "$E/messages" -H 'X-Api-Key: dev-key' -H 'Content-Type: application/json' \
     -d '{"messageName":"payment-confirmed","correlationKey":"greet-1","variables":{"paid":"true"}}'   # 202
```
Domain event (triggers / `onEvent`): `POST $E/events/<destination>` with a structured CloudEvent.

## C. A remote worker next to it (`worker-remote`, 2.49)

The same `TaskHandler`s in another process (module layout: `eventconductor-scaffold`, `reference/multi-module.md`):
```bash
mvn -pl app spring-boot:run -Dspring-boot.run.profiles=remote   # workflow.workers.http.{enabled,topics,api-keys.*}
mvn -pl worker spring-boot:run                                  # eventconductor.worker.remote.{url,api-key,topics}
```
The worker logs `EventConductor remote worker serves [send@1, …] on topics [greetings]`; handler output appears in
its console. Stop it: tasks wait queued (`PENDING`) and resume when it is back (lease expiry → redelivery, at least
once). Two workers compete for tasks. The worker API is `/workflow/api/workers` on the engine (needs a worker key).

## D. Repo testbenches and the distributed stack

`testbench/` (separate reactor on the `modules/` SNAPSHOTs: `mvn -q -pl modules/workflow-engine -am install
-DskipTests -Djacoco.skip=true` first): `workflow-embedded-headless` (memory), `workflow-embedded-db-headless`
(H2). Full console: `cd apps/orchestrator-standalone-app && WORKFLOW_MODE=embedded WORKFLOW_PERSISTENCE=memory
SECURITY_PASSWORD=changeme mvn spring-boot:run` (login admin/changeme).

```bash
SECURITY_PASSWORD=changeme docker compose -f apps/docker-compose.yml up -d
```
| Service | Port | Notes |
|---|---|---|
| postgres-db | 5432 | db `workflow` / `workflow` / `secret` |
| redpanda (Kafka) | 9092 (host), 19092 (network) | console 8888 |
| orchestrator | 8105 | kafka + jpa; Basic `admin:$SECURITY_PASSWORD`; serves `HTTP_CALL`/`LLM_CALL`/`PUBLISH_EVENT` itself |
| forms | 8106 | forms engine + task inbox |
| worker | 8107 | test worker (`TEST_CONFIG` scenarios; UI `/_worker`) |
| webhook-gateway | 8109 | webhooks → CloudEvents |

Load definitions with `WORKFLOW_DEFINITIONS_DIRS` (mounted dir), git import, `PUT /workflow/api/definitions/{id}`
(`workflow.deployment.enabled`), or the IDE's *Deploy to Engine*.

## MCP

Tools `listProcesses`, `getProcessDetails`, `sendMessage`, `listIncidents`, `retryIncident`,
`createBatchOperation`, `updateProcess`… (no start tool: REST, a trigger or `updateWithStart`). Needs Spring
Security or `allow-anonymous`. Claude Desktop: `doc/src/content/docs/guides/mcp-claude-desktop.md`.

## What to check when it "doesn't run"

- **401 / 403** → secure defaults (B).
- **ACTION stuck `PENDING`** → no handler for that step id / `task:` id (`No task handler registered for step 'x'`),
  handlers not imported into the context, or its topic routed to HTTP workers with none running.
- **USER_TASK stuck `PENDING`** → expected until completed (inbox, REST complete, `completeUserTask`, console answer).
- **Runner exit 3** → it needed an answer (`--no-input`, input ended) or waits for an outside event.
- **Process never completes** → an AND-JOIN waiting on a branch not taken (use XOR after a CHOICE), or a message nobody
  sends (messages are not buffered unless the wait declares `buffer`).
- **HTTP_CALL `HTTP_FORBIDDEN_HOST`/`_AUTH`** → absolute URL to a private host, or host binding (`eventconductor`
  skill, `reference/security.md`); use a named connection.
- States: process `COMPLETED`, `COMPENSATED`, `ERROR`, `CANCELLED`; steps `CREATED → PENDING → RUNNING → COMPLETED`,
  `AWAITING_RETRY` between attempts.
