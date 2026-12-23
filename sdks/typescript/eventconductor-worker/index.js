// EventConductor HTTP worker client for Node: long-polls the engine's worker API, runs each leased task,
// keeps its lease alive while it runs and reports complete or fail. No dependencies (Node >= 18: fetch).
// Plain JavaScript with index.d.ts, so it runs from node_modules everywhere, TypeScript or not.

const API = "/workflow/api/workers";

/** The engine answered with an error status. */
export class ApiError extends Error {
  constructor(status, reason, detail) {
    super(`HTTP ${status}${reason ? ` ${reason}` : ""}: ${detail ?? ""}`);
    this.name = "ApiError";
    this.status = status;
    this.reason = reason ?? null;
    this.detail = detail ?? "";
  }

  /** Whether trying again later can succeed: 429 and 5xx. */
  get retryable() {
    return this.status === 429 || this.status >= 500;
  }
}

/** Throw it from a handler to fail the step with a code the workflow can read. */
export class TaskError extends Error {
  constructor(code, message, options = {}) {
    super(message ?? code);
    this.name = "TaskError";
    this.code = code;
    this.retryable = options.retryable ?? true;
  }
}

/** The worker API, one call per endpoint. */
export class EngineClient {
  constructor(baseUrl, apiKey = null, { timeoutMs = 30_000 } = {}) {
    let end = baseUrl.length;
    while (end > 0 && baseUrl[end - 1] === "/") end--;
    this.baseUrl = baseUrl.slice(0, end);
    this.apiKey = apiKey || null;
    this.timeoutMs = timeoutMs;
  }

  async activate(workerId, topics, { maxTasks = 1, leaseMs = 60_000, waitMs = 20_000, signal } = {}) {
    const answer = await this.post("/activate", { workerId, topics: [...topics], maxTasks, leaseMs, waitMs },
      waitMs + 15_000, signal);
    return answer?.tasks ?? [];
  }

  /** Every reply carries the `leaseToken` the task was handed with: the engine takes no other (since 2.55). */
  complete(taskId, leaseToken, attempt, variables = {}) {
    return this.post(`/tasks/${encodeURIComponent(taskId)}/complete`, { leaseToken, attempt, variables });
  }

  fail(taskId, leaseToken, attempt, code, message = null, retryable = true) {
    return this.post(`/tasks/${encodeURIComponent(taskId)}/fail`, { leaseToken, attempt, code, message, retryable });
  }

  heartbeat(taskId, leaseToken, extendMs) {
    return this.post(`/tasks/${encodeURIComponent(taskId)}/heartbeat`, { leaseToken, extendMs });
  }

  inject(taskId, leaseToken, attempt, steps) {
    return this.post(`/tasks/${encodeURIComponent(taskId)}/inject`, { leaseToken, attempt, steps });
  }

  async post(path, body, timeoutMs = this.timeoutMs, signal) {
    const headers = { "Content-Type": "application/json", Accept: "application/json" };
    if (this.apiKey) headers["X-Api-Key"] = this.apiKey;
    const timeout = AbortSignal.timeout(timeoutMs);
    const response = await fetch(this.baseUrl + API + path, {
      method: "POST",
      headers,
      body: JSON.stringify(body),
      signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
    });
    const text = await response.text();
    if (!response.ok) {
      let reason = null;
      try {
        reason = JSON.parse(text)?.reason ?? null;
      } catch {
        // not JSON: the status says enough
      }
      throw new ApiError(response.status, reason, text);
    }
    return text ? JSON.parse(text) : null;
  }
}

/**
 * Serves topics: `worker.handle(topic, async (task) => ({...output}))`, then `worker.run()`.
 * Delivery is at-least-once (an expired lease is handed to another worker), so handlers must be idempotent.
 */
export class Worker {
  constructor({ url, apiKey = null, workerId, concurrency = 4, leaseMs = 60_000, waitMs = 20_000,
    maxReplyAttempts = 8, client, logger = console } = {}) {
    if (concurrency < 1) throw new Error("concurrency must be at least 1");
    this.client = client ?? new EngineClient(url ?? "http://localhost:8080", apiKey);
    this.workerId = workerId ?? `node-${Math.random().toString(16).slice(2, 10)}`;
    this.concurrency = concurrency;
    this.leaseMs = leaseMs;
    this.waitMs = waitMs;
    this.maxReplyAttempts = Math.max(1, maxReplyAttempts);
    this.logger = logger;
    this.handlers = new Map();
    this.inFlight = new Map();
    this.running = false;
    this.loop = null;
    this.poll = null;
    this.slotFreed = null;
  }

  handle(topic, handler) {
    this.handlers.set(topic, handler);
    return this;
  }

  /** Starts polling in the background and returns. */
  start() {
    if (this.running) return this;
    if (this.handlers.size === 0) throw new Error("no handler registered: call handle(topic, handler) first");
    this.running = true;
    this.loop = this.pollLoop();
    this.logger.info?.(`Worker ${this.workerId} serving ${[...this.handlers.keys()].join(", ")}`);
    return this;
  }

