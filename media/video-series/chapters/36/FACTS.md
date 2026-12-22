# Chapter 36 (deep dive 19) — facts checked (2.53)

| Claim | Source |
|---|---|
| DYNAMIC is in the palette's Composition section | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts; filmed |
| Dispatched to a worker like an ACTION; only a DYNAMIC step may inject | `reference/step-types.md` DYNAMIC; `InjectStepsUseCase` |
| `maxSteps` bounds the process's steps, injections included; default 500 (`workflow.dynamic.max-steps-per-process`) | `guides/dynamic-workflows.md`, Runaway guards; `InjectStepsUseCase`; filmed (12) |
| Injected steps bring their own preconditions; one without any is unreachable | `guides/dynamic-workflows.md`, Add-only |
| Inject first, then complete; `WorkerReply.injectAndComplete` does both over Kafka | `WorkerReply`; `RoomSetupHandlers` (in process); e2e `DynamicInjectionE2eTest` |
| Two steps written, eight in the process | filmed: `steps.sh SETUP-1` |
| Dashed border and ⚡ badge on an injected step | eventconductor-workflow-graph.ts (`ov-injected`); filmed |
| An injected step retries, times out and is compensated like any other | `DynamicInjectionE2eTest` (compensation); it is an ordinary step execution |
| The batch is validated as a whole: ids, references, cycles, budget; nothing is half added | `InjectStepsUseCase.validate`; filmed: SETUP-2 |

Not shown: `WorkerReply.inject` without completing, recursive injection, REPLY cannot be injected.
