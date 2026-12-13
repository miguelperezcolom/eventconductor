---
title: Running a Workflow Locally
description: Run one workflow definition in a process of its own and exit when it ends — like running a class with a main — with real HTTP calls, USER_TASKs answered at the console, timers fast-forwarded and the run written down as a test scenario.
---

Sometimes you do not want an engine at all, only to **run this workflow once and see what it does** — the way you press ▶ on a class with a `main`. The local runner does exactly that: it starts a process of its own, runs one definition to its end and exits, with an exit code a script or a CI job can read.

```bash
java -jar eventconductor-runner-<version>.jar workflows/booking.ec.yaml --variables '{"guest": "Ann", "nights": 3}'
```

```text
▶ workflow 'booking' from workflows/booking.ec.yaml
  ✓ start            'Booking requested' (START)  0 ms
  ✓ check-rooms      'Check availability' (HTTP_CALL)  212 ms  → {"available":true}
  ⏸ 'Approve the booking' (USER_TASK) is waiting for a person (form 'approval')
    it was sent: {guest=Ann, nights=3}
    enter the submitted values — JSON or key=value pairs, empty for none; :fail CODE [final]; :abort
    > approved=true
  ✓ approve          'Approve the booking' (USER_TASK)  4 ms
  ⏩ clock 2026-12-13 10:00:00 → 2026-12-14 10:00:00
  ✓ remind           'Remind the guest' (ACTION)  1 ms

■ COMPLETED · business key booking-3f2… · 1.4 s
  variables:
    approved = true
```

The jar is attached to every release as `eventconductor-runner-<version>.jar` (with its SHA-256). It is the test kit's engine — in memory, nothing to install — driven to the end of one process.

## What happens to each kind of step

| What the process meets | In a local run |
|---|---|
| `HTTP_CALL`, `LLM_CALL` | Called **for real**, through the same built-in workers as in production — unless a scenario stubs them, or `--offline` forbids it |
| `USER_TASK` | Asked at the console: the form's id and what the task was sent, then the submitted values |
| A task whose worker is not in the run (an `ACTION` served by your own service) | Asked at the console as its result — or `:fail CODE` to see the failure path |
| `TIMER`, step timeout, retry backoff, deadline | Happens at once: the engine's clock jumps to it (`⏩ clock …`) |
| `WAIT_FOR_MESSAGE` | Asked at the console — the message's variables, to send it — or `:wait` to let its deadline or timeout pass instead |
| Something nothing in the run will ever do (an event from outside, an operator) | The run stops and says what the process waits for (exit code 3) |

The HTTP worker keeps its rules in a local run: an absolute URL may not target `localhost` or a private network. Reach your own services through a named **connection**, in the same `eventconductor-dev.properties` the IDE's local engine reads:

```properties
workflow.http.connections.rooms.base-url=http://localhost:8085
```

```bash
java -jar eventconductor-runner-<version>.jar workflows/booking.ec.yaml --config eventconductor-dev.properties
```

## Answers at the console

One line per answer:

| You type | It means |
|---|---|
| *(empty)* | Complete with no values |
| `{"approved": true, "note": "ok"}` | A JSON object |
| `approved=true nights=3 note="two words"` | key=value pairs; a value that reads as JSON (`true`, `3`, `[1,2]`) is that value, anything else text |
| `:fail CARD_DECLINED` | Fail the task, retryable — `:fail CARD_DECLINED final` for good |
| `:wait` | (a message) send nothing; let time pass to what falls due |
| `:abort` | Cancel the process and stop |

When the input ends — a pipe drained, `--no-input` — whatever still needs an answer stops the run with exit code 3, so a run in a script never hangs.

## From a run to a test

