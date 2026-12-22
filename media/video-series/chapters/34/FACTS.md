# Chapter 34 (deep dive 17) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| PROCESS is in the palette's Composition section | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts; filmed |
| Panel: Child workflow ID, Output variables, For each | eventconductor-workflow-graph.ts (PROCESS fields); filmed |
| `childWorkflowDefinitionId` names a definition with its own version and history | `reference/step-types.md` PROCESS |
| `input`: only these reach the child; without it, every process variable | step-types.md PROCESS; filmed (cardToken is in no child) |
| `outputVariables`: none is implicit | step-types.md PROCESS; filmed (no `registration` in the parent) |
| `forEach` starts one child per item, in parallel by default, results in item order | step-types.md forEach; filmed (keys 201, 202, 203) |
| Default `onIterationFailure: failFast`: the first iteration that fails for good fails the step | step-types.md forEach; filmed |
| The sibling under way is rolled back (COMPENSATED), not left half done | filmed: `children.sh GROUP-2`, room 204 |
| `onIterationFailure: continue` runs every iteration to its end | step-types.md forEach; not filmed |
| The body may be written in line (`steps:`), versioned with the parent | step-types.md PROCESS; not filmed |

Example note: what is undone in room 204 is a key and a registration of a check-in that did not go through; no booking
is cancelled.

Not shown: retries start a fresh child (`#2`), cancelling the parent cancels its children, `maxConcurrency`, `sequential`.
