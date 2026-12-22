# Workflow definition reference

A definition is YAML or JSON. Name files `order.ec.yaml` (recommended) — plain YAML that the IDE
plugins open as a graph with schema validation; `.ec` (YAML or JSON), `order.workflow.yaml` and
plain `.yaml`/`.yml`/`.json` are also accepted. Without an `id`, import names it `order` from any of
them. Loaded from `classpath:/workflows/` (every mode),
`workflow.directory-import.directories`, or git import. Schema:
`modules/workflow-engine/src/main/resources/workflow-definition-schema.json` — add
`# yaml-language-server: $schema=https://raw.githubusercontent.com/miguelperezcolom/eventconductor/main/modules/workflow-engine/src/main/resources/workflow-definition-schema.json`
for autocomplete. The schema forbids unknown keys. Examples: [patterns.md](patterns.md).

## Top-level fields

| Field | Notes |
|---|---|
| `id`, `name` (required), `version`, `description` | `version` is an int; JPA mode versions content automatically |
| `status` | `DRAFT` \| `ACTIVE` \| `DISABLED` \| `ARCHIVED` |
| `steps` (required) | the step list |
| `tags` | `[billing, "team:payments"]` — metadata, no new version; Processes page filters by tag |
| `namespace` | `billing` — team/tenant grouping; processes and human tasks inherit it; listings filter by `namespace` (`-` = none); with `workflow.security.namespaces.enabled` callers see only granted namespaces (role/scope `namespace:<name>`, `namespace:*` = all; no namespace = global) |
| `cronExpression` / `schedules` | Spring cron; `schedules: [{id?, cron, zone?, variables?, misfire?, misfireGrace?, overlap?}]` (or `cron.yaml` with `workflow:` per entry). Last fire kept in the DB (JPA/Mongo): after a restart, missed occurrences → `misfire: fireOnce` (default, latest once) / `fireAll` / `skip`, late = older than `misfireGrace` (PT1M); `overlap: skip` skips an occurrence while the schedule's last process is unfinished |
| `triggers` | `[{id?, destination, type, filter?, businessKey?, variables?, startPolicy?}]` domain events that start an instance (or `events.yaml` with `workflow:` per entry); or `{id, poll: {every, http, items?, itemId, cursor?, initial?, maxItems?}, filter?, businessKey?, variables?}` — a polling trigger, one instance per new item (`data` = the item; module `integration-polling`, guide polling-triggers); `poll.http` may name a connector `operation` + `input` (expanded on import; `items` reads the raw response) |
| `syncInvocation` | `{enabled, onFailure: REPLY_IMMEDIATELY\|REPLY_AFTER_COMPENSATION, onLockBusy: WAIT\|FAIL, defaultDeadlineMs}` — needs a reachable `REPLY` |
| `updates` | `[{name, description?, accepts (JSON Schema), acceptedWhile: [stepIds], validate: [{expression, message}], set: {var: JEXL}, completes: <WAIT_FOR_MESSAGE id>, reply \| replyTemplate, sensitive: [fields], allowSensitiveVariables?}]` |
| `startPolicy` | `{key?, debounce?, maxWait?, throttle?: {limit, period, onLimit: queue\|drop}, singleton?: skip\|replace}` for REST starts and sync invocations (triggers may have their own); no definition-level `debounce` with `syncInvocation` |
| `businessKeyPolicy` | `unique` (default) \| `allowAfterFinished` \| `allowAfterFailed` \| `terminateRunning` |
| `processLock` | `{name?, key, holdOnError?}` — serialize whole instances by a JEXL key; `holdOnError: true` keeps the locks while the process waits in ERROR for an operator (released on cancel; retry/complete-by-hand runs on under them) |
| `retention` | `P30D` \| `{completed, cancelled, error, compensated, compensationFailed: <duration>\|forever}` |
| `searchAttributes` | `{name: "${expr}"}` or `{name: {value: "${expr}", type: keyword\|text\|number\|date\|bool}}`, ≤ 20 |
| `sensitiveVariables` | names or globs; needs `workflow.encryption.keys.*` ([security.md](security.md)) |
| `requiredRoles`, `requiredScopes` | enforced with `workflow.security.flow-authorization.enabled=true` |
| `defaultMaxStepExecutions` | default cap on a step's successful runs (loops) |
| `limitConcurrentExecutions`, `maxConcurrentExecutions`, `enqueueOnLimit` | concurrency cap per definition |
| `paused` | runtime flag (pause/resume a whole definition); not an authoring decision |

