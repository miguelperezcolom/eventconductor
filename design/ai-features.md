# AI features for EventConductor — design notes

> Status: **PROPOSED (2026-12-03)**. Phase 1 (token/cost accounting) is implemented on
> `feat/ai-token-cost-accounting`; the rest is the recommendation and phasing for the next releases.

## 0. Position: EC orchestrates AI work, it does not govern AI

EventConductor stays a **generic orchestration engine**. AI *governance* — the catalogue of models and
keys, RAG stores, agent definitions, guardrails, budgets, A2A and GitOps of those assets — lives in
**ai-baton** (the control plane + agent runtime that serves EC's `AGENT` contract `run-agent@1` on
`agent-calls`). EC's job is what it already does well for any other kind of work:

- run AI steps durably (timeouts, retries, compensation, human review, forEach fan-out, rate limits);
- **account** for them (tokens, cost, latency, outcome) per step and per process, the same way it
  meters every other step;
- make AI results **checkable** inside a flow (evaluation scores a guard can read);
- ship **templates** for the recurring AI processes (ingestion, promotion, feedback loops) built from
  the existing step types, not new core concepts.

Rule of thumb for every feature below: if it needs to know *which* models exist, what they cost to a
contract, or *who* may use them, it belongs to Baton (or to the worker's configuration); if it needs to
know *what a process did and when*, it belongs to EC.

| Capability | Where | Phase | Shape |
|---|---|---|---|
| Token/cost accounting on `LLM_CALL` / `AGENT` (and any worker) | EC core | **1 — this PR** | usage ledger + API + console + metrics + `gen_ai.*` span attributes |
| Evaluation | EC built-in task + template | 2 | `eval@1` built-in task served by `worker-llm`; scores into variables, guards read them |
| RAG ingestion | EC built-in task delegating to Baton + template | 3 | `rag-ingest@1` = `HTTP_CALL`-like task against the Baton RAG API; `forEach` template |
| MLOps (promotion, retrain/reindex, feedback) | **docs/templates only** | 2–4 | definitions built from `USER_TASK`, `CHOICE`, `TIMER`, triggers, compensation |
| Budgets / quotas / model routing | **Baton** | — | EC exposes the data (ledger, metrics); Baton enforces |

---

## 1. Token / cost accounting (phase 1 — implemented)

### 1.1 Goal

Answer, without custom code: *how many tokens, and how much money, did this process / this step / this
definition / this model spend?* — on the process page, over REST/MCP, in Prometheus, and on the trace.

Today an `LLM_CALL` can write `{model, inputTokens, outputTokens, totalTokens}` into a variable
(`usageVariable`) and `worker-llm` meters tokens per call; nothing aggregates per process, nothing
prices, `AGENT` reports nothing, and the numbers vanish if the author did not ask for the variable.

### 1.2 Transport: the reserved `__usage` reply variable

A worker reports what it spent in a reserved variable **`__usage`** on its reply — with `COMPLETED`
*and* with `ERROR` (an invalid structured answer still cost tokens). The engine takes it **off** the
reply before the variables reach the process (it is never a process variable, never shown as one, never
counted against an agent's "exactly its outputVariable" rule) and records it in a usage ledger.

```json
{ "__usage": [
  { "provider": "anthropic", "model": "claude-sonnet-5-5",
    "inputTokens": 1830, "outputTokens": 412, "cachedInputTokens": 1200,
    "cost": 0.0117, "currency": "USD" }
] }
```

- One object or an array of them (an agent calls several models; each entry is one model's total for
  the attempt). Every field is optional except that an entry with no token count and no cost is ignored.
- `cost`/`currency` are optional: a reporter that knows the negotiated price (Baton) states it — it is
  recorded as `REPORTED`; otherwise the engine prices the tokens from its price table (`PRICE_TABLE`); if
  neither applies the cost is left empty — tokens are still recorded.
- **Generic**: any worker may report usage — an `ACTION` worker that calls a model itself gets the same
  accounting. `LLM_CALL` (built-in `llm-call@1`) always reports it; the `AGENT` runtime (Baton) is asked to.
- Workers built on `worker-api` report usage on a failure with
  `new TaskFailure(code, reason, retryable).reporting(Map.of("__usage", …))`.

Why a reply variable and not a new field on `TaskStatusChanged`: it works unchanged over every
transport (embedded, Kafka, HTTP workers, the Python SDK, the test kit), old engines simply merge an
extra variable nobody reads, and old workers simply report nothing.

### 1.3 Ledger

A new append-only table **`ai_usage_record`** (memory and JPA implementations; Flyway `V63`), one row
per (step execution, dispatch attempt, entry):

| column | |
|---|---|
| `id` | `<stepExecutionId>:<attempt>:<index>` — deterministic, so a redelivered reply does not count twice |
| `process_id`, `workflow_definition_id`, `step_execution_id`, `step_id`, `step_type` | where |
| `attempt` | the dispatch the reply was about (retries are separate rows) |
| `outcome` | the reported status (`COMPLETED`, `ERROR`, …) |
| `provider`, `model` | what |
| `input_tokens`, `output_tokens`, `total_tokens`, `cached_input_tokens` | how much |
| `cost`, `currency`, `cost_source` (`REPORTED` / `PRICE_TABLE`) | for how much |
| `recorded_at` | when |

Decisions:

- **A separate table, not columns on `step_execution_entity`**: one step execution has many attempts and
  an agent many models; the step row stays untouched (no constructor/migration churn on the hottest
  table); rolling-upgrade safe (a new table only).
- **Late replies are counted.** A reply the engine drops as stale (an abandoned attempt, a step already
  timed out) still spent real money; it is recorded (with its own attempt number) even though its
  variables are not applied. Only replies for an unknown step execution, or an agent reply with the
  wrong invocation id, are not recorded.
- **Process totals are computed, not stored** (sum over the ledger) — no second write per report, no
  drift. Retention purges the rows with the process.
- Sub-processes: phase 1 reports a process's own steps; `includeChildren` roll-up is a follow-up (§1.8).

### 1.4 Pricing

```yaml
workflow:
  ai:
    pricing:
      currency: USD                      # default USD
      models:                            # per million tokens; longest model-name prefix wins
        - model: claude-sonnet-5-5
          input: 3.00
          output: 15.00
          cached-input: 0.30             # optional; default = input
        - model: claude-haiku-5-5
          input: 1.00
          output: 5.00
```

A list rather than a map so that model names with dots (`gpt-4.1`) need no bracket escaping. Prefix
matching lets one entry cover dated snapshots (`claude-sonnet-5-5-20261001`). The price table is a
convenience for deployments without Baton; with Baton, Baton reports `cost` and owns the prices.

### 1.5 Exposure

- **REST** `GET /workflow/api/processes/{id}/ai-usage` → totals, per-model breakdown and the records.
  `GET /workflow/api/ai-usage/summary?workflowDefinitionId=&from=&to=` → totals grouped by definition and
  model (the cost report). Same `X-Api-Key` / Spring Security rules as the rest of the API.
- **MCP** `getProcessAiUsage` and `getAiUsageSummary`.
- **Console**: an **AI usage** tab on the process page (hidden when the process has no records) — one
  line per record plus a totals line.
- **Micrometer**: `eventconductor.ai.tokens` (counter; tags `workflowDefinitionId`, `stepType`, `model`,
  `type` = `input`/`output`) and `eventconductor.ai.cost` (counter; tags `workflowDefinitionId`, `model`,
  `currency`). Metered when the record is first written, so redelivery does not double count.
- **OpenTelemetry**: the step spans the engine records at the end of a process
  (`RecordProcessTraceService`) carry the GenAI semantic-convention attributes summed over the step
  execution: `gen_ai.operation.name` (`chat` for `LLM_CALL`, `invoke_agent` for `AGENT`),
  `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.usage.input_tokens`,
  `gen_ai.usage.output_tokens`, plus `eventconductor.ai.cost` / `eventconductor.ai.currency`.

### 1.6 Contract for the AGENT runtime (ask to Baton)

On every reply for an `AGENT` invocation — `COMPLETED`, `ERROR`, and the review/checkpoint replies —
include `__usage` with one entry per model used in that attempt *since the last reply* (deltas, so a
checkpointed long-running agent is not double counted), with `cost`/`currency` when Baton knows them.
The engine accepts it alongside the declared `outputVariable`.

### 1.7 Not in EC

Budgets that *stop* a process (`maxCost` per process / per tenant), quota enforcement and model routing
are Baton's: it sees every call, EC sees only its own steps. EC provides the inputs — a guard can already
read a step's `usageVariable`, and the ledger is queryable.

### 1.8 Follow-ups

- `includeChildren=true` on the process endpoint (roll-up over `PROCESS` children and forEach sub-processes).
- Usage columns in the process list / analytics page (cost per definition over time).
- Python SDK helper to report `__usage` from a Python worker.

---

## 2. Evaluation (phase 2)

### 2.1 Goal

Make "is this prompt / agent / model good enough?" a step whose result a flow can branch on — for
promotion gates (§4.1), regression checks in CI (`workflow-test`), and continuous evaluation on
production samples.

### 2.2 Recommendation: a built-in task `eval@1`, not a new step type

An `ACTION` with `task: eval@1` (served by `worker-llm` / `builtin-workers`, topic `eval-calls`), like
`llm-call@1`. A step type would freeze a shape that is still moving; a task contract is versioned
(`eval@2`) and replaceable by a user's own evaluator with the same contract.

```yaml
- id: evaluate
  type: ACTION
  name: Evaluate the candidate prompt
  task: eval@1
  preconditionStepId: start
  timeout: PT30M
  input:
    dataset: ${datasetUrl}            # JSONL over HTTP (Baton dataset API, S3 pre-signed URL…) or inline list
    target:                           # what is evaluated: an LLM call or a published agent
      llm: { connection: claude, model: ${candidateModel}, system: ${candidateSystemPrompt}, prompt: "${input.question}" }
      # agent: { ref: support-triage@3 }
    scorers:
      - { type: exactMatch, field: json.category, expected: expected.category }
      - { type: jsonSchema, schema: { type: object, required: [category] } }
      - { type: llmJudge, connection: claude-judge, rubric: "Score 1-5 how well the answer resolves the question.", min: 1, max: 5 }
    concurrency: 4
    sample: 200                       # optional: evaluate a random sample
  output:
    evalScore: "result.score"         # weighted mean, 0..1
    evalPassRate: "result.passRate"
    evalReport: "result.report"       # per-scorer metrics + worst cases (truncated)
- id: gate
  type: CHOICE
  name: Good enough?
  preconditionStepId: evaluate
```

- Scorers v1: `exactMatch`, `contains`/`regex`, `jsonSchema`, `numericTolerance`, `llmJudge` (rubric,
  scale, judge connection). Pluggable later.
- Every model call inside the evaluation reports `__usage`, so an evaluation's cost shows in §1.
- The report (per-case results) is large: it goes to a `Resource` (link on the process page) or to
  Baton's eval store, not into a process variable; variables carry only the aggregates a guard reads.
- `workflow-test` gets `EvalStub` like `LlmStub`.

### 2.3 Phasing

2a: `eval@1` with deterministic scorers + `llmJudge`, `llm` target only; template "prompt regression".
2b: `agent` target (through the `agent-calls` contract), datasets from Baton, `EvalStub`.

---

## 3. RAG ingestion (phase 3)

### 3.1 Recommendation

EC does **not** chunk or embed. A built-in task **`rag-ingest@1`** calls the RAG API of the control plane
(Baton: `POST /rag/{source}/documents`), which owns the vector store, the embedding model and its keys.
The task is a thin, typed `HTTP_CALL` (named connection `workflow.rag.connections.<name>` → base URL +
credentials profile), so it gets the HTTP worker's retries, rate limits and failure classification for
free. The *process* — what to fetch, how often, in what order, how to retry and compensate — is the
template, which is where EC adds value.

### 3.2 Template: `rag-ingest.ec.yaml`

```
start → list-sources (HTTP_CALL: list changed documents since ${lastRunAt})
      → ingest (PROCESS forEach document, parallel, maxConcurrency, rate limit on topic rag-calls,
                 onIterationFailure: continue)
            fetch (HTTP_CALL) → chunk+embed+upsert (ACTION task rag-ingest@1 {source, document, chunking})
      → report (PUBLISH_EVENT rag.ingestion.completed {ingested, failed})
      → end
schedules: nightly; triggers: on "document.published" events (single-document variant)
```

Compensation: `rag-ingest@1` is `compensable` with a `rag-delete@1` compensation, so a cancelled
re-index removes what it inserted. Chunking parameters are passed through, not interpreted.

### 3.3 Phasing

3a: the template using plain `HTTP_CALL` against Baton (no new code). 3b: `rag-ingest@1`/`rag-delete@1`
typed tasks + `workflow.rag.connections` + validation rules.

---

## 4. MLOps patterns (documented templates, not core)

Each is a guide page under `doc/…/guides/ai/` with a validated `*.ec.yaml` and a `workflow-test` test.

### 4.1 Model / prompt promotion

```
start (candidate: model or prompt version)
  → evaluate (eval@1 on the golden dataset)  → CHOICE score ≥ threshold?
      no  → notify + END
      yes → approve (USER_TASK, assignment: ml-owners, escalation P2D)
          → canary (HTTP_CALL Baton: route 5% to candidate; compensable, compensation = rollback route)
          → observe (TIMER P1D, then eval@1 on production samples / metrics query)
          → CHOICE healthy?  no → END compensate: true  (rollback by compensation)
                             yes → promote (HTTP_CALL Baton: route 100%) → END
```

Shadow mode is the same with "mirror traffic" instead of "route 5%". Promotion state lives in Baton;
EC is the auditable, resumable approval-and-rollout process around it.

### 4.2 Retrain / reindex on events or timers

Definition `triggers` on `dataset.updated` / `document.published` and `schedules` (nightly), with
`startPolicy: singleton` per source so two reindexes never overlap, `CONTINUE_AS_NEW` for the endless
variant.

### 4.3 Human feedback / labelling loop

`forEach` over low-confidence answers (from an `LLM_CALL` `usageVariable`/score) → `USER_TASK` label
form → `PUBLISH_EVENT feedback.labelled` (Baton appends to the dataset) → periodic §4.1 promotion run.

---

## 5. Order of work

1. **Phase 1 (this PR)** — accounting: ledger, pricing, REST/MCP, console tab, metrics, `gen_ai.*` spans,
   `llm-call@1` reports usage (also on failure), `TaskFailure.reporting`, test-kit stub usage, docs.
   Baton follow-up: report `__usage` from the agent runtime (§1.6).
2. **Phase 2** — `eval@1` (2a), promotion template + guide (4.1), `EvalStub` (2b).
3. **Phase 3** — RAG ingestion template over `HTTP_CALL` (3a), then typed `rag-ingest@1` (3b).
4. **Phase 4** — feedback-loop and retrain templates (4.2, 4.3); `includeChildren` roll-up; cost on the
   analytics page.
