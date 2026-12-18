# Chapter 29 (deep dive 12) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| TRANSFORM computes process variables with no worker; completes in the step-over that reaches it (no topic, no dispatch) | `reference/step-types.md` TRANSFORM ¶1; `guides/transforming-data.md` "How it runs"; `StepOverProcessUseCase.resolveTransformSteps` |
| Palette: Work = ACTION, RULE, TRANSFORM | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts:934 |
| Panel lists `set` rows (variable = template) and an Unset field | `renderTransformMapping`, eventconductor-workflow-graph.ts; filmed |
| `set` values are templates; expressions in `${…}` are JEXL, same sandbox as every template | `guides/payload-templates.md` ¶1; transforming-data.md "The TRANSFORM step" |
| Function library: `split`, `formatDate(value, pattern, zone)`, `sum(list, x -> …)` | transforming-data.md "The function library" |
| Lambdas only as a library function argument → no loops; refused on import / by the Maven plugin | transforming-data.md "Lambdas" |
| `unset` removes variables, applied after `set` | transforming-data.md; `TransformResolver` |
| All or nothing: every value rendered before any is written; failure or null → step ERROR, nothing written | step-types.md TRANSFORM semantics; `TransformResolver.resolve` (returns before writing); filmed (WELCOME-2: greeting absent) |
| The log names the entry: "set.roomNumber rendered to null — …" | `TransformResolver` line 53, `stepExecution.logError` in StepOverProcessUseCase; filmed via GET /processes/{id}/logs |
| Set variables with a reason, then retry from where it stopped → the TRANSFORM runs again and the welcome is sent | `POST /processes/{id}/variables` (reason required), `POST /processes/{id}/retry`, ProcessRestController; filmed |
| Mapping vs TRANSFORM: `input`/`output` shape what one step's worker receives/returns; TRANSFORM writes process variables for later steps | `guides/step-inputs-and-outputs.md`; transforming-data.md |
| Use a worker (ACTION) for the outside world, a missing library, code with its own tests/deployment | transforming-data.md "Transforming vs. a worker" |
| Alba: 14:30Z → "Sat 19 Dec, 15:30" Europe/Madrid; perks for gold; extras 18×3 + 12×3 = 90; `extras` removed | filmed; DeepDivesTransformTest |

Not shown: import-time rule checks (names, forEach, set+unset clash) beyond the lambda rule mentioned in narration.

Found while preparing (product inconsistency, not fixed here): in a TRANSFORM (and the other payload templates,
`TemplateContext.of` → `Process.expressionVariables`), a variable that holds a JSON object is read as **text**, so
`${booking.guest}` renders null; a step's `input` mapping (`StepIoMapping.structured`) reads the same variable as
structure, so `${booking.deposit}` works there (ch. 18). The library functions do parse JSON text, so
`${sum(extras, e -> …)}` works. The chapter uses flat variables.
