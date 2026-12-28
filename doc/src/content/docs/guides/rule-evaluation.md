---
title: Rule Evaluation
description: Embedding the EventConductor rule runtime — local, classpath, REST or gRPC rule sources, Kafka cache refresh, and the RULE workflow step.
---

The **rule runtime** (`io.mateu.workflow:rule-runtime`) is a lightweight, embeddable library that evaluates rules where your data lives. It has no UI-framework dependency, Spring is optional, and gRPC support is optional — you only pull what you use.

## Evaluating rules

```java
RuleEvaluationResult result = ruleEvaluator.evaluate("high-value-order", Map.of(
        "order", Map.of("total", 200),
        "customer", Map.of("category", "VIP")));
result.matched();   // true
result.outputs();   // {discount=20.0, approvalRequired=true}
```

- `evaluate(Rule, facts)` — evaluate a rule you already have (no source needed).
- `evaluate(ruleId, facts)` — fetch from the configured `RuleSource` and evaluate.
- `evaluateByTag(tag, facts)` — evaluate every rule with the tag, highest `salience` first; each rule sees the outputs accumulated so far (lightweight forward chaining).

### Facts

Facts are plain maps. When facts arrive as workflow variables (`String`/`String`), `FactCoercer` turns them into typed facts, and dotted names (`order.total`) become nested maps:

| The variable's text | The fact |
|---|---|
| `true`, `false` | a boolean |
| a plain decimal literal — optional minus, no leading zero, optional fraction: `100`, `-3`, `99.5`, `1.10` | an exact number: a `Long`, a `BigInteger` beyond its range, a `BigDecimal` when there is a fraction (`1.10` keeps its scale) |
| text that is one JSON object or array, from its first character to its last | a map or a list (fractions inside it are `BigDecimal` too) |
| anything else — `VIP`, `12D`, `0123`, `1E5`, `+34 600 000 000`, `[4711] Login fails` | the text, unchanged |

Only the plain form is a number on purpose: a seat (`12D`), a code with leading zeros, a reference that happens to read as an exponent or a twenty-digit account number must compare as what they are. For the same reason `==` between a text fact and a number holds only when the text is that number written plainly; ordering (`>`, `<=`, …) still reads a text numerically, as workflow guards do.

The way back is the inverse: a RULE step writes each output as a process variable — text as is, a number in plain notation, a map or a list as JSON — so a variable a rule only passes on (`then: [{ name: account, expression: iban }]`) comes back as the text it was. What the rule computes is exact decimal arithmetic when a fact with a fraction takes part: `net * 2` for `10.25` is `20.50`.

:::caution[Whole numbers divide whole]
`amount / 100 * 21` is `31.5` when `amount` is `150.00` and `21` when it is `150`: both sides of the division are whole numbers, so its result is one too. An amount may arrive either way, so write the expression for both: `amount * 0.21`, or `amount * 21 / 100.0`. `amount * 21 / 100` is not enough.
:::

## Where rules come from: `rules.source`

| `rules.source` | What it does | Extra properties |
|---|---|---|
| `local` (default) | Reads the catalog repository in the same JVM (rule-engine on the classpath). | — |
| `classpath` | Loads `classpath:/rules/*.{json,yaml,yml}` at startup. | — |
| `rest` | Pulls from the catalog's REST API, cached. | `rules.catalog.url`, and `rules.catalog.username` and `rules.catalog.password`, or `rules.catalog.token`, when the catalog asks for them |
| `grpc` | Pulls from the catalog's gRPC API, cached. | `rules.catalog.grpc-target` (e.g. `localhost:9090`) |

Remote sources (`rest`, `grpc`) are wrapped in a cache with `rules.cache.ttl` (default `PT5M`; `PT0S` = never expires). A reload replaces the cached catalog in one step once the catalog has answered. It runs aside: an evaluation waits for it half a second at most, counted from when the reload began, and then goes on with the rules already cached. When the catalog cannot be reached those rules keep answering, a warning with their age is logged and the reload is retried after 10 seconds, or the TTL if shorter. **They have no maximum age**: while the catalog is away, rules are evaluated as they were when it last answered, for as long as it takes. Watch for that warning if a rule change must not be late. Two evaluations do need the catalog. A runtime that never loaded it waits for it, and fails its RULE steps if it does not answer. And a rule that is not among the cached ones, one just created say, is asked for: that evaluation waits half a second too, and then its step fails saying that the catalog has not answered. The step's `retries` try it again, and the rule is held as soon as the catalog gives it. For gRPC the embedder must add the gRPC stack (`grpc-netty-shaded`, `grpc-stub`, `grpc-protobuf`) — the runtime declares it optional.

