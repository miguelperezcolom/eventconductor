# eventconductor-worker (Node)

Serve EventConductor workflow tasks from Node over the engine's [HTTP worker API](https://eventconductor.io/reference/http-worker-api/):
long-polling, no Kafka, no JVM — and no dependencies (Node ≥ 18, `fetch`).

```js
import { Worker, TaskError } from "eventconductor-worker";

const worker = new Worker({ url: "http://localhost:8080", apiKey: process.env.EC_API_KEY });

worker.handle("rooms", async (task) => {
  const guests = Number(task.variables.guests);   // variables arrive as text
  if (guests > 4) throw new TaskError("TOO_MANY_GUESTS", "at most 4", { retryable: false });
  return { reference: "R-1", nights: 3 };          // the output variables
});

await worker.run();                                // until SIGINT / SIGTERM
```

- **Leases and heartbeats.** A leased task is kept alive with a heartbeat every third of the lease while the
  handler runs; `task.signal` aborts when the engine cancels it or hands it to another worker.
- **Replies.** `complete` and `fail` carry the lease token and the attempt the task was handed with. A 404 or 409 answer drops the reply (the
  task is gone, or another attempt owns it); 429, 5xx and network errors are retried with backoff.
- **At-least-once.** A task whose lease expired runs again elsewhere: make handlers idempotent.
- **Errors.** Throw `TaskError(code, message, { retryable })` for a business error; anything else fails the task
  retryably with the error's name as the code.

The engine serves HTTP workers only for the topics in `workflow.workers.http.topics` (with
`workflow.workers.http.enabled=true`). Typed workers are generated from a task contract by the IDEs and the
Maven plugin — see *Generating workers* in the docs.

```sh
npm test
```