`--save-scenario` writes the run down as a [test-kit scenario](/guides/testing-workflows/#scenarios-as-data): the start variables, every answer and every clock move as `then` actions, how it ended as `expect`.

```bash
java -jar eventconductor-runner-<version>.jar workflows/booking.ec.yaml --save-scenario src/test/scenarios/booking-approved.yaml
```

Run it in your build with `@ScenarioSource("src/test/scenarios")` and what you tried by hand is a regression test. Calls that went out for real cannot be replayed from what the engine kept of them: the file lists them in a comment, to be stubbed (`http:`, `llm:`) before it runs as a test.

The other way round, `--scenario file.yaml[#name]` runs a scenario — its stubs, start variables and `then` actions — and goes on at the console with whatever is left, then checks its `expect`. That is how you step into a failing scenario and see where it goes.

## Debugging

`--debug <port>` makes the run a debug adapter (the [Debug Adapter Protocol](https://microsoft.github.io/debug-adapter-protocol/)): it prints `EventConductor debugger listening on 127.0.0.1:<port>`, waits for a debugger to connect and set its breakpoints, then runs. The IDE plugins' **Debug** does all of that for you; any DAP client works.

- **Breakpoints** on a step: a line anywhere in the step's item in the YAML, or — from the graph editor — on the node (a function breakpoint named with the step id). Conditions (`nights > 7`, JSON values read as structure) and hit counts work.
- The run **stops as the step runs**: before the work is sent for a task, an HTTP call, a USER_TASK; right after for a step the engine does itself (START, CHOICE, JOIN). *Step failures* stops when a step fails, before its retry or compensation.
- **Step over** goes to the next step of the same process, **step into** to the next step anywhere (a child process, a forEach iteration), **step out** back to the parent process.
- Each process is a thread; its frames are the stopped step and the steps that led to it. The scopes show the process's **Variables** (editable: a change is what the stopped step will see), the **Step**, what it was **Sent**, and its **Output**.
- **Evaluate** an expression over the variables (`guest.name`, `nights * 2`). While the run waits for a console answer, what you type in the debugger's REPL *is* the answer.

The protocol details are in `modules/workflow-runner/DEBUG-PROTOCOL.md`.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | The process completed (and the scenario's expectations, if any, hold) |
| 1 | It ended otherwise — `ERROR`, `COMPENSATED`, `CANCELLED` — or a scenario expectation does not hold |
| 2 | Bad arguments, or a definition that does not import |
| 3 | It waits for an answer the run cannot give (`--no-input`, the input ended, an outside event) |
| 4 | `--timeout` passed |
| 130 | Aborted at the console |

## Options

| Option | |
|---|---|
| `<file>` | The definition to run. Its directory's other `*.ec.yaml` files are imported too, so the `PROCESS` steps it calls resolve |
| `--workflow <id>` | The definition to run, when it is not the file's (or with no file: from `--definitions`) |
| `--definitions <path>` | More files or directories to import (repeatable) |
| `--variables <json>` / `--variables-file <path>` | Start variables (a JSON object; the file may be JSON or YAML) |
| `--business-key <key>` | The process's business key (default: generated) |
| `--scenario <file>[#name]` | Answers, variables and actions from a scenario; its `expect` is checked at the end |
| `--offline` | `HTTP_CALL` / `LLM_CALL` / `AGENT` fail unless stubbed, as in a test |
| `--no-input` | Never ask; stop with exit code 3 instead |
| `--timeout <ISO-8601>` | A wall-clock limit, e.g. `PT2M` |
| `--save-scenario <file>` | Write the run as a scenario |
| `--config <file>` | A Spring properties or YAML file, e.g. `eventconductor-dev.properties` (repeatable; a missing one is skipped) |
| `--set key=value` / `-Dkey=value` | One Spring property for the engine and its workers |
| `--verbose` | Every step transition and engine log line |
| `--debug <port>` | Listen for a debugger (DAP) on `127.0.0.1:<port>`, `0` for a free one; the run starts once it is configured |
| `--debug-no-wait` | With `--debug`: start at once; a debugger may attach later |

## A workflow as a job

Because the runner exits when its process ends, a workflow can be the whole of a batch job: a container whose command is the runner, a definition baked in or mounted, `--no-input` and `--timeout`, run as a Kubernetes `Job` or `CronJob`. The exit code is the job's outcome. Keep in mind what it is — one process, in memory, gone when it exits: for processes that wait days for people or messages, or must survive a restart, deploy them to an engine instead.

```dockerfile
FROM eclipse-temurin:21-jre
COPY eventconductor-runner-<version>.jar /runner.jar
COPY workflows/ /workflows/
ENTRYPOINT ["java", "-jar", "/runner.jar", "--no-input", "--timeout", "PT10M"]
CMD ["/workflows/nightly-sync.ec.yaml"]
```
