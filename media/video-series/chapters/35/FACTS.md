# Chapter 35 (deep dive 18) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| LLM_CALL and AGENT are in the palette's People & AI section | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts; filmed |
| The provider, the model and the key are the connection's configuration; a definition may hold no key | `reference/step-types.md` LLM_CALL; application.properties of the series app |
| `responseSchema`: an answer that does not fit fails with `LLM_INVALID_OUTPUT`, retried | step-types.md LLM_CALL; filmed (REQ-3) |
| `output` maps the answer to variables; `usageVariable` keeps the tokens | step-types.md LLM_CALL; filmed |
| An agent is published in the catalogue with its instructions, model, tools and output schema; the step names it | step-types.md AGENT; `guides/workflow-agents.md` |
| Only `input` (and the task prompt) reaches the agent | step-types.md AGENT "explicit input" |
| `retries` must be 0: an agent's failure is final | step-types.md AGENT |
| The agent is not called for a request that needs no staff | filmed: REQ-2, `prepare` CANCELLED |

Stand-ins, said in the narration and the description: the model (`fakes/FakeLanguageModel`) and the agent
(`agents/DemoAgentRuntime`, `DemoAgentCatalogue`) follow rules; no model is called and nothing leaves the laptop. The
bad first answer to a request with a "surprise" is made on purpose by the stand-in.

Recording setup: the app runs with `-Duser.language=en` (the schema validator writes its messages in the JVM's language).

Not shown: `temperature`, `maxTokens`, `mcp`/`rag`/`peers`, REVIEW_REQUIRED, the AI usage ledger, sensitive variables.