**Kafka cache refresh:** set `rules.kafka-refresh=true` and bind `consumeRuleCatalogEvent-in-0` to the `rules` destination. The catalog's `RulePublished` events carry the rule's canonical JSON, so caches update without a fetch; `RuleDeleted` evicts — whether the rule was deleted by hand or pruned by a git or directory import because its file is gone.

```yaml
rules:
  source: grpc
  catalog:
    grpc-target: localhost:9090
  cache:
    ttl: PT0S          # rely on kafka refresh only
  kafka-refresh: true

spring:
  cloud:
    function:
      definition: consumeRuleCatalogEvent
    stream:
      bindings:
        consumeRuleCatalogEvent-in-0:
          destination: rules
```

## The RULE workflow step

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/y2pPNqhBfaY" title="EventConductor deep dive · RULE: business rules out of code" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 13 (2:32) · English, with English and Spanish subtitles</p>
</div>

Workflow definitions can evaluate a rule as a step, mirroring how `USER_TASK` uses `formId`:

```yaml
steps:
  - id: start
    type: START
    name: Start
  - id: apply-discount
    type: RULE
    name: Apply the discount rule
    ruleId: high-value-order
    preconditionStepId: start
```

The engine dispatches a `TaskExecutionRequested` with `taskId=evaluate-rule` and a `ruleId` variable. The rule's outputs come back as process variables via `TaskStatusChanged`.

- **Kafka mode:** any app embedding rule-runtime acts as the rules worker — the `consumeWorkerEventForRuleRuntime` consumer (bound to `downstream`) evaluates and replies on `upstream`. `rule-standalone-app` does this out of the box. Give it the engine's `workflow.encryption.*`: a rule that reads a sensitive variable without its key fails, naming the key.
- **Embedded mode:** add rule-runtime and a rule source — any `rules.source`, the rule-engine catalog in the same JVM, or a `RuleSource` bean of your own — and that is all. With the worker SDK on the classpath (worker-embedded brings it), rule-runtime registers `evaluate-rule` as an ordinary task registration, so the embedded worker runs RULE steps next to your own `TaskHandler`s. A rule that cannot be evaluated (no `ruleId`, an unknown rule, a failing expression) fails the step without retries, as in Kafka mode.

```properties
# an embedded app with worker-embedded and rule-runtime; rules from classpath:/rules/
rules.source=classpath
```

Do not define an `EmbeddedTaskExecutor` bean for this: it replaces worker-embedded's dispatcher, and every other handler would stop being called. To answer `evaluate-rule` yourself, register a `TaskRegistration` for it (any version from 1 wins over rule-runtime's own, which is version 0), or turn rule-runtime's off with `rules.embedded-worker.enabled=false`.

An app with the engine but no worker SDK at all (no worker-embedded, so no dispatcher to replace) routes the task in an `EmbeddedTaskExecutor` of its own: `testbench/rules-embedded-mvc` is that variant. See `testbench/rules-remote-client` for a runtime-only app fetching rules over gRPC.

## Property reference

| Property | Default | Description |
|---|---|---|
| `rules.persistence` | `memory` | Catalog storage: `memory`, `jpa` or `mongo` (rule-engine). |
| `rules.source` | `local` | Runtime source: `local`, `classpath`, `rest`, `grpc`. |
| `rules.catalog.url` | — | Catalog base URL for `rest`. |
| `rules.catalog.username`, `rules.catalog.password` | — | HTTP Basic user and password for `rest`. A user written in the URL is not used. |
| `rules.catalog.token` | — | Bearer token for `rest`, instead of a user and password. |
| `rules.catalog.grpc-target` | — | Catalog `host:port` for `grpc`. |
| `rules.embedded-worker.enabled` | `true` | Embedded mode: serve RULE steps (`evaluate-rule`) on the embedded worker. |
| `rules.cache.ttl` | `PT5M` | Remote-source cache TTL; `PT0S` never expires. |
| `rules.kafka-refresh` | `false` | Update the cache from `RulePublished`/`RuleDeleted` events. |
| `rules.grpc.enabled` | `false` | Start the catalog's gRPC server (rule-engine). Plaintext and unauthenticated: only behind mTLS and a network policy. (`RULES_GRPC_ENABLED`, also `false` in the standalone app since 2.28.0.) |
| `rules.grpc.port` | `9090` | Catalog gRPC port. |
| `rules.git-import.*` | — | Git repositories + webhook secret (rule-engine). |
