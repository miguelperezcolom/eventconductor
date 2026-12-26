---
title: Step Inputs and Outputs
description: Say exactly what a worker, a form, a rule or a child process receives (input) and what reaches the process when it completes (output), in the same reference language as every template.
---

By default a step that does work sees the whole process and writes back everything it returns: an `ACTION`'s worker receives every process variable, a `USER_TASK`'s form every variable, a `PROCESS` child is started with all of its parent's, and whatever comes back is written onto the process. That is simple, and it is also how a card number ends up in a worker that only needed an amount, how a worker's scratch values overwrite a variable of the same name, and how a child becomes coupled to every name its parent happens to use.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/EwAWPZkSWCc" title="EventConductor deep dive · Inputs and outputs: what a step reads, what it writes" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 1 (1:34) · English, with English and Spanish subtitles</p>
</div>

`input` and `output` let a step say it exactly — the same idea as Camunda's input/output mappings, in EventConductor's own [template language](/guides/payload-templates/):

```yaml
- id: charge
  type: ACTION
  name: Charge the guest
  topic: payments
  input:                                    # what the worker receives — this and nothing else
    amount: "${booking.total}"              # a number stays a number
    currency: EUR                           # a constant
    reference: "Booking ${businessKey}"     # interpolated text
  output:                                   # what reaches the process — this and nothing else
    chargeId: "id"                          # each ← an expression over what the worker returned
    chargedAt: "now"
    summary: "{'id': id, 'amount': result.amount}"
```

Both are optional and independent. Absent, the step behaves as it always has.

| Step type | `input` reaches | `output` reads |
|---|---|---|
| `ACTION` | the worker (embedded, Kafka or [HTTP](/guides/http-workers/)) | the variables the worker returned |
| `USER_TASK` | the form (pre-filled values) | the values submitted |
| `RULE` | the rule | the rule's outputs |
| `PROCESS` | the child process, as its starting variables | **all** of the child's variables when it completes |

`HTTP_CALL` and connector steps already map with `http.input` / `http.output`, `LLM_CALL` with `llm.output`, `AGENT` with `agent.input` and `agent.outputVariable`: a step-level `input`/`output` on those is refused at import, pointing at their own block.

## Input

A map of variable name → [structured template](/guides/payload-templates/#structured-templates--json-with-typed-leaves), rendered every time the step is dispatched (a retry renders it again, from the process as it stands then):

- A value that is **exactly one** `${…}` keeps the value's type: `"${booking.total}"` is `120`, `"${booking}"` is the booking object, `"${items.size() > 3}"` is `true`.
- Text around expressions makes a string: `"Booking ${businessKey}"`.
- Anything that is not a string is a constant, and may be structure: `limits: { daily: 500, currency: EUR }`.
- `$${` is a literal `${`.
- **Fields of a JSON variable** are read directly: if `booking` holds `{"total": 120, "guest": "Ada"}`, `${booking.total}` is `120`. (Elsewhere in a definition, a variable holding JSON is read as structure only in a whole-value leaf; use `json:parse(booking).total` there.) A variable is JSON when **all** of its text is one object or array: `[4711] Login fails on Safari` and `[ ] buy milk` are text, and reach the step as they are.
- Inside a `forEach`, each iteration's input reads its own item and index: `number: "${room.number}"`.

The step receives these variables **and no other**. What is sent is stored as any variable is: text as is, numbers (without an exponent) and booleans as their text, structure as JSON. A value that renders to `null` fails the step before anything is dispatched — write `"${note ?? ''}"` for an optional one.

## Output

A map of process variable name → JEXL **expression** (not a template: no `${ }`, as in `http.output`), evaluated when the step completes. An expression reads:

| name | value |
|---|---|
| each variable the step returned | its value, a JSON object or array read as structure |
| `result` | everything the step returned, as one map — `result.amount`, `result['line-items']` |
| each process variable | its value, a JSON object or array read as structure (a returned variable of the same name wins; use `result.x` to be explicit) |
| `process`, `step`, `now`, `businessKey` | as in [every template](/guides/payload-templates/#what-an-expression-sees) |

Exactly the mapped variables are written to the process; nothing else the step returned is. An expression that fails, or evaluates to `null`, fails the step for good (a retry would get the same reply) and writes nothing.

`output` replaces `outputVariables`: declare one or the other. For a `PROCESS`, `outputVariables: [total]` is the same as `output: { total: "total" }`, and `output` can also rename and compute: `confirmation: "'CONF-' + code"`.

A forEach iteration's output is mapped per iteration, before the forEach's own `output` collects it. A step an operator completes by hand from the console writes the variables the operator enters, unmapped.

## Sensitive variables

- An input that reads a [sensitive variable](/guides/sensitive-data-and-encryption/) must be named by a sensitive pattern — `cardNumber: "${cardNumber}"` is fine, `pan: "${cardNumber}"` is refused at import — so the value stays sealed in the task, at rest and in transit, under its new name.
- `sensitiveOutputs: true` covers the keys of `output` exactly as it covers `outputVariables`.

## Validation

At build time ([Maven plugin](/reference/maven-plugin/)) and on import, with the same rules on both sides:

- `input` / `output` only on `ACTION`, `USER_TASK`, `RULE`, `PROCESS`.
- Names are variable names (`[A-Za-z_][A-Za-z0-9_]*`), not starting with `__`, not `process`, `step`, `now` or `businessKey`, and not `formId` (`USER_TASK`) or `ruleId` (`RULE`), which the engine adds itself.
- Every input template and every output expression must parse; an output written as a template (`"${id}"`) is refused with the expression to write instead.
- `output` with `outputVariables` is refused; so is an empty `output`.

## In the editor

The properties panel of those four step types has **Input** and **Output → process variables** tables: a new input defaults to `${name}`, the variable picker offers the process variables and the context names (`businessKey`, `now`, `process.id`, `step.id`…), and an output written as a template is flagged. The plain HTTP call's **Body** accepts a bare `${…}` as a value — `{"amount": ${total}}` — which is stored quoted and keeps its type when rendered.

## Design notes

**One reference language.** Templates (`${…}`, typed whole values, `$${` escape) and expressions (bare JEXL) were already the language of HTTP bodies, event payloads, replies and `TRANSFORM`; mappings use them unchanged, so there is nothing new to learn and the same sandbox, function library and import-time checks apply. Input values are templates because they build values; output values are expressions because they pick from a result — the same split as `http.input` / `http.output`.

**Opt-in and exclusive.** Absent means today's behaviour, so every existing definition runs unchanged and hashes into the same version. Present means *only*: a partial mapping that still let everything else through would protect nothing.

**Fail loud.** A value that renders to `null` fails the step rather than being dropped, as a `TRANSFORM` does: a mapping that silently sends less is a step that silently does something else.

**Left out, on purpose.**
- *Reading another step's output by step id* (`${steps.charge.output.id}`): an output mapping that names the variable does the same, keeps the process the single source of truth, and survives retries, loops and migrations without a second history to keep consistent.
- *Structured reading of JSON variables in every template*: mappings read `booking.total` directly; changing it for existing templates could alter what a definition already sends, so it stays a separate decision.
- *Mapping on manual completions*: an operator completing a step enters process variables directly.
