---
title: AI Usage and Cost
description: Token and cost accounting for LLM_CALL, AGENT and any worker that calls a model — per step attempt, per process and per definition, in the console, over REST/MCP, in Micrometer and on the trace.
---

Every step that calls a model — an [`LLM_CALL`](/guides/llm-calls/), an [`AGENT`](/guides/workflow-agents/), or an
`ACTION` whose worker calls one itself — can report what it spent. The engine keeps it in an **AI usage
ledger**: one record per step attempt and model, with the tokens and, when it can be priced, the cost. Without
writing any code you can then answer *how much did this process cost?*, *which definition spends the most?* and
*what did the retries of that flaky prompt cost us?*

EventConductor accounts for AI work; it does not govern it. Model catalogues, keys, budgets and quotas belong to
the platform that runs your models (an AI control plane such as ai-baton) — the engine records what its
processes spent and exposes it.

## What is recorded

| | |
|---|---|
| **Where** | process, definition, step, step type, step execution, attempt |
| **What** | provider, model |
| **How much** | input, output, total and cached input tokens |
| **For how much** | cost and currency — stated by the reporter, or priced by the engine's price table |
| **How it ended** | the status the attempt reported (`COMPLETED`, `ERROR`…) |

- **Failed attempts count.** An `LLM_CALL` whose answer did not match its `responseSchema` still paid for the
  answer; its retry is a second record.
- **Late answers count.** A reply the engine drops — the step had already timed out, or the attempt was abandoned
  by a restart — still spent real tokens; it is recorded with its own attempt number, though nothing else of it
  is applied.
- **Redelivery does not.** A record's id is `<stepExecutionId>:<attempt>:<index>`, so a reply delivered twice
  is counted once (and metered once).
- Retention purges the records with their process.

## Who reports it

`LLM_CALL` reports its usage on every call — nothing to configure. The `usageVariable` of the step is unchanged and
still optional; it is for a flow that wants to *read* its own usage.

Any other worker reports usage in the reserved reply variable **`__usage`**, with a completion or with a
failure. It is one object or a list of them (one per model the attempt used); every field is optional:

```json
{
  "__usage": [
    { "provider": "anthropic", "model": "claude-sonnet-5-5",
      "inputTokens": 1830, "outputTokens": 412, "cachedInputTokens": 1200,
      "cost": 0.0117, "currency": "USD" }
  ]
}
```

The engine takes `__usage` off the reply before anything else: it never becomes a process variable, and an
`AGENT` may send it next to its declared `outputVariable`. An entry with no token count and no cost is ignored.

From a Java worker, return it with the outputs — and to report it with a failure, attach it to the `TaskFailure`:

```java
throw new TaskFailure("ANSWER_INVALID", "the model did not answer the question", true)
        .reporting(Map.of("__usage", List.of(Map.of(
                "provider", "anthropic", "model", model, "inputTokens", in, "outputTokens", out))));
```

An **agent runtime** serving `agent-calls` sends `__usage` on each reply for an invocation with what the
attempt used *since its previous reply* (so a checkpointing long-running agent is not counted twice), and the
`cost` when it knows the negotiated price.

## Pricing

A reporter that states `cost` (and `currency`) is recorded as is (`costSource: REPORTED`). Otherwise the engine
prices the tokens from its price table, per million tokens; the longest model-name prefix wins, so one entry covers
a model's dated snapshots:

```yaml
workflow:
  ai:
    pricing:
      currency: USD                  # default USD
      models:
        - model: claude-sonnet-5-5
          input: 3.00
          output: 15.00
          cached-input: 0.30         # optional; defaults to input
        - model: claude-haiku-5-5
          input: 1.00
          output: 5.00
```

Usage the table does not cover is recorded without a cost; its tokens still count. The table is empty by default.

## Where to see it

**Console.** The process page has an **AI usage** tab — the process total first, then one line per step
attempt and model. It appears once the process has used a model.

**REST.**

- `GET /workflow/api/processes/{id}/ai-usage` — totals (calls, tokens, cost per currency), the breakdown per
  model, and every record.
- `GET /workflow/api/ai-usage/summary?workflowDefinitionId=&from=&to=` — tokens and cost per definition, model
  and currency, of the usage recorded in `[from, to)` (ISO local date-times, both optional).

Same access rules as the rest of the API; with flow authorization, the process must be readable and the summary
leaves out the definitions the caller may not read.

**MCP.** `getProcessAiUsage(processId)` and `getAiUsageSummary(workflowDefinitionId, lastDays)`.

**Micrometer.**

| Metric | Prometheus | Tags |
|---|---|---|
| Counter `eventconductor.ai.tokens` | `eventconductor_ai_tokens_total` | `workflowDefinitionId`, `stepType`, `model`, `type` (`input` \| `output`) |
| Counter `eventconductor.ai.cost` | `eventconductor_ai_cost_total` | `workflowDefinitionId`, `model`, `currency` |

So "cost per definition per day" is `sum by (workflowDefinitionId, currency) (increase(eventconductor_ai_cost_total[1d]))`.
Unlike `eventconductor.llm.tokens` (which `worker-llm` emits wherever it runs), these are emitted by the engine
once per ledger record, for every step type and every worker.

**OpenTelemetry.** The span of a step that used models carries the GenAI semantic-convention attributes, summed
over its attempts: `gen_ai.operation.name` (`chat`, or `invoke_agent` for an `AGENT`), `gen_ai.provider.name`,
`gen_ai.request.model`, `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens` — plus
`eventconductor.ai.cost` and `eventconductor.ai.currency`.

## In tests

The test kit's `LlmStub` reports the usage you give it, and the runtime reads the ledger back:

```java
runtime.whenLlmCall("triage").withUsage(1200, 300).thenAnswer("{\"category\":\"noise\"}");
var process = runtime.start("triage", "llm-usage", Map.of("guest", "Cy", "complaint", "noise"));

assertThat(runtime.aiUsage(process).totals().totalTokens()).isEqualTo(1500);
```

## A definition that uses it

Nothing in a definition changes; the accounting is automatic. A flow that wants to act on its own spending reads
the step's usage through `usageVariable` or `output` (`usage.totalTokens`) — here, an expensive triage goes to a
person:

```yaml
id: triage-budget
name: Triage, reviewing expensive answers
version: 1
steps:
  - id: start
    type: START
    name: Start
  - id: triage
    type: LLM_CALL
    name: Triage the complaint
    preconditionStepId: start
    llm:
      connection: claude
      prompt: "Classify this complaint: ${complaint}"
      outputVariable: category
      output:
        triageTokens: "usage.totalTokens"
  - id: expensive
    type: CHOICE
    name: Expensive?
    preconditionStepId: triage
  - id: review
    type: USER_TASK
    name: Review an expensive triage
    formId: triage-review
    preconditions:
      - stepId: expensive
        expression: "triageTokens > 4000"
  - id: accept
    type: ACTION
    name: Accept the triage
    topic: triage-accepted
    preconditions:
      - stepId: expensive
  - id: done
    type: JOIN
    name: Done
    joinType: XOR
    preconditionStepIds: [ review, accept ]
  - id: end
    type: END
    name: End
    preconditionStepId: done
```
