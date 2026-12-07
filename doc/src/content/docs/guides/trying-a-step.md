---
title: Trying a Step
description: Render or execute one step of the definition you are editing against sample variables — from a ▶ in VS Code or IntelliJ, or POST /workflow/api/try/step — without starting a process.
---

Editing an integration is a tight loop: change the request, run it alone against sample data, look at what came back. **Trying a step** gives you that loop for a definition still open in your editor: a ▶ on the step in VS Code or IntelliJ, a sample from a file next to the definition, and the step rendered — or really executed — on a development engine. No process is started, nothing goes to the outbox, nothing is retried or compensated, and the definition does not have to be imported.

## What you can try

| Step | `render` shows | `execute` |
|---|---|---|
| `HTTP_CALL` | The request: method, URL or connection + path, query, headers, body, `output` — credentials named, never shown | Calls it through the HTTP worker: response (status, headers, body), the mapped `output` variables, duration |
| `LLM_CALL` | The rendered system prompt and prompt, model, schema | Calls the model: the answer, the mapped variables (and `__usage`), duration |
| `TRANSFORM` | What `set` would write and `unset` remove | The same — computing it is executing it |
| `RULE` | The rule id and the inputs it is evaluated with | Evaluates the rule: its outputs |
| `PUBLISH_EVENT` | The event: destination, type, key, payload | Not allowed — it would really publish |

Every other step type is refused (400): a `USER_TASK`, an `ACTION`, a `PROCESS` act on state outside the try.

`execute` goes through **the same handler a process uses** — the built-in `http-call@1` / `llm-call@1` tasks, the rules runtime — so the HTTP worker's rules apply unchanged: absolute URLs only to allowed public hosts, credentials only to the hosts they are bound to, response size limits. A try that breaks one fails like the step would, with `HTTP_FORBIDDEN_HOST` or `HTTP_FORBIDDEN_AUTH`. When the handler does not run in the engine's JVM (a deployment whose HTTP calls are served by a standalone `http-worker-standalone-app`), `execute` answers `501` and `render` still works.

## Sample data: `<name>.ec.samples.yaml`

The plugins read sample variables from a sidecar next to the definition — `guest-care.ec.yaml` → `guest-care.ec.samples.yaml` — so samples live in git with the definition, like n8n's pinned data:

```yaml
samples:
  - name: cold room complaint
    description: A returning guest in a suite, three nights
    variables:
      bookingId: B-1042
      guest: Ana Ruiz
      complaint: The heating in room 312 does not work
      stays: [{ night: 1 }, { night: 2 }, { night: 3 }]
  - name: first stay
    variables:
      bookingId: B-2077
      guest: Tom Berg
      complaint: Breakfast was cold
      stays: [{ night: 1 }]
```