  /** Starts, stops on SIGINT/SIGTERM, and resolves once stopped. */
  async run() {
    this.start();
    const stop = () => void this.stop();
    process.once("SIGINT", stop);
    process.once("SIGTERM", stop);
    await this.loop;
    await Promise.allSettled([...this.inFlight.values()]);
  }

  /** Stops polling and waits up to `graceMs` for the tasks in flight to report. */
  async stop(graceMs = 30_000) {
    if (!this.running) return;
    this.running = false;
    this.poll?.abort();
    this.slotFreed?.();
    await this.loop;
    const pending = Promise.allSettled([...this.inFlight.values()]);
    let timer;
    await Promise.race([pending, new Promise((resolve) => { timer = setTimeout(resolve, graceMs); })]);
    clearTimeout(timer);
  }

  async pollLoop() {
    let failures = 0;
    while (this.running) {
      if (this.inFlight.size >= this.concurrency) {
        await new Promise((resolve) => { this.slotFreed = resolve; });
        continue;
      }
      this.poll = new AbortController();
      let tasks;
      try {
        tasks = await this.client.activate(this.workerId, this.handlers.keys(), {
          maxTasks: this.concurrency - this.inFlight.size, leaseMs: this.leaseMs, waitMs: this.waitMs,
          signal: this.poll.signal,
        });
        failures = 0;
      } catch (error) {
        if (!this.running) return;
        failures += 1;
        const delay = error instanceof ApiError && error.status === 429 ? 1_000 : backoff(failures);
        this.logger.warn?.(`Activation failed (${error.message}); retrying in ${delay} ms`);
        await sleep(delay);
        continue;
      }
      for (const data of tasks) {
        const task = toTask(data, this.client);
        const done = this.runTask(task).finally(() => {
          this.inFlight.delete(task.id);
          this.slotFreed?.();
          this.slotFreed = null;
        });
        this.inFlight.set(task.id, done);
      }
    }
  }

  async runTask(task) {
    const beat = setInterval(() => void this.beat(task), Math.max(50, Math.floor(this.leaseMs / 3)));
    try {
      const handler = this.handlers.get(task.topic);
      if (!handler) {
        await this.reply(task, "fail", () => this.client.fail(task.id, task.leaseToken, task.attempt, "NO_HANDLER",
          `No handler for topic ${task.topic}`, true));
        return;
      }
      let output;
      try {
        output = await handler(task);
      } catch (error) {
        if (task.cancelled) return;
        if (error instanceof TaskError) {
          await this.reply(task, "fail", () => this.client.fail(task.id, task.leaseToken, task.attempt, error.code, error.message,
            error.retryable));
        } else {
          this.logger.error?.(`Handler for task ${task.id} (step ${task.stepId}) failed`, error);
          await this.reply(task, "fail", () => this.client.fail(task.id, task.leaseToken, task.attempt, error?.name ?? "Error",
            String(error?.message ?? error), true));
        }
        return;
      }
      if (task.cancelled) {
        this.logger.info?.(`Task ${task.id} was cancelled while it ran; not reporting it done`);
        return;
      }
      await this.reply(task, "complete", () => this.client.complete(task.id, task.leaseToken, task.attempt, output ?? {}));
    } finally {
      clearInterval(beat);
    }
  }

  async beat(task) {
    try {
      const answer = await this.client.heartbeat(task.id, task.leaseToken, this.leaseMs);
      if (answer?.cancelled) task.cancel();
    } catch (error) {
      if (error instanceof ApiError && (error.status === 404 || error.status === 409)) task.cancel();
    }
  }

  /** Sends a reply, retrying what can succeed later; a task that is gone or taken over is dropped. */
  async reply(task, what, send) {
    for (let attempt = 1; attempt <= this.maxReplyAttempts; attempt++) {
      try {
        await send();
        return true;
      } catch (error) {
        if (error instanceof ApiError && !error.retryable) {
          this.logger.warn?.(`Dropping the ${what} of task ${task.id}: ${error.message}`);
          return false;
        }
        this.logger.warn?.(`Could not ${what} task ${task.id} (${error.message}); retrying`);
        await sleep(backoff(attempt));
      }
    }
    this.logger.error?.(`Gave up reporting the ${what} of task ${task.id}; its lease will expire and it runs again`);
    return false;
  }
}

function toTask(data, client) {
  const controller = new AbortController();
  return {
    id: data.id,
    processId: data.processId ?? "",
    workflowDefinitionId: data.workflowDefinitionId ?? null,
    stepId: data.stepId ?? "",
    taskId: data.taskId ?? null,
    topic: data.topic ?? "",
    variables: { ...(data.variables ?? {}) },
    attempt: data.attempt ?? null,
    delivery: Number(data.delivery ?? 1),
    leaseToken: data.leaseToken ?? "",
    deadline: data.deadline ?? null,
    /** Aborted when the engine cancels the task or hands it to another worker. */
    signal: controller.signal,
    get cancelled() {
      return controller.signal.aborted;
    },
    cancel() {
      controller.abort();
    },
    inject(steps) {
      return client.inject(data.id, data.leaseToken ?? "", data.attempt ?? null, steps);
    },
  };
}

function backoff(attempt) {
  return Math.min(30_000, 500 * 2 ** Math.min(attempt - 1, 6));
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}