## Step fields

| Field | Applies to | Notes |
|---|---|---|
| `id`, `type`, `name` | all | **all three required**; `description` optional |
| `preconditionStepId` / `preconditionStepIds` | all | one / ALL must complete first |
| `preconditions` | all | `[{stepId, expression?, onFalse?: WAIT\|DISCARD}]` — condition per incoming link; wins over the two above. `WAIT` (default) holds the step until variables change; `DISCARD` = branch not taken |
| `preconditionExpression` | all | step-wide JEXL guard = a `DISCARD` guard on every link (older spelling) |
| `timeout` | waiting/worker steps | ISO-8601 (`PT30S`) or ms; `TIMEOUT` → retry or failure |
| `retries` | worker steps | retries on ERROR/TIMEOUT with backoff (`workflow.retry.backoff-*`) |
| `retryPolicy` | worker steps; also on a group (default of its steps) | `{retries?, backoff?: PT10S, multiplier?: 2, max?: PT5M}`; field by field: step's policy → step's `retries` → group's policy → `workflow.retry.backoff-*`; not on AGENT |
| `onTimeoutStepId` | waiting steps | on timeout route to that step instead of failing (guard the target with `preconditions: [{stepId: <this>, expression: "false"}]`) |
| `deadline` | waiting steps | moment by which to finish (`{date, offset, at, zone}` or a date template); retries don't extend it |
| `compensable` + `compensationStepId` | worker steps | saga undo; compensation step has NO preconditions (`rollbackable` = old spelling) |
| `group` | worker/waiting steps | the step group it belongs to (top-level `groups: [{id, name?, timeout?, onError, onTimeout?, retryPolicy?}]`): a member's final failure or the group's `timeout` (counted from its first step; times out without retries) → live members cancelled, completed compensable members compensated newest first → flow goes on at `onError` / `onTimeout` (default `onError`); no route = fails the process as before. Routes outside the group; no START/END/compensations/fallbacks as members; no `loopBack` over a member; top-level steps only |
| `onErrorStepId` | compensation steps | fallback run when this compensation fails for good (no preconditions, not a compensation); once it completes the rollback/group recovery goes on; if it fails → `COMPENSATION_FAILED` |
| `priority` | ACTION, HTTP_CALL, LLM_CALL, RULE | 0–100, default 50 |
| `topic` | worker steps | Kafka destination (default `downstream`; `http-calls`/`llm-calls`/`event-publications` for built-ins); embedded ignores it |
| `task` | ACTION | task contract `<id>` or `<id>@<version>` (`.task.yaml`) |
| `input` | ACTION, USER_TASK, RULE, PROCESS | name → structured template (`amount: "${booking.total}"` keeps its type; JSON fields read directly); the worker/form/rule/child gets **only** these. Null render fails the step. Guide `step-inputs-and-outputs` |
| `output` | ACTION, USER_TASK, RULE, PROCESS | process variable → JEXL **expression** (no `${}`) over what the step returned (`id`, `result.amount`); **only** these reach the process. Exclusive with `outputVariables`. HTTP_CALL/LLM_CALL/AGENT map in their own block instead |
| `formId`, `assignment`, `escalation` | USER_TASK | see below |
| `ruleId` | RULE | rule from the rule catalog; outputs → variables |
| `duration` / `untilVariable` / `until` | TIMER | exactly one |
| `messageName` + `correlationExpression` | WAIT_FOR_MESSAGE, SEND_MESSAGE | both required; `correlationExpression: businessKey` correlates by business key |
| `onEvent` | WAIT_FOR_MESSAGE | `{destination, type, correlationKey?, filter?, variables?}` — a domain event is the message |
| `messageVariables` | SEND_MESSAGE | variables the message carries (absent = none) |
| `awaitReply` | HTTP_CALL, PUBLISH_EVENT | `{messageName, correlationExpression, onEvent?}` — wait for the reply in the same step |
| `childWorkflowDefinitionId`, `outputVariables`, `sensitiveOutputs` | PROCESS | child definition; variables copied back (absent = none) |
| (child rollback) | PROCESS | a running child the engine cuts short (parent rollback, `failFast` forEach, `compensateLosers`, `compensateAbandoned`) rolls itself back (`COMPENSATED`) before the parent finishes its rollback; the parent's `compensationStepId` runs only for a child that completed |
| `steps` | PROCESS | the child workflow **in line** (same syntax as a definition's steps), instead of `childWorkflowDefinitionId` — exactly one of the two. Runs as child definition `<workflow>.<step>`, versioned with the parent, not startable on its own |
| `joinType` | JOIN | `AND` (default) \| `XOR` |
| `compensateLosers` | XOR JOIN | `true`: cancel the losing branches as the join fires and compensate their completed compensable steps (cleanup; default `false` = they run on). One winner: the first link step to complete (ties: first listed); a branch that also completed before the join was evaluated still loses; losers' outputs are kept on their runs, never written to the process |
| `compensateAbandoned` | END | `true`: compensate the completed compensable steps of the branches this END cut short (cleanup after `COMPLETED`) |
| `compensate` | END | `true`: reaching it rolls the process back on purpose — in-flight work cancelled, every completed compensable step compensated newest first, process ends `COMPENSATED` (`COMPENSATION_FAILED` if an undo fails). For a business decision to undo; not with `compensateAbandoned`. In a child, fails the parent's PROCESS step |
| `lockName`, `lockKey` | LOCK/UNLOCK | JEXL key |
| `replyVariables` \| `replyExpression` \| `replyTemplate` | REPLY | at most one |
| `set`, `unset` | TRANSFORM | `set`: variable → payload template (function library: `sum(items, i -> i.price)`, `filter`, `groupBy`, `formatDate`…); `unset`: names to remove. At least one; no `forEach`; names not `__*`/`process`/`step`/`now`/`businessKey` |
| `event` | PUBLISH_EVENT | `{destination, type, key?, payload \| payloadTemplate \| payloadVariables, format?}` |
| `http` | HTTP_CALL | `{connection + path \| url, method, query, headers, body \| bodyTemplate, successStatus, output, auth, retryOn, errorWhen, errors}` — `auth`: a profile name, an inline block with `${secret:NAME}`, or `{ credential: NAME }` (a stored credential); `errorWhen`: JEXL over `{status, headers, body}` failing a 2xx (`HTTP_ERROR`); `errors: {name: {when, retryable}}` named errors (the name is the code). Or a connector operation (`integration-connectors`): `{operation: slack/chat.postMessage, input: {...}, auth, connection?, output?}` — expanded on import, pinned; no method/url/path/body then. `mvn …:generate-connector -Deventconductor.connector.spec=openapi.yaml` writes an `.connector.yaml` from OpenAPI |
| `agent` | AGENT | `{ref, taskPrompt?, input?, outputVariable, mcp?, rag?, peers?, allowSensitiveVariables?}` — `ref` must be published in the IA catalogue (checked at import); `retries: 0`; default `timeout` 5 min |
| `llm` | LLM_CALL | `{connection, model?, system?, prompt, temperature?, maxTokens?, responseSchema?, output? \| outputVariable?, usageVariable?, allowSensitiveVariables?}` |
| `continueAsNew` | CONTINUE_AS_NEW | `{version?: same\|latest, variables?: [names] \| {name: template}}` |
| `forEach` | ACTION, USER_TASK, PROCESS, HTTP_CALL, LLM_CALL, RULE, AGENT | `{items, as?, indexAs?, mode?: parallel\|sequential, maxConcurrency?, output?, outputElement?, completion?: all\|any\|JEXL, onIterationFailure?: failFast\|continue\|compensateAll, label?: JEXL naming each iteration}` — `continue`: step completes, `output` elements become `{status, value\|error}`; `compensateAll`: wait for all, any failure fails the step and compensates every completed one (needs `completion: all`) |
| `repeat` | same as forEach | `{until, maxIterations, delay?}` |
| `loopBack` | all but START/END/REPLY | `{to, while?, maxIterations, delay?}` |
| `maxSuccessfulExecutions` | all | cap enforced when a loop would run the step again |
| `parallel` | — | deprecated, ignored |

## Step types

- **START** — the single entry point (at most one per definition); no worker, completes at creation, no preconditions.
- **ACTION** — dispatch a task to a worker ([workers.md](workers.md)).
- **USER_TASK** — a human form (`formId`; forms-engine). `assignment: {assignee?, candidateUsers?,
  candidateGroups?, priority?, dueDate?, followUpDate?}` (templates rendered at creation; a task naming
  people is visible/claimable only by them, their groups and task admins). `escalation: [{after,
  action?: reassign|notify|escalateTo, to?, escalateTo?, publishEvent?}]` fired once each in order;
  only one `escalateTo`, last; not with `deadline`. Submitted values → variables.
- **RULE** — evaluate `ruleId` (rule-runtime); outputs → variables.
- **TIMER** — durable wait: `duration`, `untilVariable` (ISO date/date-time variable) or `until: {date:
  "${checkIn}", offset: -P3D, at: "09:00", zone: "${zone}", ifPast: fire|timeout}` (follows variable changes).
- **forEach re-plan** — `forEach.itemKey` (JEXL over the item, unique) + an update's `replan: [stepId]`: after `set`,
  items are re-read and diffed by key — removed → iteration cancelled (running PROCESS child rolled back), new →
  new iteration, kept → item refreshed (`until`/`deadline` re-rendered, PROCESS child gets its `input` again).
- **WAIT_FOR_MESSAGE** — wait for a message (REST `/workflow/api/messages`, Kafka `upstream`
  `message-received`, MCP `sendMessage`, a `SEND_MESSAGE`, or `onEvent`). Unmatched messages are dropped,
  unless the wait declares `buffer: PT24H` (ISO duration): then a message that arrives before the step waits
  is kept for it and taken (newest, once) when the step starts waiting or its key moves. May begin a flow.
- **SEND_MESSAGE** — emit a message to another process; fire-and-forget; fails loud (ERROR) on bad config.
- **PUBLISH_EVENT** — domain event, rendered and checked by the engine when the step starts, sent by the
  built-in task `publish-event@1` (worker-events; topic `event-publications`, served by the orchestrator in
  kafka mode, by `worker-embedded` embedded), which completes the step after sending — at-least-once, `ce_id`
  stable, consumers dedupe. CloudEvents on Kafka; `ExternalEventPublisher` bean + loopback embedded;
  `workflow.events.destinations.<name>.topic` maps the name. Retries/timeouts/incidents like any task.
- **HTTP_CALL / LLM_CALL** — built-in tasks `http-call@1` (worker-http) and `llm-call@1`
  (worker-llm); kafka: served by the orchestrator itself (standalone http/llm worker apps optional).
  See [patterns.md](patterns.md) and [security.md](security.md).
- **AGENT** — invoke an agent published in the IA catalogue (its prompt, model, MCP/RAG/peers and output schema
  are the catalogue's): task `run-agent@1` on `agent-calls`, one variable `__agent`, an `invocationId` every reply
  names. Result: exactly `outputVariable`, as JSON (`json:parse(x).field` in guards). An uncertain outcome (runtime
  review, timeout, cancel while running) → step `REVIEW_REQUIRED`, process `PAUSED`, until the runtime reconciles it;
  operations that move steps are refused meanwhile. Guide: `doc/src/content/docs/guides/workflow-agents.md`.
- **PROCESS** — child workflow with ALL parent variables, business key `parent:<stepExecutionId>`;
  child ERROR/CANCELLED → step ERROR; parent cancel cascades.
- **FORK / JOIN / CHOICE** — no-worker gateways: FORK = all successors; CHOICE = exactly one (first
  satisfied guard, longest first; unguarded link = default; it latches); JOIN `AND` waits for all,
  `XOR` for the first. Pair FORK↔AND, CHOICE↔XOR.
- **LOCK / UNLOCK** — per-key critical section; a busy lock parks the step `WAITING_ON_LOCK` (FIFO).
- **REPLY** — answer a synchronous caller; at most one per run (two only on exclusive CHOICE branches);
  the flow carries on.
- **TRANSFORM** — compute variables with no worker (`set:` name → template, `unset:` names); completes
  in the step-over, all or nothing; a value that fails or is `null` fails the step.
- **DYNAMIC** — a worker that injects steps at runtime (advanced; `workers` guide).
- **CONTINUE_AS_NEW** — end this run (`COMPLETED`, outcome `continued`) and start a fresh run with the
  same business key; nothing may follow it.
- **END** — completes the process as soon as it is reached; whatever is still waiting or running is cancelled.
  Several ENDs are fine (one per outcome). `compensate: true` / `compensateAbandoned: true` above. Optional: a
  process with nothing left to run completes implicitly.

**Late completion.** A compensable step cancelled while running (end of a rollback, END in another
branch, XOR join with `compensateLosers`) whose work completes anyway is kept as completed and undone:
by the rollback in a failed process (a finished rollback runs a new pass → `COMPENSATED` again), as a
*cleanup* otherwise. Cleanups never change the process status; one that fails is an incident. Not for
steps without compensation, nor processes an operator cancelled.

## Execution model in five lines

1. A step becomes eligible when all its preconditions are `COMPLETED` and its guards hold.
2. All eligible steps run concurrently; array order is irrelevant.
3. A falsy `DISCARD` guard = branch not taken (step ends `CANCELLED` when the process completes);
   a falsy `WAIT` link holds the step and keeps the process open.
4. A failure with retries left → `AWAITING_RETRY` → re-run; retries exhausted → compensation of
   completed compensable steps in reverse order → process `COMPENSATED` (or `COMPENSATION_FAILED`),
   or `ERROR` when there is nothing to compensate. Work that completes after its step was cancelled
   is compensated too.
5. The process completes at the first `END` reached, or when nothing is runnable any more.

## Variables, JEXL and templates

- Variables are `(name, string)` pairs; structured values are JSON text (forEach/HTTP templates read them as structure).
- JEXL (guards, `correlationExpression`, `until` in `repeat`, `output` mappings): `amount > 1000`,
  `status == 'OK'`, `a && b`. Coerces numeric strings.
- Payload templates (`http` url/path/query/headers/body, `event.payload`, `replyTemplate`, trigger
  `businessKey`/`variables`): `${expr}` inside strings; a leaf that is exactly one `${expr}` keeps its type;
  `$${` escapes. Context: variables, `process {id, businessKey, workflowDefinitionId, version}`,
  `step {id, name, executionId}`, `now`, `businessKey`; triggers see the event (`data.x`, `id`, `subject`, `key`).

## Working copies (jpa)

A `DRAFT` clone (`draftOfId`) is edited while production runs; promoting copies it onto the original and
bumps the version (running processes keep theirs — migrate them explicitly if needed).
