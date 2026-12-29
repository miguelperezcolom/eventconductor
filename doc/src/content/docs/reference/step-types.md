---
title: Step Types
description: Reference for all step types available in EventConductor workflow definitions.
---

## Execution model: pure dataflow

Steps run by **data flow**, not by their position in the `steps` array. On every orchestration
tick, a step starts when all three conditions hold:

1. its execution is in `CREATED` status (it has not run yet),
2. **all** of its incoming links are satisfied — the links named in `preconditions`, or in
   `preconditionStepIds`, or the singular `preconditionStepId`,
3. its `preconditionExpression` (if any) evaluates truthy.

A link is satisfied when the step it names has `COMPLETED` **and** its own condition, if it
declares one, holds:

```json
{
  "id": "ship",
  "type": "ACTION",
  "name": "Ship",
  "preconditions": [
    { "stepId": "pack" },
    { "stepId": "charge", "expression": "amount > 100" }
  ]
}
```

A step needs **all** of its links, with two exceptions that take the **first** one satisfied: a
[`JOIN`](#join) declared `XOR`, and an [`END`](#end) — an `END` with several incoming links is
reached by the first branch that gets there and cancels the others, it does not wait for them.

The condition belongs to the link, so it says when *arriving by that route* counts. A link whose
condition is false is **not satisfied**, and by default a step that waits for all of its links
waits — it is not skipped and the process does not finish around it. Conditions are re-evaluated
against the process variables on every tick, so one that is false now holds the step until
whatever it reads changes.

### What a false condition means: `onFalse`

Waiting is one of two things a false condition can mean, and the link says which:

| `onFalse` | A false condition means | The step |
|---|---|---|
| `WAIT` (default) | *not yet* — the variables may still change | waits, and the process stays open around it |
| `DISCARD` | *not this way* — the flow did not come by this route | is a branch not taken; the process may finish and cancel it |

```json
{
  "id": "charge-penalty",
  "type": "ACTION",
  "name": "Charge the penalty",
  "preconditions": [
    { "stepId": "validate", "expression": "ratePlan == 'NON_REFUNDABLE'", "onFalse": "DISCARD" }
  ]
}
```

Reach for `DISCARD` on an optional or exclusive branch — the step that only some processes go
through — and leave the default on a condition that is genuinely a wait, such as a link into a
step that resumes once a worker or an operator sets the variable it reads. Getting it wrong is
visible in opposite ways: a `WAIT` that was meant as a branch leaves the process `RUNNING`
forever, and a `DISCARD` that was meant as a wait lets the process finish without the step.

:::caution[A `WAIT` guard that never becomes true is a process that never finishes]
That is the literal reading of "wait for all of them", and it is deliberate: the alternative —
quietly not requiring that branch — lets a step run having waited for less than its author wrote.
But it means a workflow can be authored into a permanent wait, and with nothing else in flight
there is nothing inside the engine left to change the variable. Such a process stays `RUNNING`
with the step in `CREATED`, where the `eventconductor.steps.stalled` gauge will not see it — that
gauge counts steps that started. If what you mean is "maybe not this step", say `onFalse:
"DISCARD"`.
:::

`preconditionExpression` is the older spelling. It gates the **step**, however it is reached, and
the engine reads it by folding it into every one of the step's links: "this step only runs if X"
is "every route into it requires X", so there is one kind of condition and one place that
evaluates it. What it *means* is folded in too: it becomes an `onFalse: "DISCARD"` guard, which is
what a step-level expression has always done — a step it holds back is **skipped**, so the process
can finish around it (see
[Conditional skipping](/guides/retries-timeouts-compensation/#conditional-skipping)). Both
spellings still work and a definition may use either or both; prefer the link, which can say
something different of each route and, with `onFalse`, say what a false condition means. On a link
that has a condition of its own the two are ANDed and the link's `onFalse` decides what the pair
means when false: `DISCARD` skips the step, and a link written without one still waits. A step
with no links at all — an entry point — has nothing to fold into, and there the expression stays
its own gate.

Every eligible step starts **concurrently**. There is no ordering between steps beyond the
precondition graph: an active step never blocks unrelated branches, and array order is
irrelevant. The `parallel` flag is **deprecated and ignored** (it still deserializes, so old
definition files keep loading) — parallelism is simply several steps declaring the same
precondition, and a barrier is one step declaring several preconditions.

Because eligibility is driven only by preconditions, **a step with no preconditions does not
run** — having nothing to wait for is not permission to start. The exceptions are the ways into
a flow, [`START`](#start) and a [`WAIT_FOR_MESSAGE`](#wait_for_message) that begins one, and
steps something else starts: a step named as another's `compensationStepId` is run by the
rollback pipeline, and one named as another's `onTimeoutStepId` (or a `USER_TASK`'s `escalateTo`)
runs when that step times out — neither needs a precondition of its own. A step with no
preconditions that is none of those is rejected at load, because nothing would ever start it.

**Migrating an existing definition**: add one `START` step and point your old first steps at
it —

```json
{ "id": "start", "type": "START", "name": "Start" },
{ "id": "validate", "type": "ACTION", "name": "Validate", "topic": "order-validator",
  "preconditionStepId": "start" }
```

---

## START

Marks an entry point of the workflow. No worker is involved: the step completes instantly
when the process is created, which makes all its successors eligible. A `START` step must
**not** declare preconditions (rejected at load). A workflow has **at most one START** (a second
one is rejected at load); for several branches that run concurrently from creation, give the START
several successors or follow it with a `FORK`.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/2BchkfsrWaA" title="EventConductor deep dive · START and END: one way in, the right way out" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 4 (2:12) · English, with English and Spanish subtitles</p>
</div>

```json
{
  "id": "start",
  "type": "START",
  "name": "Start"
}
```

---

## ACTION

Dispatches a task to a worker microservice (or embedded bean). The workflow pauses until the worker reports completion.
The worker receives every process variable and everything it returns is written back — unless the step maps them with
[`input` / `output`](/guides/step-inputs-and-outputs/).

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/3pDUzpZ4FXw" title="EventConductor deep dive · ACTION: the step that hands work to a worker" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 2 (1:28) · English, with English and Spanish subtitles</p>
</div>

```json
{
  "id": "process-payment",
  "type": "ACTION",
  "name": "Process Payment",
  "topic": "payment-service",
  "preconditionStepId": "start",
  "timeout": 30000,
  "retries": 3,
  "compensable": true,
  "compensationStepId": "refund-payment"
}
```

**Required fields:** none beyond `id`, `type` and `name`.

`task` is **optional** and names the [task contract](/reference/versioning/#task-contracts) this step
runs, as `<id>` or `<id>@<version>`. A bare id is **pinned to the contract's latest version when the
definition is imported**, so the reference the worker receives (as the task's `taskId`) is always
fully qualified and a definition never changes contract without someone editing the file. The
contract's own `topic` becomes this step's default destination — so with a contract you usually need
no `topic` here — and an explicit `topic` still overrides it. A step with no `task` dispatches an
empty `taskId`, exactly as every ACTION did before task contracts.

`topic` is **optional** and names the destination this step's task is dispatched to, which is how a
step is handed to a worker pool of its own. Omitted — the usual case — it means the shared
`downstream` destination, where every task goes unless told otherwise.

In **Kafka mode** the topic is the binding the task is sent on. A topic with no binding of its own
is a dynamic destination: Spring Cloud Stream creates it on first use, so naming one needs no
configuration in the application. Whatever consumes that topic must, of course, exist — a task sent
where nobody is listening is not refused by anything, and shows up only as a step that sits until
its `timeout`.

In **embedded mode** the field is ignored: there is one in-process `EmbeddedTaskExecutor` and no
transport to route over, so it takes every ACTION step whatever the topic says.

A step's cancellation (`TaskCancellationRequested`, sent when a process is cancelled, stepped over
or a task times out) is addressed to the **same** topic the task was dispatched to, so a worker pool
of its own still hears about work it should stop.

:::caution[It does not compose with sharding on its own]
A shard suffixes its destinations through binding properties —
`spring.cloud.stream.bindings.downstream.destination=downstream-<shard>`. A step's `topic` is used
as the **binding name**, so a topic with no binding of its own becomes a dynamic destination named
exactly what the step says, with no suffix: every shard's tasks for that step land on one topic.

Sharded deployments therefore either leave `topic` unset, so tasks go through the shard-mapped
`downstream` binding, or declare a binding per topic per shard
(`spring.cloud.stream.bindings.<topic>.destination=<topic>-<shard>`) on the orchestrator and point
that shard's workers at the same name.
:::

---

## USER_TASK

Pauses the workflow until a human submits a form. Creates a `FormExecution` instance in the forms engine.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/ja8zPV4ClNM" title="EventConductor deep dive · USER_TASK: a person decides" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 6 (2:47) · English, with English and Spanish subtitles</p>
</div>

```json
{
  "id": "manager-approval",
  "type": "USER_TASK",
  "name": "Manager Approval",
  "formId": "expense-approval-form",
  "preconditionStepId": "register-expense",
  "timeout": 86400000
}
```

**Required fields:** `formId`

The `formId` references a form definition stored in the forms engine.

**Optional fields:**

| Field | Type | Description |
|---|---|---|
| `assignment` | object | Who the task is for and how urgent it is, rendered from the process (an iteration's item too) when the task is created: `{assignee?, candidateUsers?, candidateGroups?, priority?, dueDate?, followUpDate?}`. Every value may be a `${…}` template. `priority` is 0–100 (default 50); `dueDate`/`followUpDate` are an ISO-8601 duration from the task's creation (`P3D`), an ISO date or date-time, or a template giving either. A task that names an assignee or candidates is visible and claimable only by them and by task admins |
| `escalation` | object[] | What happens while the task stays open, each entry `after` an ISO-8601 duration from its creation, listed in the order they fire: `{after, action?, to?, escalateTo?, publishEvent?}`. `action` is `reassign` (the task is for `to` from now on), `notify` (recorded and announced, nothing changes) or `escalateTo` (the task is closed and the process goes on at the step named in `escalateTo`, as `onTimeoutStepId` routes a timed-out step — last entry only, not on a `forEach` step). Any entry may `publishEvent` (the shape of a PUBLISH_EVENT's `event`). Not combined with `deadline` |

```yaml
- id: approve
  type: USER_TASK
  name: Approve the expense
  formId: expense-approval
  preconditionStepId: register
  timeout: P10D
  assignment:
    assignee: "${manager}"
    candidateGroups: ["finance-${region}"]
    priority: "${amount > 1000 ? 90 : 40}"
    dueDate: P2D
  escalation:
    - after: PT48H
      action: reassign
      to: { candidateGroups: [finance-managers] }
    - after: P5D
      escalateTo: director-review
```

See [Human tasks: assignment and escalation](/guides/human-tasks-assignment-and-escalation/).

---

## TIMER

Durably pauses the workflow until a moment in time. No worker is involved: the step stays `PENDING` and the timer scheduler completes it once the due moment passes. The wait survives restarts — the due moment is recomputed from persisted state (the step definition, its start time and the variable snapshot), so a process can safely wait for days.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/vXOIBCqW-9Y" title="EventConductor deep dive · TIMER: wait for the moment" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 10 (2:22) · English, with English and Spanish subtitles</p>
</div>

Wait for a duration, counted from the moment the step starts:

```json
{
  "id": "wait-72h",
  "type": "TIMER",
  "name": "Wait 72 hours",
  "duration": "PT72H",
  "preconditionStepId": "send-payment-link"
}
```

Wait until an absolute date carried by a process variable (e.g. a check-in date):

```json
{
  "id": "wait-until-checkin",
  "type": "TIMER",
  "name": "Wait until check-in date",
  "untilVariable": "checkinDate",
  "preconditionStepId": "confirm-booking"
}
```

Wait for a moment computed from the process's data — three days before check-in, at 09:00 hotel time — which follows the data if it changes while the timer waits (see [Scheduling and Deadlines](/guides/scheduling-and-deadlines/)):

```json
{ "id": "wait-balance", "type": "TIMER", "name": "3 days before check-in", "preconditionStepId": "confirm-booking",
  "until": { "date": "${checkinDate}", "offset": "-P3D", "at": "09:00", "zone": "${hotelZone}", "ifPast": "fire" } }
```

**Required fields:** one of `duration`, `untilVariable` or `until`

`until` is a moment: `{date, offset, at, zone, ifPast}`, or a date template alone. `ifPast` (`fire` default, or `timeout` — which follows `onTimeoutStepId` or fails) decides what a moment already past does.

`duration` accepts an ISO 8601 duration string (`PT30M`, `PT72H`, `P3D`) or an integer in milliseconds. `untilVariable` names a process variable holding an ISO 8601 date (`2026-08-01`), date-time (`2026-08-01T15:00`) or offset date-time; it takes precedence over `duration`. If the referenced variable is missing or unparseable when the step starts, the step ends `ERROR` through the normal failure pipeline — the process never freezes silently. The `timeout` field is ignored for TIMER steps.

---

## WAIT_FOR_MESSAGE

Durably pauses the workflow until a matching external message arrives — the equivalent of a BPMN message catch event or a Temporal signal. No worker is involved: the step stays `PENDING` and the engine completes it when a `MessageReceived` event with the same `messageName` and a matching correlation key is published on the upstream surface (Kafka topic, embedded publisher, a [`SEND_MESSAGE` step](#send_message) in another process, the `sendMessage` MCP tool, or the REST endpoint below).

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/43b1ktNTIF8" title="EventConductor deep dive · WAIT_FOR_MESSAGE: wait for the world" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 11 (2:18) · English, with English and Spanish subtitles</p>
</div>

Correlate by business key:

```json
{
  "id": "wait-for-payment",
  "type": "WAIT_FOR_MESSAGE",
  "name": "Wait for payment confirmation",
  "messageName": "payment-received",
  "correlationExpression": "businessKey",
  "preconditionStepId": "send-invoice",
  "timeout": 259200000
}
```

Correlate by a process variable via a JEXL expression:

```json
{
  "id": "wait-for-payment",
  "type": "WAIT_FOR_MESSAGE",
  "name": "Wait for payment confirmation",
  "messageName": "payment-received",
  "correlationExpression": "orderId"
}
```

**Required fields:** `messageName`, `correlationExpression`

A message matches a waiting step when the message name is equal and the message's `correlationKey` equals the key the step expects: the value of `correlationExpression` — a JEXL expression evaluated against the process variables (same context and same fail-closed semantics as `preconditionExpression`; an expression that cannot be evaluated matches nothing). A key of more than 255 characters, the most a message may carry, fails the step, also when it becomes that long while the step waits. To correlate by business key, write `"correlationExpression": "businessKey"` explicitly. On match, the message's variables are merged into the process variables (visible to all successor steps) and the step completes.

Delivery semantics:

- **Not buffered, unless the step asks for it.** A message that matches no waiting step is ignored (and logged). Upstream delivery is at-least-once, so the sender retries — or sends again once the process reaches the waiting step. A step with a `buffer` keeps such a message for itself; see [Messages that arrive early](#messages-that-arrive-early).
- **Idempotent.** A delivery completes the steps that were waiting when it was first processed, and only those. The same Kafka record delivered again — a pod died before committing it — changes nothing, even if the process is by then waiting for the same message in another step or in the next pass of a loop. The engine remembers deliveries for `workflow.messages.delivery-retention` (a day).
- **Two messages are two.** Equal messages sent twice are two deliveries, and complete two waits one after the other. A producer that may send the same message twice puts the same `deliveryId` (a text of its choice, unique per message) in both `MessageReceived` events, and they count as one.
- **Broadcast.** If several processes are waiting on the same `messageName` and correlation key, all of them are resumed.

### Messages that arrive early

A payment can be captured while the booking process is still checking the booking; a room can be cleaned while check-in is still deciding whether to queue the guest. Without help, that message finds no step waiting and is lost. Give the wait a `buffer` — an ISO-8601 duration — and the engine keeps it:

```yaml
- id: wait-deposit
  type: WAIT_FOR_MESSAGE
  name: Wait for the deposit
  messageName: deposit-paid
  correlationExpression: bookingId
  buffer: PT24H
  preconditionStepId: check-booking
```

- A message that matches no waiting step is **kept** when some deployed definition has a `WAIT_FOR_MESSAGE` on its name with a `buffer` — stored by message name and correlation key, with its variables (sensitive ones encrypted, as in a process), for the longest `buffer` declared for that name. Messages of other names are ignored as before.
- When a step with a `buffer` **starts waiting** — or its correlation key **moves** because the variable it reads changed — it takes the **newest** message kept for its name and key that arrived within its own `buffer`. The message completes the step exactly as if it had arrived while the step was waiting (its variables merge into the process), and it is gone: a kept message completes **one** wait, not every wait that arms later. Taking it and completing the step are one thing: if the step could not be completed (the database went away, the node died), the message is still there for it.
- A message nobody takes is forgotten when its time is up (`workflow.messages.buffer.purge-interval`, a minute by default, removes the expired ones).
- A message made from a domain event (`onEvent`) keeps its origin: its receipt is written when a step takes it, and a redelivery of an event a step already took is not taken again.
- Under namespace isolation a kept message is taken only by a step in a namespace its sender is granted.
- `GET /workflow/api/messages/buffered?messageName=&limit=` lists what is kept (name, key, received, expires — never the variables). It is refused under namespace isolation, since a kept message belongs to no process yet.
- **With sharding, one message can complete one wait per shard.** Every shard receives a broadcast message, and each one that has no step waiting for it keeps its own copy, which a step of that shard can take later — also when a step of another shard had already taken the message. Neither routing by business key nor `workflow.sharding.message-routing.enabled` prevents it. When a message must complete exactly one wait in the fleet, give each process a correlation key of its own.

Only a `WAIT_FOR_MESSAGE` may declare a `buffer`: a step with `awaitReply` arms its wait in the same transaction that sends the request, so its reply never arrives early.

**Fed by a domain event.** With an `onEvent` block, a CloudEvent arriving on a destination becomes the step's message — no one has to call the message API:

```yaml
- id: wait-payment
  type: WAIT_FOR_MESSAGE
  name: Wait for the payment
  messageName: payment-captured
  correlationExpression: bookingId
  onEvent:
    destination: payments                # workflow.events.destinations.payments.topic
    type: com.acme.payment.captured      # '*' wildcards allowed
    correlationKey: "${data.bookingId}"  # template over the event; default the record key, else the subject
    filter: "data.status == 'CAPTURED'"  # optional JEXL over the event
    variables: { paymentId: "${data.paymentId}" }   # default: data's top-level members
```

The same event (CloudEvents source + id) is correlated at most once per message and key. See [Starting on and waiting for domain events](/guides/domain-event-triggers/).

`timeout` and `retries` keep their usual meaning: a waiting WAIT_FOR_MESSAGE step that receives no message within `timeout` transitions to `TIMEOUT` and the normal retry/failure pipeline engages (a retry re-arms the wait).

Systems that cannot produce to Kafka (webhooks, SaaS callbacks) can deliver messages over REST — same correlation, any mode (embedded or kafka):

```bash
curl -X POST http://localhost:8080/workflow/api/messages \
  -H "Content-Type: application/json" \
  -H "X-Api-Key: mysecret" \
  -d '{"messageName": "payment-received", "correlationKey": "res-123", "variables": {"paymentId": "P-9"}}'
```

The endpoint responds `202 Accepted` (fire-and-forget: an unmatched message is ignored, per the delivery semantics above). Since 2.27.0 the engine's REST API (`/workflow/api/**`) refuses anonymous requests: send an `X-Api-Key` matching `workflow.message-api.api-key`, or authenticate through the application's Spring Security; only `workflow.message-api.allow-anonymous=true` opens it — see [HTTP security](/reference/configuration/#http-security).:

```yaml
workflow:
  message-api:
    api-key: mysecret   # sent as X-Api-Key; without it (and without Spring Security) the API answers 401
```

:::note[Migration: this type was previously named `MESSAGE`]
`MESSAGE` was renamed to `WAIT_FOR_MESSAGE`. The old name is kept as a deserialization alias, so the persisted stepJson of in-flight processes and old definition files keep loading; for those legacy steps, a missing `correlationExpression` still falls back to matching the process `businessKey`. New or reimported definitions must use `WAIT_FOR_MESSAGE` and declare `correlationExpression` explicitly.
:::

---

## SEND_MESSAGE

The throw side of messaging: emits a `MessageReceived` event and completes immediately — the equivalent of a BPMN message throw event. No worker is involved. When the step starts, the engine evaluates `correlationExpression` (same JEXL context as `preconditionExpression`) to compute the correlation key, publishes `MessageReceived(messageName, correlationKey, variables)` through the outbox, and completes the step. Any process waiting on a [`WAIT_FOR_MESSAGE`](#wait_for_message) step with the same `messageName` and key resumes — so a workflow can signal another workflow without an `ACTION` step and a worker in between.

```json
{
  "id": "notify-payment",
  "type": "SEND_MESSAGE",
  "name": "Notify payment received",
  "messageName": "payment-received",
  "correlationExpression": "orderId",
  "messageVariables": ["paymentId", "amount"],
  "preconditionStepId": "charge-card"
}
```

**Required fields:** `messageName`, `correlationExpression`

**Optional fields:** `messageVariables` — an array of process-variable names selecting which variables the outgoing message carries. Empty or absent means the message carries no variables: process state is never sent implicitly.

Semantics:

- **Fire-and-forget.** Delivery is not acknowledged: the step completes when the message is emitted, not when someone receives it. A message that matches no waiting process is discarded (not buffered), per the delivery semantics above — sequence the two workflows so the receiver is already waiting, or have the sender retry.
- **Fail loud.** A missing `messageName` or `correlationExpression`, or a correlation expression that cannot be evaluated, transitions the step to `ERROR` and the normal retry/compensation pipeline engages. This is deliberately **not** the silent fail-closed behaviour of precondition guards: a message that silently goes nowhere would be much harder to diagnose.

---

## RULE

Evaluates a business rule from the rule engine against the process variables. The rule's outputs are merged back into the process variables.

```json
{
  "id": "apply-discount",
  "type": "RULE",
  "name": "Apply the discount rule",
  "ruleId": "high-value-order",
  "preconditionStepId": "register-order"
}
```

**Required fields:** `ruleId`

The `ruleId` references a rule definition (expression rule or decision table) stored in the rule engine. The engine dispatches the step with `taskId=evaluate-rule`; any app embedding `rule-runtime` (or `rule-standalone-app`) evaluates it. See [Rule Evaluation](/guides/rule-evaluation/).

---

## PROCESS

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/1zAy-O_B9zk" title="EventConductor deep dive · PROCESS: a process inside a process" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 17 (1:54) · English, with English and Spanish subtitles</p>
</div>

Starts a **child workflow** as a sub-process. No worker is involved: when the step starts, the
engine creates a process of `childWorkflowDefinitionId` carrying **all** the parent's process
variables, and the parent step waits `PENDING` until the child reaches a terminal status.

```json
{
  "id": "run-kyc",
  "type": "PROCESS",
  "name": "Run KYC Check",
  "childWorkflowDefinitionId": "kyc-workflow",
  "outputVariables": ["kycResult", "kycScore"],
  "preconditionStepId": "create-customer",
  "timeout": "PT1H"
}
```

**Required fields:** `childWorkflowDefinitionId` — must be different from the workflow's own
id (direct self-recursion is rejected at load) — **or** an inline body under `steps:` (below); a
step declares exactly one of the two.

**Optional fields:** `outputVariables` — an array of child-process variable names copied back
into the parent when the child completes. Empty or absent means **none**: child state is never
merged back implicitly. Or, instead, `output` — name → expression over the child's variables, to rename and
compute (`confirmation: "'CONF-' + code"`); and `input` — name → template, so the child starts with these
variables only instead of all of the parent's. See [Step Inputs and Outputs](/guides/step-inputs-and-outputs/).

Semantics:

- The child process is created with the deterministic business key
  **`parent:<stepExecutionId>`**, which makes creation **idempotent** — a redelivered creation
  event is deduplicated by business key, so at-least-once delivery never spawns a second child.
  The `parent:` keys are the engine's: a start from outside under one — REST, MCP, the console, a
  synchronous invocation, an update-with-start, an event trigger's rendered key — is refused, since
  whoever held the key would be taken for the child.
- When the child process reaches `COMPLETED`, the parent step completes and only the child
  variables named in `outputVariables` are copied into the parent process.
- When the child ends `ERROR` or `CANCELLED`, the parent step transitions to `ERROR` and the
  normal retry/compensation pipeline engages. A child that failed with something to compensate has
  not ended while its saga rolls back: the parent step is told when the rollback ends
  (`COMPENSATED` or `COMPENSATION_FAILED`), so a retry never starts the next child beside one that
  is still undoing its work.
- A child that cannot be started — its workflow definition is `DISABLED` or `ARCHIVED`, or (for a
  step injected at run time) does not exist — fails the step at once, without retries.
- `timeout` bounds the wait: a parent step whose child has not finished within `timeout` goes
  through the usual `TIMEOUT` → retry/`ERROR` pipeline.
- **Retries run the child again.** With `retries` set, a step whose child ended `ERROR` or
  `CANCELLED` is retried by starting a **fresh** child process, under the next deterministic key:
  `parent:<stepExecutionId>#2`, then `#3`, and so on. The failed child keeps its own key, status
  and history. The same goes for an operator retry of the step, or a restart of the parent process. An operator who retries the **child** instead gets the parent going again with it: see [Operating running processes](/guides/operating-running-processes/#a-failed-child-process).
  A retry after a `timeout` is different: the child is still running, so the retried step
  **re-attaches** to it and does not start a second one — and if the child completes while the step
  is waiting out its retry backoff, that completes the step.
- **Only the latest child answers for the step.** Once the step has started another child, an
  earlier one is history: it cannot be retried or restarted (`409`), and nothing it reports later
  reaches the parent.

Cancellation propagates from parent to child: when the parent `PROCESS` step ends `CANCELLED`,
`ERROR` or `TIMEOUT` (retries exhausted), a still-running child process is stopped too — and
the cascade continues to grandchildren. While retries remain, the child is left running: a
retried `PROCESS` step re-attaches to the same child through the deterministic business key.

How it stops depends on why: when the parent is **undoing work** — it is rolling back, its
`forEach` failed fast, or an `XOR` join's `compensateLosers` / an `END`'s `compensateAbandoned`
abandoned the branch — the child is **rolled back** (its completed compensable steps compensated, it
ends `COMPENSATED`), and the parent's rollback waits for it. Otherwise — an operator's cancel among
them — it is cancelled, undoing nothing. A child that already **completed** is undone by the parent
step's `compensationStepId` instead, never both. See
[A child process cut short](/guides/retries-timeouts-compensation/#a-child-process-cut-short).

### Inline body {#inline-body}

Instead of naming a child workflow, a PROCESS step can write it **in line**: `steps:` holds the
child's steps, with the same syntax as a definition's.

```yaml
- id: rooms
  type: PROCESS
  name: Book one room
  preconditionStepId: start
  outputVariables: [roomBookingId]
  forEach: { items: rooms, as: room, output: roomBookings, outputElement: roomBookingId }
  steps:
    - { id: start, type: START, name: Start }
    - { id: create, type: ACTION, name: Create, topic: create-booking, preconditionStepId: start }
    - { id: end, type: END, name: End, preconditionStepId: create }
```

It runs exactly as a named child does — every rule above applies, and with a `forEach` each item
starts a child of its own (a dynamic fork; see
[Loops and Multi-Instance](/guides/loops-and-multi-instance/#a-dynamic-fork-foreach-over-an-inline-process)).
What differs is where the child's definition comes from:

- **Its id is `<workflow id>.<step id>`** — `booking.rooms`. Child processes show it as their
  workflow; a body inside a body composes: `booking.rooms.extras`.
- **It is part of the parent's version.** The body is in the parent's steps, so it changes, is
  versioned and is migrated with the parent; its children carry the parent's version number. A
  running child keeps the body it started with.
- **It cannot be started on its own.** It is not a definition in the repository — not listed, not
  startable over REST, MCP, the console, an event or a cron. Only its PROCESS step starts it.
- **It inherits** the parent's `sensitiveVariables`, `requiredScopes`/`requiredRoles` and tags,
  since its children hold the parent's variables.
- **It is validated as a workflow of its own** — at load and by `eventconductor:validate` — and
  its problems say where they are: `booking.rooms: Step 'confirm' has no preconditions …`.
- Steps inside it that wait for a message or an event (`WAIT_FOR_MESSAGE`, `onEvent`, `awaitReply`)
  are routed as any other's.
- **`${businessKey}` inside it is the parent's.** The body is part of the parent's definition, so its
  templates and guards read `businessKey` as they would next to it: the business key of the process
  that owns the body (for a body inside a body, the outermost one's). The child keeps its own key,
  `parent:<stepExecutionId>`, as `process.businessKey`, in the console and for everything else. A
  child named by `childWorkflowDefinitionId` reads its own key, as always.

Under a `forEach`, every child — inline or named — also receives the item and its index as variables
(`as`, `indexAs`), and its templates and guards read the item as structure, as an iteration of any
other step does: `${room.number}` works in the body's `HTTP_CALL`s, in its compensations and in its
guards. So the example in [Not creating duplicates](/guides/http-calls/#not-creating-duplicates-in-the-target-system)
works unchanged inside an inline body:

```yaml
- id: rooms
  type: PROCESS
  name: Book every room
  preconditionStepId: start
  forEach: { items: rooms, as: room }
  steps:
    - { id: start, type: START, name: Start }
    - id: create
      type: HTTP_CALL
      name: Create the room booking
      preconditionStepId: start
      http:
        connection: hotel
        method: POST
        path: /bookings
        headers: { Idempotency-Key: "${businessKey}-${room.number}" }   # BOOKING-1-101, BOOKING-1-102 …
    - { id: end, type: END, name: End, preconditionStepId: create }
```

---

## FORK

Fans a flow out into parallel branches. No worker is involved: the step completes instantly
when it starts, which makes **all** its successors eligible at once — every step whose
precondition is the FORK starts concurrently.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/w5-oMawH_9U" title="EventConductor deep dive · FORK and JOIN: at the same time" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 5 (1:44) · English, with English and Spanish subtitles</p>
</div>

`FORK` is readability sugar: the fan-out actually comes from several steps declaring the same
precondition (which works with any step type as the predecessor). Use a `FORK` node when you
want the branching point to be explicit in the definition and the graph.

```json
{
  "id": "fork-notifications",
  "type": "FORK",
  "name": "Send Notifications",
  "preconditionStepId": "process-order"
},
{
  "id": "send-email",
  "type": "ACTION",
  "name": "Send Email",
  "topic": "email-service",
  "preconditionStepId": "fork-notifications"
},
{
  "id": "send-sms",
  "type": "ACTION",
  "name": "Send SMS",
  "topic": "sms-service",
  "preconditionStepId": "fork-notifications"
}
```

---

## JOIN

The converge point of parallel branches. No worker is involved — once its preconditions are met,
the step completes instantly and the flow continues after it. Its `joinType` chooses the merge:

- **`AND`** (default) — a synchronizing join: waits until **all** the steps in its
  `preconditionStepIds` have `COMPLETED`.
- **`XOR`** — an exclusive join: proceeds as soon as **any one** incoming branch completes.

```json
{
  "id": "join-notifications",
  "type": "JOIN",
  "name": "All notifications sent",
  "joinType": "AND",
  "preconditionStepIds": ["send-email", "send-sms"]
}
```

The barrier **is** the multiple preconditions: a JOIN with a single precondition waits for
nothing extra. (Any step may declare several preconditions — a `JOIN` node just makes the
convergence explicit, exactly as `FORK` makes the fan-out explicit.) `joinType` is `AND` unless
set to `XOR`; it is ignored on non-JOIN steps.

:::caution[JOIN on a guarded branch]
If a branch feeding the JOIN carries a `preconditionExpression` that evaluates false, that
branch never runs — so the JOIN never fires, and implicit completion cancels the JOIN and
everything after it while the process still completes successfully. The
[Maven plugin](/reference/maven-plugin/) emits a build-time warning when a JOIN waits directly
on a guarded step.
:::

**`compensateLosers`** (`XOR` only, default `false`). By default an `XOR` join leaves the other
branches running: they finish on their own, and what they did stands. With `compensateLosers: true`
the join **abandons** them the moment it goes on: their steps still waiting or running are cancelled,
and every [compensable](/guides/retries-timeouts-compensation/#branches-the-flow-abandons) step of
theirs that completed is compensated, newest first, as a *cleanup* beside the flow — the process
carries on down the winning branch. `compensateLosers` on any other step is a validation error.

There is **exactly one winner**: the incoming branch whose link step **completed first** (earliest
completion time; at the same instant, the one listed first in `preconditionStepIds`). Every other
branch is a loser — also one that had completed too by the time the join was evaluated, which is what
routinely happens when both answer quickly (on the embedded engine's default single worker thread, it
always does). A losing branch is what leads into the join only through a losing link; a step that also
feeds some other part of the flow is not part of it.

**A loser's outputs are discarded.** Once a branch has reached the join first, what a step of a losing
branch reports (worker variables, an `HTTP_CALL`'s `output`, a message payload) is **not** written to
the process: it is kept on that step's own run, where its compensation reads it (the booking id to
cancel), and the winner's variables stand. What a losing branch wrote *before* the winner reached the
join — while the race was still open — is not rolled back from the variables; give the branches'
outputs the same names only where the winner's value is the one the flow should keep.

```yaml
- { id: first, type: JOIN, name: First answer, joinType: XOR, compensateLosers: true, preconditionStepIds: [fast, quote] }
```

:::note[Only `AND` and `XOR` — no *n-of-m* join]
The merge is a two-valued choice: wait for **all** branches (`AND`) or the **first** one (`XOR`).
There is deliberately no first-class *n-of-m* (partial join / discriminator) — "proceed once **2
of 3** branches complete". You can approximate one with a guard that counts completed branches out
of a process variable, but that count then lives inside a JEXL expression rather than a declared
field, so the graph no longer shows the real merge condition — losing the one property this DSL
otherwise keeps: the derived graph never says less than the definition means. That is why it is
left out rather than papered over. If a genuine quorum requirement appears (n-of-m approvals, a
majority of redundant calls), the intended shape is a **declared threshold on the JOIN** — a
first-class `count`/`quorum` field the renderer can show — not hand-rolled counting. Until then,
model the quorum explicitly with the branches you have.
:::

---

## CHOICE

An **exclusive split**: the branch counterpart of the `XOR` join. Where a `FORK` takes *every*
eligible successor, a `CHOICE` takes exactly **one** — the first whose guard holds. No worker is
involved; like `FORK` and `JOIN` it completes instantly when it starts, and the decision is made
from the guards on its outgoing links.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/1El8zBo29HI" title="EventConductor deep dive · CHOICE: one way out" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 3 (1:29) · English, with English and Spanish subtitles</p>
</div>

The branches are evaluated **from the longest guard expression to the shortest** — most specific
first, down to the most general — and the **first** one that holds is taken; the rest are
discarded. A successor whose link carries **no guard** is the default (`else`): being the shortest,
it is tried last, and it always holds, so it is taken only when nothing more specific did. Guards
live on the link (a `preconditions` entry with an `expression`), so a `CHOICE` reads the same
per-route conditions the graph shows.

```json
[
  {
    "id": "route",
    "type": "CHOICE",
    "name": "Route by customer tier",
    "preconditionStepId": "score-customer"
  },
  {
    "id": "handle-vip",
    "type": "ACTION",
    "name": "White-glove path",
    "topic": "vip-service",
    "preconditions": [{ "stepId": "route", "expression": "tier == 'gold' && region == 'EU'" }]
  },
  {
    "id": "handle-priority",
    "type": "ACTION",
    "name": "Priority path",
    "topic": "priority-service",
    "preconditions": [{ "stepId": "route", "expression": "tier == 'gold'" }]
  },
  {
    "id": "handle-standard",
    "type": "ACTION",
    "name": "Standard path",
    "topic": "standard-service",
    "preconditions": [{ "stepId": "route" }]
  }
]
```

Here a `gold`/`EU` customer takes `handle-vip` (longest guard, evaluated first); any other `gold`
customer takes `handle-priority`; everyone else falls through to the unguarded `handle-standard`.

The pick **latches**: once a branch has started, a later change to the variables a guard reads
cannot hand the split to a different branch. The `CHOICE` decides when it completes and does not
wait — unlike an ordinary guarded link, a branch it did not take is *discarded*, not held.

**Converge exclusive branches with an `XOR` [`JOIN`](#join), not an `AND` join.** This is the
split↔join pairing — `FORK` with an `AND` join, `CHOICE` with an `XOR` join. A `CHOICE` runs only
one branch, so an `AND` join downstream would wait for the branches that never ran and **never
fire**; the process then completes implicitly, cancelling the join and everything after it (the
same mechanism as [*JOIN on a guarded branch*](#join) above). An `XOR` join proceeds on the one
branch that did run.

A branch can be the join itself: an `XOR` join (or an `END`) may name the `CHOICE` directly — usually
as its unguarded default — beside its other ways in. That link counts only when the `CHOICE` picks the
join; when it picks another branch, the join still goes on through its other links (for example
`preconditionStepIds: [notify-guest, guest-decision]`: everything booked, *or* the guest's default
answer, *keep*). No step in between is needed.

:::caution[No default branch]
If every guard is false at runtime and there is **no** unguarded default, a `CHOICE` takes **no**
branch at all — a valid but easily-unintended dead end. The engine's topology validation and the
[Maven plugin](/reference/maven-plugin/) warn when a `CHOICE` has no default branch. Ties on guard
length are broken deterministically by step id.
:::

---

## END

Marks the workflow as complete. The process transitions to `COMPLETED`.

```json
{
  "id": "end",
  "type": "END",
  "name": "Done",
  "preconditionStepId": "last-step"
}
```

An `END` step is recommended, but not enforced: the engine also completes a process **implicitly** when no runnable steps remain — no step is active, and every remaining step is blocked by a precondition that does not hold. On completion (explicit or implicit), any step still waiting is transitioned to `CANCELLED`. Declaring an explicit `END` makes the intended terminal point visible and lets you end the process early while other steps are still eligible.

An `END` is not a join. With several incoming links (`preconditionStepIds`, `preconditions`) it takes the **first** one satisfied, as an `XOR` [`JOIN`](#join) does, and what the other branches still had waiting or in flight is cancelled. To end only once every branch has finished, merge them in an `AND` `JOIN` and put the `END` after it.

A step the `END` cancelled while its work was under way may still complete — the worker had already
booked. That work is always compensated when its step declares a compensation (see
[Branches the flow abandons](/guides/retries-timeouts-compensation/#branches-the-flow-abandons)).
With **`compensateAbandoned: true`** (default `false`, `END` only) the `END` also compensates what the
branches it cut short had completed *in time*: every compensable step that is not on the way to this
`END` and has a step after it that the `END` cancelled. The process is `COMPLETED` either way; the
compensations run after it as a cleanup.

```yaml
- { id: done, type: END, name: Done, compensateAbandoned: true, preconditionStepId: quick }
```

### An END that rolls back: `compensate` {#compensate}

With **`compensate: true`** (default `false`, `END` only) reaching the `END` **rolls the process back
on purpose**. It is for a business decision to undo — the guest cancelled — where nothing failed:

- what is still waiting or in flight is cancelled, as any `END` cancels it (a running child `PROCESS`
  is rolled back, not just cancelled);
- every compensable step that **completed** is compensated, newest first, exactly as in a
  [saga rollback](/guides/retries-timeouts-compensation/#compensation-saga-pattern) — a forEach's
  completed iterations once each, its failed ones not at all; work that completes after it was
  cancelled is undone too;
- the process ends **`COMPENSATED`** (`COMPENSATION_FAILED` if a compensation fails), also when there
  was nothing to undo. It is not counted as a failed process; the reason is on the process
  (`rollbackReason`) and in the `END`'s log.

In a child process, the parent's `PROCESS` step fails when the child ends `COMPENSATED` — the child did
not do its job — and the parent's own saga takes it from there. `compensate` cannot be combined with
`compensateAbandoned`: it already undoes every branch. The graph draws it with BPMN's compensation
marker (⏪).

```yaml
- id: cancelled-by-guest
  type: END
  name: Cancelled by the guest
  compensate: true
  preconditions:
    - { stepId: guest-decision, expression: "decision == 'cancel'" }
```

See [Compensation on a business decision](/guides/retries-timeouts-compensation/#compensation-on-a-business-decision).

---

## DYNAMIC

Dispatches a task to a worker like an [`ACTION`](#action), but the worker's reply may **inject new steps into the running process** — the steps, and their preconditions, that the worker decided are needed at runtime. This is how a workflow decides part of its own shape: a fan-out whose width is only known once the work starts, a plan a worker computes and then executes.

```json
{
  "id": "plan",
  "type": "DYNAMIC",
  "name": "Plan the work",
  "topic": "work",
  "preconditionStepId": "start"
}
```

**Required fields:** none beyond `id`, `type` and `name`. `topic` is optional and routes the task — same as `ACTION`.

The worker injects with `WorkerReply.inject(...)` / `injectAndComplete(...)` (message `StepsInjected`). Injection is **add-only**, the worker supplies each step's own preconditions (there is no default wiring — an unreachable injected step is a visible bug, not something the engine fixes up), and the engine validates the whole batch (unique ids, resolved references, no cycle, within the [step budget](/guides/dynamic-workflows/#runaway-guards)) and **fails the `DYNAMIC` step** if it is rejected. Only a `DYNAMIC` step may inject. See [Dynamic Workflows](/guides/dynamic-workflows/) for the full picture.

---

## LOCK

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/_VVlBSlAqD0" title="EventConductor deep dive · LOCK and UNLOCK: one at a time" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 20 (2:09) · English, with English and Spanish subtitles</p>
</div>

Acquire a named per-key lock, serializing every process **of the engine's shard** — or every critical section — that targets the same key (without [sharding](/guides/sharding/), every process): for example, all the processes touching one reservation. No worker is involved. The step completes the moment the process holds the lock; if another process holds it, this one parks the step in `WAITING_ON_LOCK` and is admitted **FIFO**, in arrival order, when the lock frees.

```json
{
  "id": "lock-booking",
  "type": "LOCK",
  "name": "Lock the booking",
  "lockName": "booking",
  "lockKey": "bookingId",
  "preconditionStepId": "start"
}
```

**Required fields:** `lockKey` — a JEXL expression over the process variables giving the key that is locked (e.g. `bookingId`); a definition with a `LOCK` or `UNLOCK` step without one is rejected at load. It is evaluated with the same context as `correlationExpression` (the variables, plus `businessKey` and `process`); a key that cannot be evaluated fails the step (`ERROR`), and so does one of more than 255 characters with `workflow.persistence=jpa`. An empty key is a key like any other: whoever has it waits for the same lock.

**Optional fields:** `lockName` — the lock domain (e.g. `"booking"`). Together with the key it names the lock: every step and process sharing the `(lockName, key)` pair is serialized against each other. Defaults to the definition's id, so give one name to steps of different definitions that must serialize together.

Semantics:

- **Reentrant.** A process taking a lock it already holds gets it again at once.
- **Released** by a matching [`UNLOCK`](#unlock) step, or — whatever happened in between — when the process reaches a terminal state (`COMPLETED`, `ERROR`, `CANCELLED`, `COMPENSATED` or `COMPENSATION_FAILED`), so a process that fails, or is cancelled, inside its critical section does not wedge the key. A failed process that has compensations to run keeps its locks until the rollback ends (`COMPENSATED` or `COMPENSATION_FAILED`): what the lock protects is still being undone, so the next process on the key only starts once it is. One with nothing to undo yet lets them go, also while a worker is still doing something for it (see below). With `processLock.holdOnError` (below), a failed process with no rollback to run keeps them too, until an operator settles it. A process that ends or fails while queued for a lock leaves the queue, unless it has compensations to run. A lease (`workflow.lock.lease-ms`) is the backstop for a lock nobody lets go. A process that still needs its lock keeps it, however long it takes; see [Serialization locks](/reference/configuration/#serialization-locks-workflowlock).
- **What is undone late is undone under the lock.** A step on a parallel branch can still be at its worker when the process fails. The failed process does not keep its locks for it, since the worker may never answer: **the next process may go in while that worker finishes**, and for that time two processes are at work on the key. When the work is reported done and has a compensation, the process takes the locks it was done under again — its `processLock`, and the `LOCK` sections the step is inside — as its flow does (at once those that start together, the others one after another), and then compensates it. While another process has one, it waits in the queue in `ERROR`, and its log says "The rollback waits for lock…". The same goes for work reported done once the rollback had ended (`COMPENSATED`) or the step had timed out. `processLock.holdOnError` keeps the next process out until an operator settles the failure, but only when the failed process has nothing to undo: one that rolls back lets its locks go when the rollback ends, also while a worker is still at work.
- **Several locks: take them in the same way everywhere.** `LOCK` steps that start together (parallel branches, with the same preconditions) are asked for at once, so processes that take the same ones do not wait for each other. One after another also works, as long as the order is always the same. In any other way two processes can each hold the lock the other waits for, and neither goes on until one is cancelled. So do not let one definition take two locks at once and another take them one by one, or in the opposite order; and inside one definition, do not put a `LOCK` after other steps of a branch while another branch takes a second lock.
- **One shard only.** Locks are kept in the shard's own database. In a [sharded](/guides/sharding/#what-is-counted-per-shard) fleet **two processes on two shards can hold the same lock at the same time**, and new processes are spread over the shards in turn, whatever their lock key. That goes for `processLock` too. The engine warns about it when it imports such a definition with sharding on, and at startup. When the exclusion has to hold for the whole fleet, take the lock outside the engine (a unique row or a lease in a database the work already uses), or run those workflows on an engine that is not sharded.
- **Always waits.** A `LOCK` step never refuses; to refuse a synchronous caller when the key is busy, use a process-level lock with `onLockBusy: FAIL` (below).

**Process-level lock.** To serialize *whole instances* of a definition rather than a section of them, declare `processLock` on the definition instead of steps: `"processLock": { "name": "booking", "key": "bookingId" }` (`key` required, `name` defaulting to the definition id). An instance that cannot take it makes no progress at all until it is admitted, and holds it until it ends. Like a `LOCK` step's, it excludes only the instances of its own shard. See [Synchronous Invocation — Locks](/guides/synchronous-invocation/#6-locks) for `onLockBusy`.

**Hold the lock while a failure waits for a person.** By default a process that fails (`ERROR`) lets its locks go,
and the next process for the key runs — on whatever the failed one left half done. With `holdOnError: true` it keeps
them, and the next one waits until an operator settles the failure:

```yaml
id: folio-posting
name: Post charges to a folio
processLock: { name: folio, key: folioId, holdOnError: true }
steps:
  - { id: start, type: START, name: Start }
  - { id: post, type: ACTION, name: Post the charges, topic: folio-posting, preconditionStepId: start }
  - { id: end, type: END, name: End, preconditionStepId: post }
```

| The operator… | The locks |
|---|---|
| retries the process (or the step, or from a step), or completes the failed step by hand | stay with it; it runs again under them and releases them when it ends |
| cancels it | are released, and the next process for the key is admitted |
| leaves it | stay held: the lease does not run out while the process waits in `ERROR` |

It covers every lock the process holds — the process lock and any `LOCK` it has not released. A process with a
rollback to run keeps its locks until the rollback ends, with or without it. A process the
[retention](/guides/operating-running-processes/) purges while in `ERROR` releases them.

---

## UNLOCK

Release a lock taken by a [`LOCK`](#lock) step, admitting the next waiter for that key. No worker; completes immediately.

```json
{
  "id": "unlock-booking",
  "type": "UNLOCK",
  "name": "Release the booking",
  "lockName": "booking",
  "lockKey": "bookingId",
  "preconditionStepId": "update-booking"
}
```

**Required fields:** `lockKey`, as for `LOCK`. **Optional fields:** `lockName` (default: the definition's id). Name the same pair as the `LOCK` it closes. Releasing a lock this process does not hold is a no-op. A lock belongs to the process, not to a branch: if two branches that run at once lock the same key, the first `UNLOCK` releases it for both. An `UNLOCK` is not required for correctness — the process releases everything it holds when it ends — but without one the key stays locked for the rest of the process.

---

## REPLY

The answer a process gives to whoever invoked it [synchronously](/guides/synchronous-invocation/). No worker: the step completes in the step-over that reaches it, recording the reply on the process in the same transaction, and the flow carries on. Before `END` it answers with the result; earlier, the caller gets its answer while the process continues.

```json
{
  "id": "confirm",
  "type": "REPLY",
  "name": "Booking confirmed",
  "replyVariables": ["bookingId", "confirmation"],
  "preconditionStepId": "charge"
}
```

**Optional fields** (at most one of the three): `replyVariables` — the reply is a JSON object with one member per listed variable; `replyExpression` — a JEXL expression whose value is the reply (e.g. `{'bookingId': bookingId, 'status': 'CONFIRMED'}`); `replyTemplate` — a [payload template](/guides/payload-templates/). Neither → `{}`.

Semantics:

- **At most one per run**, checked on import and by the Maven plugin: two `REPLY` steps must be separated by an exclusive split (different `CHOICE` branches, or a step's normal vs `onTimeoutStepId` route) that every way into both goes through. A `REPLY` cannot be a compensation step or be injected by a `DYNAMIC` step. At runtime the first reply stands.
- **Fail loud.** A reply that cannot be computed, or is larger than `workflow.sync.max-reply-bytes`, fails the step (`ERROR`), so the failure contract answers the caller instead.
- A process started asynchronously still records its reply.

---

## TRANSFORM

Computes process variables from the process's state, with no worker: the step completes in the step-over that reaches it, like `REPLY`. See [Transforming Data](/guides/transforming-data/).

```yaml
- id: shape
  type: TRANSFORM
  name: Prepare the summary
  preconditionStepId: fetch
  set:
    total: "${sum(items, i -> i.price * i.qty)}"
    title: "Order ${orderId} · ${formatDate(placedAt, 'dd MMM yyyy')}"
  unset: [rawResponse]
```

**Fields** (at least one): `set` — variable name → [payload template](/guides/payload-templates/), with the [function library](/guides/transforming-data/#the-function-library); `unset` — variables to remove, after `set`.

Semantics:

- **All or nothing.** Every value is rendered before any is written. A value that fails or renders to `null` fails the step (`ERROR`) and writes nothing. It is not retried automatically: fix the data and retry the step.
- Lists and maps are stored as JSON text, numbers and booleans as their text — as a worker's output would be.
- A variable whose text is a JSON object or array is read as that structure, as a step's `input` mapping reads it: `${booking.guest}` reads a field off a booking.
- Names are identifiers, not `__*`, `process`, `step`, `now` or `businessKey`; not both set and unset. No `forEach` (map over the list inside `set`). Checked on import and by the Maven plugin.

---

## PUBLISH_EVENT

Publish a domain event from the process's state, without a worker. See [Publishing Domain Events](/guides/publishing-events/).

```json
{ "id": "announce", "type": "PUBLISH_EVENT", "name": "Booking confirmed", "preconditionStepId": "confirm",
  "event": { "destination": "bookings", "type": "com.acme.booking.confirmed", "key": "${bookingId}",
             "payload": { "bookingId": "${bookingId}" } } }
```

**Required:** `event.destination` (a logical name mapped to a topic by `workflow.events.destinations`), `event.type`. **Optional:** `event.key` (template; default the business key, else the process id), one of `event.payload` (structured template) / `event.payloadTemplate` (text) / `event.payloadVariables`, `event.format` (`binary` default, `structured`, `plain`).

The engine renders and checks the event when the step starts — an unknown destination, a template that does not render or an oversized payload fails the step at once — and dispatches it to the built-in `publish-event@1` task (`worker-events`; the event travels in task variable `__event`), whose request rides the outbox with the step's state. The task sends the event to its destination and completes the step: embedded, it runs in the engine's pod; in kafka mode it is on topic `event-publications`, served by the orchestrator itself (a step's `topic` overrides). At-least-once, `id` = the step execution id, stable across redeliveries; the step completes after the event was sent. Timeouts (`workflow.default-step-timeout-ms` too), retries and incidents work as for `ACTION`; the task fails with `EVENT_DESTINATION` (the destination has no topic in the worker's configuration — final), `EVENT_IO` (the broker refused it — retried) or `EVENT_REQUEST` (a malformed task — final).

**Waiting for the answer: `awaitReply`.** With an `awaitReply` block the step is a request that waits for its reply — asynchronous request/response in one step, with no reply lost however fast it comes back:

```yaml
- id: ask-quote
  type: PUBLISH_EVENT
  name: Ask for a quote
  preconditionStepId: start
  timeout: PT5M                       # bounds request + reply
  retries: 0
  onTimeoutStepId: no-quote
  event: { destination: quote-requests, type: com.acme.quote.requested, key: "${process.businessKey}",
           payload: { requestId: "${process.businessKey}", item: "${item}" } }
  awaitReply:
    messageName: quote-ready          # the message that is the reply
    correlationExpression: businessKey
    onEvent:                          # optional: the reply comes as a domain event
      destination: quote-replies
      type: com.acme.quote.ready
      correlationKey: "${data.requestId}"
      variables: { price: "${data.price}" }
```

`awaitReply` takes the fields of a [`WAIT_FOR_MESSAGE`](#wait_for_message) — `messageName` and `correlationExpression` (both required) and an optional `onEvent` — with the same meaning. Written on the step itself, outside `awaitReply`, `messageName` and `correlationExpression` are ignored (as they always were) and the import and the Maven plugin warn about them. The wait is armed in the transaction that dispatches the task, so the event cannot leave before the step is waiting for its answer. The step stays `PENDING` after publishing (the worker's report leaves it waiting, as for an `HTTP_CALL`) and completes when the reply is correlated, its variables merged into the process. `timeout`, `deadline`, `retries` and `onTimeoutStepId` bound the whole exchange; a retry publishes the request again — as a new event, `id` = `<step execution id>-<attempt>` — and waits again. See [Asynchronous Request/Response](/guides/request-response/#b-ec-asks-and-waits).

---

## HTTP_CALL

Call an HTTP endpoint and map the response into variables, without writing a worker. See [HTTP Calls](/guides/http-calls/).

```json
{ "id": "charge", "type": "HTTP_CALL", "name": "Charge", "preconditionStepId": "book", "retries": 2,
  "http": { "connection": "payments", "method": "POST", "path": "/charges/${bookingId}",
            "body": { "amount": "${amount * 1}" }, "output": { "chargeId": "body.id" } } }
```

**Required:** `http` with exactly one of `connection` (+ optional `path`) and `url`. **Optional:** `method` (default `GET`), `query`, `headers`, `body` / `bodyTemplate`, `successStatus` (default 2xx), `output` (variable ← JEXL over `{status, headers, body}`), `auth` (a profile name, or inline with `${secret:NAME}` credentials only), `retryOn` (default `[5xx, io]` — a 4xx is not retried).

Rendered by the engine and executed by the built-in `http-call@1` task (`worker-http`): embedded in the engine's pod, or on topic `http-calls` in kafka mode — served by the orchestrator itself, or by the optional `http-worker-standalone-app`. Timeouts, retries, compensation and cancellation work as for `ACTION`.

**Waiting for a callback: `awaitReply`.** When the HTTP response only acknowledges the request and the answer comes later — a webhook, a callback, an event — give the step an `awaitReply` (the fields of a [`WAIT_FOR_MESSAGE`](#wait_for_message), as on [`PUBLISH_EVENT`](#publish_event)):

```yaml
- id: ask-quote
  type: HTTP_CALL
  name: Ask for a quote
  preconditionStepId: start
  timeout: PT5M
  onTimeoutStepId: no-quote
  http: { connection: pricing, method: POST, path: /quotes,
          body: { requestId: "${process.businessKey}", item: "${item}" }, output: { ticket: "body.ticket" } }
  awaitReply: { messageName: quote-ready, correlationExpression: businessKey }
```

The wait is armed before the HTTP task is dispatched, so a callback the remote system sends before (or instead of waiting for) its own response is never lost. The step completes when the reply is correlated:

- **Response first, then reply**: the 2xx response is recorded — `output` mapped into the process — and the step keeps waiting (`PENDING`, under the same `timeout`). The reply completes it.
- **Reply first, then response**: the reply completes the step; the response that comes after finds it complete and is ignored, `output` included. Do not rely on `output` in successors: correlate on an id you send, and carry what you need in the reply.
- **A failed request** (non-2xx, I/O error, before any reply) fails the step as any `HTTP_CALL` fails: `retries` send the request again — with the same `Idempotency-Key` — and re-arm the wait. A reply that arrives while the step waits out its backoff matches nothing.
- The worker's `RUNNING` progress report leaves the step `PENDING`: `timeout` bounds the request and the reply together — and `workflow.default-step-timeout-ms`, when set, applies to an `HTTP_CALL` without a `timeout` whether or not it awaits a reply, so give one that awaits a slow reply a `timeout` of its own.

---

## LLM_CALL

Ask a language model a question built from the process's data and map its answer — text, or JSON valid against a schema — into variables, without writing a worker. See [LLM Calls](/guides/llm-calls/).

```json
{ "id": "triage", "type": "LLM_CALL", "name": "Triage", "preconditionStepId": "log", "retries": 2,
  "llm": { "connection": "claude", "system": "You triage hotel guest complaints.",
           "prompt": "${guestName} wrote: ${complaint}",
           "responseSchema": { "type": "object", "required": ["category"],
                               "properties": { "category": { "enum": ["room", "billing", "staff", "other"] } } },
           "output": { "category": "json.category" }, "usageVariable": "triageUsage" } }
```

**Required:** `llm` with `connection` (a `workflow.llm.connections.<name>`), `prompt` (text template), and one of `output` / `outputVariable`. **Optional:** `model` (overrides the connection's), `system` (text template), `temperature` (0–2, sent only when set), `maxTokens`, `responseSchema` (JSON Schema — the answer is parsed and validated; an invalid one fails with `LLM_INVALID_OUTPUT`, retried), `output` (variable ← JEXL over `{text, json, usage, model, finishReason}`), `outputVariable` (the text, or the JSON document), `usageVariable` (`{model, inputTokens, outputTokens, totalTokens}`), `allowSensitiveVariables` (`true` to let `system`/`prompt` read the definition's [sensitive variables](/guides/sensitive-data-and-encryption/) — without it a prompt naming one is refused at load, and they are left out of the prompt's context). No key or `${secret:…}` in the block: keys are the connection's configuration.

Rendered by the engine and executed by the built-in `llm-call@1` task (`worker-llm`, on Spring AI: Anthropic and OpenAI-compatible providers): embedded in the engine's pod, or on topic `llm-calls` in kafka mode — served by the orchestrator itself, or by the optional `llm-worker-standalone-app`. Timeouts, retries, compensation and cancellation work as for `ACTION`; a provider 4xx (bad request, bad key) is final, 429/5xx/timeouts are retried.

---

## AGENT

Invokes an agent **published in the IA catalogue** — its system prompt, model, allowed MCP servers, RAG sources,
peers and JSON output schema are the catalogue's — and gives it a task and explicit input. The engine checks the
reference against the catalogue when the definition is imported; the agent runtime runs it.

```yaml
- id: assess
  type: AGENT
  name: Assess the claim
  preconditionStepId: start
  timeout: 300000
  retries: 0
  agent:
    ref: claims-assessor
    taskPrompt: "Assess claim ${claimId} against the policy."
    input: { claimId: "${claimId}", amount: "${amount}" }
    mcp: [crm]
    outputVariable: assessment
```

**Required:** `agent` with `ref` (a published agent) and `outputVariable` (the variable its JSON result is written
to). **Optional:** `taskPrompt` (text template), `input` (a template of any shape; absent is `{}`), `mcp` / `rag` /
`peers` (absent inherits the agent's, `[]` disables, a list can only narrow what the agent publishes),
`allowSensitiveVariables` (`true` to let `taskPrompt` and `input` read the definition's
[sensitive variables](/guides/sensitive-data-and-encryption/) — without it such a definition is refused at load).
`retries` must be `0` (an agent failure is final; restarting the process starts a new invocation); `timeout`
defaults to five minutes. No model, key or credential in the block.

Dispatched as task `run-agent@1` on topic `agent-calls`, with one variable, `__agent` (the rendered request), and an
`invocationId` every reply and cancellation is correlated with. The result must be exactly the `outputVariable`, as
valid JSON; read it with `json:parse(assessment).decision`. When the outcome of an effect is uncertain — the runtime
asks for a review, the step times out, the process is cancelled while it runs — the step is `REVIEW_REQUIRED` and
the process `PAUSED` until the runtime reconciles it. Works with `forEach` (one invocation per item). See
[Agents in workflows](/guides/workflow-agents/).

---

## AGENT_CALL (removed)

`AGENT_CALL` (added in 2.32.0) was removed in 2.34.0. A definition that still declares a step of this type
fails to load — in the engine and in the Maven plugin — with: *AGENT_CALL was removed in 2.34.0; use the AGENT
step (agents from the IA catalogue)*. Agents are published in the IA catalogue and run by the IA runtime
through the [`AGENT`](#agent) step.

A process started before the upgrade that reaches an `AGENT_CALL` step (or has one running) fails that step,
final, with error code `STEP_TYPE_REMOVED` in its log: no retry is spent on it, the saga compensates as for any
failed step, and the process ends `ERROR`. To carry such a process on, [migrate it](/guides/migrating-running-processes/)
to a version of its definition that replaces the step, then retry it.

---

## CONTINUE_AS_NEW

Ends this run — `COMPLETED`, outcome `continued`, other branches cancelled as an `END` does — and starts a fresh
run of the same definition with the same business key and the variables it carries, the two linked
(`continuedFrom` / `continuedAs`). Keeps the history of entity- and subscription-style processes bounded. See
[Long-running processes](/guides/long-running-processes/).

```json
{ "id": "next-month", "type": "CONTINUE_AS_NEW", "name": "Next month", "preconditionStepId": "bill",
  "continueAsNew": { "version": "latest", "variables": { "customerId": "${customerId}", "month": "${month * 1 + 1}" } } }
```

**Optional:** `continueAsNew.version` — `same` (default: the snapshot this run runs) or `latest`;
`continueAsNew.variables` — absent: every variable; a list of names; or a map of name → template over the
process. No step may follow it; no `forEach`, `repeat` or `loopBack`. A child process that continues keeps its
parent step waiting until the last run of the chain ends.

---

## Common fields (all step types)

| Field | Type | Default | Description |
|---|---|---|---|
| `id` | string | — | Unique identifier within the workflow |
| `type` | enum | — | Step type (see above) |
| `name` | string | — | Human-readable name |
| `description` | string | — | Optional description |
| `preconditionStepId` | string | — | Single step that must complete before this one starts |
| `preconditionStepIds` | string[] | — | Steps that must **all** complete before this one starts; takes precedence over the singular `preconditionStepId` when non-empty |
| `preconditionExpression` | string | — | JEXL expression; step skipped if evaluates to `false` |
| `parallel` | boolean | `false` | **Deprecated and ignored** — every eligible step runs concurrently; kept only so old files keep deserializing |
| `outputVariables` | string[] | — | PROCESS: child variables copied back into the parent on completion; empty/absent = none. Any step: the names `sensitiveOutputs` marks sensitive |
| `input` | map | — | ACTION, USER_TASK, RULE, PROCESS: what the step receives, name → [template](/guides/payload-templates/); present = **only** these (the worker, form, rule or child gets nothing else). See [Step Inputs and Outputs](/guides/step-inputs-and-outputs/) |
| `output` | map | — | ACTION, USER_TASK, RULE, PROCESS: what reaches the process, name → JEXL expression over what the step returned (`result`); present = **only** these are written. Not together with `outputVariables` |
| `steps` | step[] | — | PROCESS: the child workflow in line, instead of `childWorkflowDefinitionId` (exactly one of the two). See [Inline body](#inline-body) |
| `sensitiveOutputs` | boolean | — | `true`: this step's `outputVariables` are [sensitive](/guides/sensitive-data-and-encryption/) — encrypted at rest and in transit, masked in the console, REST and MCP. Requires `outputVariables` (or `output`, whose keys it covers). Part of the version |
| `timeout` | integer (ms) | `0` | Max execution time; `0` = no timeout |
| `retries` | integer | `0` | Auto-retry attempts on ERROR or TIMEOUT |
| `compensable` | boolean | `false` | Trigger compensation step on failure |
| `compensationStepId` | string | — | Step to run as compensation. **Required when `compensable: true`** (enforced by the JSON schema) |
| `onTimeoutStepId` | string | — | Step to route to when this step times out (after `retries` are exhausted) instead of failing the process — the step's own on-timeout branch. See [On-timeout routing](/guides/retries-timeouts-compensation/#on-timeout-routing) |
| `group` | string | — | The step group (top-level `groups`) this step belongs to: the group's steps fail, are compensated and route on as one. See [Step groups](/guides/retries-timeouts-compensation/#step-groups-handle-a-failure-in-one-part-of-the-flow) |
| `onErrorStepId` | string | — | Compensation steps only: the step to run if this compensation fails for good (no preconditions of its own); once it completes the rollback goes on. See [When a compensation fails](/guides/retries-timeouts-compensation/#when-a-compensation-fails-onerrorstepid) |
| `deadline` | moment | — | ACTION, USER_TASK, RULE, WAIT_FOR_MESSAGE, PROCESS, HTTP_CALL, LLM_CALL, and a PUBLISH_EVENT with `awaitReply`: a moment (`{date, offset, at, zone}` from the process's data) by which the step must have finished. Reaching it is a timeout that retries do not extend; with `timeout` too, the earlier wins; it follows the variables. See [Scheduling and Deadlines](/guides/scheduling-and-deadlines/) |
| `awaitReply` | object | — | HTTP_CALL and PUBLISH_EVENT only: `{messageName, correlationExpression, onEvent?}` — the reply the step waits for after sending its request, armed in the same transaction that sends it. See [PUBLISH_EVENT](#publish_event) and [HTTP_CALL](#http_call) |
| `onEvent` | object | — | WAIT_FOR_MESSAGE only: `{destination, type, correlationKey?, filter?, variables?}` — a domain event that becomes the step's message. See [Starting on and waiting for domain events](/guides/domain-event-triggers/) |
| `maxSuccessfulExecutions` | integer | `0` | Cap on how many times this step may successfully run within one process instance (backstop against runaway loops). `0` inherits the workflow-level `defaultMaxStepExecutions`; both `0` = only the loop's own `maxIterations` and `workflow.loops.max-iterations` bound it. Enforced when a `repeat` or `loopBack` would run the step again: the step fails instead |
| `forEach` | object | — | ACTION, USER_TASK, PROCESS, HTTP_CALL, LLM_CALL, RULE: run the step once per item — `{items, as?, indexAs?, mode?, maxConcurrency?, output?, outputElement?, completion?, onIterationFailure?, label?}`. See [Loops and Multi-Instance](/guides/loops-and-multi-instance/#foreach--once-per-item) |
| `repeat` | object | — | Same types: run the step again until a condition holds — `{until, maxIterations, delay?}`. See [repeat](/guides/loops-and-multi-instance/#repeat--one-step-until-a-condition) |
| `priority` | integer | `50` | ACTION, HTTP_CALL, LLM_CALL, RULE: 0–100, higher first. Honoured by the HTTP worker queue, the embedded worker pool and the rate-limit queue; a Kafka topic keeps its own order. See [Flow control](/guides/flow-control/#task-priority) |
| `loopBack` | object | — | Any step but START/END/REPLY: when it completes and `while` holds, run every step from `to` to here again — `{to, while?, maxIterations, delay?}`. See [loopBack](/guides/loops-and-multi-instance/#loopback--run-a-section-again) |
