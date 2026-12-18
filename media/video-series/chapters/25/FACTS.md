# Chapter 25 (deep dive 8, Workers I — writing one) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| A task module depends on `worker-api` only: no engine, no transport | `examples/remote-worker/tasks/pom.xml` ("The task contract API only: no engine, no transport.") — filmed; `guides/workers.md` l. 90 |
| `TaskHandler<I, O>`: `O handle(I input, TaskContext context)`; returning completes the step | `modules/worker-api/.../TaskHandler.java` javadoc |
| Input record bound from the process variables; output turned back into variables | `TaskHandler.java` javadoc ("binds the process variables into input … turns output back into variables") |
| `TaskRegistration(id, version, topic, inputType, outputType, handler)`; serves the step of the same id when no task contract is named | `TaskRegistration.java`; `TaskRegistry.java` javadoc (ch19 FACTS) |
| `task(…)` is the series app's own helper (fills version 1 and topic "hotel"), not an API | `CheckoutTasks.java`, as SeriesTaskHandlers/DeepDiveHandlers |
| `TaskContext.taskExecutionId()` is the step execution's id, the same on every try of the step | `TaskContext.java` javadoc; `guides/http-workers.md` l. 156 ("stays the same across redeliveries and retries"); `HttpCallHandler` javadoc (Idempotency-Key = step execution id, same on every retry); **filmed**: OUT-1's charge took 2 requests with one key |
| TaskContext has no attempt number (the test kit's `TaskInvocation.attempt()` has; the engine's dispatch carries `attempt`) — so the video says "task execution id", not "attempt" | `TaskContext.java` |
| Any other exception: the step fails and is retried per `retries`, with an exponential, jittered backoff (default 1 s ×2 up to 60 s; series app 500 ms → 2 s); parked in `AWAITING_RETRY` meanwhile | `TaskHandler.java` javadoc; `guides/retries-timeouts-compensation.md` §Retries/Backoff; `application.properties`; seen live (OUT-1 `AWAITING_RETRY`, attemptCount 1) |
| Retries exhausted → step ERROR, process ERROR | `retries-timeouts-compensation.md` step 4 |
| An ERROR step is grouped into an incident (`GET /workflow/api/incidents`) | `IncidentService`; filmed |
| `TaskFailure(code, reason, false)` fails the step at once, retries unspent | `TaskFailure.java` javadoc; `UpdateStepExecutionUseCase` l. 334 ("A worker that says its failure is final spares the step its retries"); filmed: OUT-2 `charge-extras` ERROR, attemptCount 0 |
| The incident's sample error carries the `[non-retryable]` marker and `CODE: reason` | `TaskFailure.reason()`, `FailureMarkers`; filmed |
| The same handler runs embedded, over Kafka or as a remote worker (Workers II) | `guides/workers.md` §Choosing a transport, §Move a handler to a remote worker |
| Retrying a failed step by hand exists (the front desk "retries the step") | `guides/operating-running-processes.md` (manual retry), `retries-timeouts-compensation.md` ("A manual retry … resets straight to CREATED") |

Not claimed: Python/HTTP workers running Java handlers (they do not); the gateway stand-in's behaviour is a stand-in, said in the description.
