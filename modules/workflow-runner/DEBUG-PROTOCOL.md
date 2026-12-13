# Debugging a local run — the protocol

`workflow-runner` debugs a workflow over the **Debug Adapter Protocol** (DAP,
https://microsoft.github.io/debug-adapter-protocol/). The runner *is* the debug adapter: an IDE talks DAP to it
directly (VS Code with a `DebugAdapterServer`, IntelliJ with an `XDebugProcess` that speaks DAP). This file is the
contract between the runner and the IDE plugins.

## Starting a debug run

```
java -jar eventconductor-runner-<v>.jar <file> [run options] --debug <port>
```

- `--debug <port>` — listen for one DAP client on `127.0.0.1:<port>`; `0` picks a free port. Before anything
  else the runner prints **one line on stdout** and flushes it:

  ```
  EventConductor debugger listening on 127.0.0.1:<port>
  ```

  The IDE reads it to know where to connect (with `0`), or simply connects to the port it chose.
- The run does not start until the client has connected and sent `configurationDone` (breakpoints are in place
  before the first step). `--debug-no-wait` starts at once and lets a client attach later.
- The console is unchanged: stdout carries the step trace, stdin the answers to USER_TASKs / tasks / messages.
  An IDE that has the process's console (IntelliJ) needs nothing more. An IDE that does not (VS Code launching it
  in the background) gets every console line as a DAP `output` event (category `stdout`), and while the run waits
  for an answer, an `evaluate` with `context: "repl"` **is** the answer (the same syntax: `key=value`, JSON,
  `:fail CODE`, `:wait`, `:abort`). The runner says so with an `output` event when it starts waiting.
- The client disconnecting ends the run (the process is cancelled) unless `disconnect.terminateDebuggee` is false
  and `--debug-no-wait` was given.
- Exit codes are the run's (see `RunOptions.USAGE`); DAP `exited` carries the same code, then `terminated`.

## Model

| DAP | Workflow |
|---|---|
| thread | a process: the started one (`id` 1) and each child process a PROCESS step starts (2, 3, …); name `<definition> (<businessKey>)` |
| stopped location | a **step as it runs**: its execution leaves `CREATED` (the engine creates every step's execution when the process starts). For work the engine dispatches (tasks, HTTP, USER_TASK …) that is *before* the work is sent — `description` says "is about to run"; for a step the engine does itself (START, CHOICE, JOIN, END …) it is right after — "has run (COMPLETED)". With the `failure` exception filter, also a step that just **failed** (`ERROR`, or `AWAITING_RETRY` before a retry). forEach iterations stop one by one; the container does not |
| stack frames | the stopped step on top, then the steps that led to it in this process, newest first (the predecessors that completed), one frame each; `name` = `'<step name>' (<TYPE>)`, `source.path` = the definition file, `line` = the line of the step's `id` in it (1-based; 0 when unknown) |
| scopes of a frame | **Variables** (the process variables, editable), **Step** (the step: id, type, status, attempt, iteration item/index, its definition as written), **Sent** (what the task was sent — rendered input — when it has been dispatched), **Output** (what it produced, once completed) |

Values are shown as the engine holds them, parsed as JSON when they are JSON (objects and lists expand).

## Requests supported

| Request | Notes |
|---|---|
| `initialize` | capabilities: `supportsConfigurationDoneRequest`, `supportsFunctionBreakpoints`, `supportsConditionalBreakpoints`, `supportsHitConditionalBreakpoints`, `supportsEvaluateForHovers`, `supportsSetVariable`, `supportsTerminateRequest`, `exceptionBreakpointFilters: [{filter:"failure", label:"Step failures", default:false}]` |
| `launch`, `attach` | accepted, no arguments needed (the runner was started with its options). `launch` with `noDebug: true` (VS Code's *Run Without Debugging*) ignores every breakpoint and pause: a plain run that still mirrors the console over DAP |
| `setBreakpoints` | `source.path` = a definition file; each line is mapped to the step whose item contains it (`- id: x` block or `- { id: x, … }` line). Answers `verified: true` with the step's `id` line, or `verified: false` + `message` when the line is in no step. `condition` = a boolean expression over the process variables (the engine's expression language; JSON values read as structure, as a scenario's `when` reads them); `hitCondition` = a number (stop on the n-th time) |
| `setFunctionBreakpoints` | `name` = a **step id** (what the graph editor sets when a node is clicked); `condition` / `hitCondition` as above. Unknown ids: `verified: false` |
| `setExceptionBreakpoints` | filter `failure`: stop when a step fails, before retry / compensation |
| `configurationDone` | starts the run |
| `threads`, `stackTrace`, `scopes`, `variables` | as in the model |
| `setVariable` | on the **Variables** scope: sets a process variable (value parsed as JSON when it reads as JSON, else text) |
| `continue` | run to the next breakpoint |
| `next` | step over: stop at the next step about to run **in the same process** |
| `stepIn` | stop at the next step about to run in any process (enters a child process / forEach iteration) |
| `stepOut` | stop at the next step about to run in the parent process (or run on, from the top process) |
| `pause` | stop at the next step about to run |
| `evaluate` | `context: "repl"` while the run waits for a console answer → that answer. Otherwise: an expression over the stopped process's variables (`${…}` optional), e.g. `nights * 2` or `guest.name`; result shown like a variable |
| `terminate`, `disconnect` | cancel the process and end the run (exit code 130) |

## Events sent

`initialized` (after `initialize`), `stopped` (`reason`: `breakpoint` / `function breakpoint` / `step` / `pause` /
`exception`; `threadId`; `description` names the step; `hitBreakpointIds`), `continued`, `thread` (started /
exited per process), `output` (console mirror, category `stdout`; engine errors `stderr`), `exited`, `terminated`,
and one custom event for graph editors:

```json
{"type": "event", "event": "eventconductor.step",
 "body": {"threadId": 1, "processId": "…", "definitionId": "booking", "stepId": "charge",
          "status": "RUNNING", "stopped": false}}
```

sent on every step transition (`status` is the step execution status; `stopped: true` on the step the run is
stopped at), so an editor can light the current node and colour the passed ones.

## Breakpoints in the graph editor

A node breakpoint is a function breakpoint whose `name` is the step id. The plugins keep a node's breakpoint and
the YAML line breakpoint of its `id` line as the same breakpoint where the IDE allows it.
