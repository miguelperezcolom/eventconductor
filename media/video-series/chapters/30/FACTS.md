# Chapter 30 (deep dive 13) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| Palette: Work = ACTION, RULE, TRANSFORM | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts |
| The RULE panel's field of its own is "Rule ID" (`ruleId`) | eventconductor-workflow-graph.ts, `step.type === "RULE" ? field("Rule ID", …)`; filmed |
| A RULE step names its rule by `ruleId` (required) | `reference/step-types.md` RULE |
| The rule's outputs are merged back into the process variables | step-types.md RULE ¶1; `guides/rule-evaluation.md` "The RULE workflow step"; filmed (`upgradeTo`, `price`) |
| Decision tables: inputs, outputs, rows; cells `*`, comparisons (`< 90`, `>= 3`), string equality (`gold`); `then` cells are JEXL | `guides/rule-definitions.md` "Decision tables"; `CellConditionCompiler` |
| `FIRST` (default): the first matching row wins | rule-definitions.md "Hit policies" |
| No row matches → no outputs | `DecisionTableEvaluator` → `RuleEvaluationResult.noMatch()` (empty outputs) |
| The engine dispatches a RULE as the task `evaluate-rule` with a `ruleId` variable | `BuiltInTasks` (RULE → `evaluate-rule`); rule-evaluation.md |
| Kafka mode: any app embedding rule-runtime answers it (`consumeWorkerEventForRuleRuntime`) | rule-evaluation.md; `RuleTaskKafkaConsumerConfig` (`workflow.mode=kafka`) |
| Embedded: the app routes `evaluate-rule` to the rule runtime | rule-evaluation.md "Embedded mode"; here `workers/RuleHandlers.java` (a TaskRegistration, so the other handlers keep the embedded dispatcher) |
| Rules from the classpath (`rules.source=classpath`, `classpath:/rules/*.yaml`) or a catalog (`local`, `rest`, `grpc`) | rule-evaluation.md "Where rules come from" |
| A changed rule reaches running runtimes without a release: catalog saves emit `RulePublished`, `rules.kafka-refresh` updates caches; remote sources cached with `rules.cache.ttl` | rule-evaluation.md "Kafka cache refresh"; rule-definitions.md "Storage, API and UI" (UI `/_rules`, MCP `saveRule`) — stated, not filmed (this app reads the classpath) |
| Alba gold/72% → suite, 0; Tom silver/4 nights/72% → sea view, 25; Lena gold/94% → none, room as booked | filmed; `DeepDivesRuleTest` (real rule through the real handler) |

Found while preparing (docs/product gap, not fixed here): an embedded app built on worker-embedded does not evaluate RULE
steps by adding rule-runtime — nothing serves `evaluate-rule`, so the step stays PENDING. The guide's embedded
example defines an `EmbeddedTaskExecutor` bean; in an app with worker-embedded that bean replaces the dispatcher
(`@ConditionalOnMissingBean`), so every `TaskRegistration` stops being called. The chapter registers `evaluate-rule`
as a TaskRegistration instead. Also: the workflow-test kit boots only `WorkflowTestApplication` by default, so a test
that wants the real rule must add the handler (`@EventConductorTest(classes = {WorkflowTestApplication.class,
RuleHandlers.class})`).
