# Chapter 38 (deep dive 21) — facts checked (2.53)

| Claim | Source |
|---|---|
| CONTINUE_AS_NEW is in the palette's Flow section | `PALETTE_SECTIONS`; filmed |
| Ends the run and starts the next in one transaction, same business key | `guides/long-running-processes.md` |
| `version`: same (default) or latest | same; `renderContinueAsNewFields`; filmed |
| `variables`: absent, everything; a map, only those | same; `ContinueAsNewVariables`; filmed (`lastMail` is not carried) |
| `month * 1 + 1`: variables are text, so `month + 1` gives 11 | seen on the series app while preparing this chapter; `guides/payload-templates.md` ("arithmetic (`${amount * 1}`) makes a number"). The docs' own example said `month + 1`: fixed in this pull request |
| Six steps in every run; each knows the next (`continuedAs`) | filmed: `scripts/runs.sh` |
| The console shows the run it continues and the run that follows | `SimpleProcessViewModel` (continuedFrom, continuedAs); filmed |
| A business key names the run that is alive (the latest) | long-running-processes.md; filmed: `variables.sh` |
| `loopBack` for a bounded loop, `businessKeyPolicy` for a key started again from outside | same guide; `guides/loops-and-multi-instance.md` |