Values are YAML: strings, numbers, lists and maps (structures reach the engine as JSON, as a worker's output would). If there is no sidecar yet, the picker offers to create one with the variables the step's templates read.

A sample for a [polling trigger](#trying-a-polling-trigger) gives a `cursor` instead of variables — the cursor the previous poll would have left:

```yaml
samples:
  - name: since the first of December
    cursor: "2026-12-01"
```

## In the IDE

Configure the engine once — **EventConductor: Configure Test Engine** (VS Code command palette; IntelliJ *Tools* menu): its URL and an API key, bearer token or HTTP Basic login, kept in the IDE's secret storage.

Then, on any `HTTP_CALL`, `LLM_CALL`, `TRANSFORM`, `RULE` or `PUBLISH_EVENT` step:

1. Click **▶ Try step** — a CodeLens above the step's `id` in VS Code's text view (or *EventConductor: Try Step* from the graph editor's toolbar), the run icon in IntelliJ's gutter.
2. Pick a sample — or **Chain after '…'**: the variables of your last try with what that step wrote laid over them (and what it removed taken out), as the process would hold them after it. Trying the next step this way walks the definition step by step with real outputs.
3. Pick **Render** or **Execute**.

The result opens beside the definition: what was sent (the request as the worker sent it, credential headers shown as `••••`) and what came back (the response, the variables the step would write, the error if it failed, the duration).

A trigger with `poll:` gets the same ▶ (**▶ Try poll**), on its `id`. Instead of variables you pick a cursor: a sample's `cursor`, **No cursor** (a first poll), or — after an executed poll of the same trigger — **Continue from cursor '…'**, the next cursor that poll left, which walks the source page by page. Then **Render** or **Execute**, as for a step; the result shows the request and, when executed, the items found under `variables.__pollResult`. It calls [`POST /workflow/api/try/poll`](#trying-a-polling-trigger).

## Over REST

`POST /workflow/api/try/step`, with the engine API's usual access rule (`X-Api-Key` or the application's login):

```json
{
  "definition": "id: guest-care\nname: Look after a guest\nsteps:\n  ...",
  "stepId": "lookup",
  "variables": { "bookingId": "B-1042" },
  "mode": "execute"
}
```

`definition` is the definition's text (YAML or JSON, as in the file) or a JSON object; it is validated as an import validates it — the schema on the document as written, the import-time expansions (a [connector operation](/guides/connectors/) becomes the plain request it stands for, pinned), then the definition's rules — and a step inside an inline `PROCESS` body can be tried too. The answer:

```json
{
  "stepId": "lookup", "stepType": "HTTP_CALL", "mode": "execute", "outcome": "COMPLETED",
  "rendered": { "method": "GET", "connection": "pms", "path": "/bookings/B-1042", "auth": { "credential": "pms-api" } },
  "request": { "method": "GET", "url": "https://pms.example.com/api/bookings/B-1042", "headers": { "Authorization": "••••" } },
  "response": { "status": 200, "headers": { "content-type": "application/json" }, "body": { "roomType": "suite", "nights": 3 } },
  "variables": { "roomType": "suite", "nights": "3" },
  "durationMs": 184
}
```

`outcome` is `RENDERED`, `COMPLETED` or `FAILED` — a step that fails (a 404, a template that does not render, an unknown rule) is an answer with `error`, not an HTTP error. HTTP errors are for the request itself: `400` (no definition, an invalid one, an unknown step or mode, a step type that cannot be tried), `401`/`403` (access), `404` (trying is disabled), `429` (rate limit, with `Retry-After`), `501` (no handler for the step's task in this engine).

## Trying a polling trigger

A [polling trigger](/guides/polling-triggers/)'s call is a task too (`http-poll@1`). `POST /workflow/api/try/poll` tries it:

```json
{
  "definition": "id: partner-bookings\n...",
  "triggerId": "partner-rows",
  "cursor": "2026-12-01",
  "mode": "execute"
}
```

`render` answers the request the poll would make with that cursor (credentials redacted) and how its answer is read (`items`, `itemId`, `cursor`). `execute` makes it through the HTTP worker's poll handler and answers, under `variables.__pollResult`, the items it found (`id`, `data`), the next cursor and whether the list was cut at `maxItems`. Nothing is recorded as seen and no process starts — the trigger's real state is untouched. `stepType` is `POLL` in the answer. In the IDE this is the **▶ Try poll** on the trigger's `id` ([above](#in-the-ide)).

## Turning it on

Trying a step executes calls of a definition the caller wrote, with the engine's credentials. It is **off by default** and meant for development and test engines:

| Property | Default | |
|---|---|---|
| `workflow.try.enabled` | `false` | Off: the endpoint answers 404 |
| `workflow.try.required-roles` | `workflow.security.operations.required-roles` | Roles the caller must hold. None configured refuses everyone (403); an API key alone identifies nobody, so it is refused too |
| `workflow.try.allow-unidentified` | `false` | Let callers with no identity try steps — only for a local engine without login (the `dev-app`) |
| `workflow.try.rate-limit-per-minute` | `30` | Tries per caller per minute, per engine instance (`0`: no limit) |

The `dev-app` turns it on with `allow-unidentified`; the compose demo (`apps/docker-compose.yml`) turns it on for the `ADMIN` role of its `admin` login.

What a try never does: start, touch or read a process; write to the outbox; publish an event; retry or compensate; show a secret — headers that carry credentials are redacted in both the rendered request and the request as sent, and an inline `auth` block shows only its `${secret:…}` references.
