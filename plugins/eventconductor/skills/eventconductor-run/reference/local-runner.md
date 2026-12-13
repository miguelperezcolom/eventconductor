# The local workflow runner (`workflow-runner`, 2.49)

Runs **one** definition in a process of its own and exits when that process ends — like pressing ▶ on a class
with a `main`. Canonical: `doc/src/content/docs/guides/running-a-workflow-locally.md`,
`modules/workflow-runner/DEBUG-PROTOCOL.md`, `guides/ide-plugins.md`.

```bash
java -jar eventconductor-runner-<version>.jar workflows/greeting.ec.yaml --variables '{"name": "Ana"}'
```
```text
▶ workflow 'greeting' from workflows/greeting.ec.yaml
  ✓ start            'Start' (START)  0 ms
  ✓ compose          'Compose the greeting' (TRANSFORM)  3 ms
  ⏸ 'Review the greeting' (USER_TASK) is waiting for a person (form 'review-greeting')
    > approved=true
  ⏩ clock 2026-12-13 10:00:00 → 2026-12-13 10:00:10
  …
■ COMPLETED · business key … · 1.4 s
```

Get the jar from the engine's GitHub release (`eventconductor-runner-<version>.jar`, with a `.sha256`), or build
it: `mvn -pl modules/workflow-runner -am package -DskipTests` → `modules/workflow-runner/target/workflow-runner-*-exec.jar`.
Java 21+. It is the test kit's engine, in memory.

## What each step does in a run

| The process meets | In a local run |
|---|---|
| `HTTP_CALL`, `LLM_CALL`, `AGENT` | called for real through the built-in workers (unless a scenario stubs them, or `--offline`) |
| `USER_TASK` | asked at the console: form id, what it was sent, then the submitted values |
| `ACTION` (your handlers are not loaded) | asked at the console as the task's result — or `:fail CODE` to try the failure path |
| `TIMER`, timeout, retry backoff, deadline | happens at once: the clock jumps (`⏩ clock …`) |
| `WAIT_FOR_MESSAGE` | asked: the message's variables — or `:wait` to let its timeout/deadline pass |
| something nothing in the run will do (an outside event) | the run stops, saying what it waits for (exit 3) |
| `TRANSFORM`, `CHOICE`, `JOIN`, `PROCESS` (sibling `*.ec.yaml` files are imported) | run by the engine |

The HTTP worker keeps its SSRF guard: no absolute URL to `localhost`/private networks; use a connection in
`eventconductor-dev.properties` (the same file the IDE's local engine reads):
```properties
workflow.http.connections.mailbox.base-url=http://localhost:8080/fake
```

## Answers at the console

| Type | Means |
|---|---|
| *(empty)* | complete with no values |
| `{"approved": true}` | a JSON object |
| `approved=true nights=3 note="two words"` | key=value pairs (`true`, `3`, `[1,2]` read as JSON, else text) |
| `:fail CARD_DECLINED` / `:fail CARD_DECLINED final` | fail, retryable / for good |
| `:wait` | (a message) send nothing; let time pass |
| `:abort` | cancel the process and stop (exit 130) |

Pipe answers for a scripted run: `printf 'approved=true\nsentAt=now\n' | java -jar … flow.ec.yaml`. When input ends
(or `--no-input`), anything still needing an answer stops the run with exit 3 — a script never hangs.

## From a run to a test, and back

- `--save-scenario src/test/scenarios/approved.yaml` writes the run as a test-kit scenario (start variables, every
  answer and clock move as `then`, the outcome as `expect`). Run it with `@ScenarioSource("src/test/scenarios")`.
  Calls that went out for real are listed in a comment — stub them (`http:`, `llm:`) before it runs as a test.
- `--scenario file.yaml[#name]` replays a scenario's stubs, variables and `then`, continues at the console, and
  checks its `expect` (exit 1 if it does not hold).

## Options

| Option | |
|---|---|
| `<file>` | the definition (its directory's other `*.ec.yaml` are imported too) |
| `--workflow <id>` · `--definitions <path>` | pick the definition · import more files/dirs (repeatable) |
| `--variables <json>` · `--variables-file <path>` | start variables (JSON object; file JSON or YAML) |
| `--business-key <key>` | default: generated |
| `--scenario <file>[#name]` · `--save-scenario <file>` | see above |
| `--offline` | `HTTP_CALL`/`LLM_CALL`/`AGENT` fail unless stubbed |
| `--no-input` · `--timeout <ISO-8601>` | never ask (exit 3) · wall-clock limit (exit 4) |
| `--config <file>` | Spring properties/YAML, e.g. `eventconductor-dev.properties` (repeatable; missing = skipped) |
| `--set key=value` / `-Dkey=value` | one engine property |
| `--verbose` | every transition and engine log line |
| `--debug <port>` · `--debug-no-wait` | DAP server on `127.0.0.1:<port>` (`0` = free port), waits for the debugger · start at once |

Exit codes: 0 completed (and scenario expectations hold) · 1 ended otherwise or expectation failed · 2 bad
arguments / definition does not import · 3 waits for input it cannot get · 4 timed out · 130 aborted.

## Debugging (DAP)

`--debug <port>` prints `EventConductor debugger listening on 127.0.0.1:<port>`, waits for a client to configure
breakpoints, then runs. The IDE plugins do all of it (*Debug Workflow Locally*); any DAP client works.

- **Breakpoints** on a step: any YAML line of the step's item, or a function breakpoint named with the step id (the
  graph's node dot / F9). Conditions over the process variables (`nights > 7`) and hit counts work.
- Stops **before** the work is sent (task, HTTP call, USER_TASK); **after** for engine steps (START, CHOICE, JOIN,
  END). *Step failures* stops on a failure before its retry or compensation.
- Step over = next step of this process; step into = next step anywhere (child process, forEach iteration); step
  out = back to the parent. Each process is a thread; frames are the steps that led here.
- Scopes: **Variables** (editable — the stopped step sees the change), **Step**, **Sent**, **Output**. Evaluate
  expressions (`guest.name`, `nights * 2`). While the run waits for a console answer, the REPL input *is* the answer.

VS Code `launch.json` (debugger type `eventconductor`):
```json
{
  "type": "eventconductor",
  "request": "launch",
  "name": "Greet Ana",
  "program": "${workspaceFolder}/src/main/resources/workflows/greeting.ec.yaml",
  "variables": { "name": "Ana" },
  "offline": true
}
```
Other keys: `variablesFile`, `scenario`, `timeout`, `config` (default `${workspaceFolder}/eventconductor-dev.properties`),
`args`, `vmArgs`, `java`, `cwd`. Settings `eventconductor.localRunner.version|jar|java`. IntelliJ: run configuration
type *EventConductor Workflow* (saved to `.run/`), *Tools → EventConductor: Configure Local Runner*.

## Not to confuse with

- **Local engine / Run Workflow (test engine)** — the IDE's ▶ Run workflow on the graph starts a whole dev engine
  (`eventconductor-dev-engine-<v>.jar`) or uses a remote test engine, follows the execution on the graph.
- **Try Step** — one step (`POST /workflow/api/try/step`) against sample variables (`<name>.ec.samples.yaml`).
- **`@EventConductorTest`** — the same engine in JUnit, deterministic, for regression tests.

A runner container (`--no-input --timeout PT10M`) can be a Kubernetes `Job`/`CronJob` for a short batch workflow;
it is one in-memory process — anything waiting days for people belongs on an engine.
