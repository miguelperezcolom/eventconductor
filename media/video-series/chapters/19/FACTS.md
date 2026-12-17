# Chapter 19 (deep dive 2) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| ACTION dispatches a task to a worker and waits for completion | `reference/step-types.md` ACTION ¶1 |
| Palette: Work = ACTION, RULE, TRANSFORM | `PALETTE_SECTIONS`; filmed (extension 0.6.0) |
| Properties: timeout, retries, task contract, topic (implementation lookup shows "None found" for a lambda @Bean registration — not claimed) | filmed (properties panel) |
| A registration serves the step of the same id when no task contract is named | `TaskRegistry.java` javadoc l. 19 |
| Embedded, Kafka or HTTP workers | step-inputs-and-outputs.md table; reference/http-worker-api.md |
| A failure is retried with a growing pause (backoff) | `guides/retries-timeouts-compensation.md` l. 28–47; series app backoff 500 ms → 2 s |
| `TaskFailure(…, false)` is final, not retried | `StayReservationHandlers.java` javadoc ("final: retrying would not change the answer") |
| encode-key: attemptCount 2, completed; key reached the process | filmed (`scripts/steps.sh KEY-1`, `scripts/variables.sh KEY-1`) |
