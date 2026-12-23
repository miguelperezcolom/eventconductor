// The client against a fake engine on a real HTTP server: activation, complete, fail, heartbeats, auth.
import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { ApiError, EngineClient, TaskError, Worker } from "../index.js";

function fakeEngine(tasks) {
  const calls = [];
  const server = createServer((request, response) => {
    let body = "";
    request.on("data", (chunk) => { body += chunk; });
    request.on("end", () => {
      const json = body ? JSON.parse(body) : {};
      calls.push({ path: request.url, body: json, apiKey: request.headers["x-api-key"] });
      response.setHeader("Content-Type", "application/json");
      if (request.url.endsWith("/activate")) {
        const leased = tasks.splice(0, json.maxTasks);
        if (leased.length) {
          response.end(JSON.stringify({ tasks: leased }));
        } else {
          setTimeout(() => response.end(JSON.stringify({ tasks: [] })), 20);
        }
      } else if (request.url.endsWith("/heartbeat")) {
        response.end(JSON.stringify({ cancelled: false, deadline: null }));
      } else if (request.url.includes("/tasks/gone/")) {
        response.statusCode = 404;
        response.end(JSON.stringify({ reason: "NOT_FOUND" }));
      } else {
        response.statusCode = 204;
        response.end();
      }
    });
  });
  return new Promise((resolve) => server.listen(0, "127.0.0.1", () => {
    resolve({ url: `http://127.0.0.1:${server.address().port}`, calls, close: () => server.close() });
  }));
}

const task = (id, topic, variables = {}) => ({ id, processId: "p", stepId: "s", topic, attempt: 2, leaseToken: "l", variables });
const quiet = { info() {}, warn() {}, error() {} };

async function until(predicate, ms = 3000) {
  const end = Date.now() + ms;
  while (!predicate()) {
    if (Date.now() > end) throw new Error("timed out");
    await new Promise((r) => setTimeout(r, 10));
  }
}

test("completes a task with the handler's output, echoing the attempt and the api key", async () => {
  const engine = await fakeEngine([task("t1", "rooms", { guests: "2" })]);
  const worker = new Worker({ url: engine.url, apiKey: "k", waitMs: 10, logger: quiet })
    .handle("rooms", (t) => ({ seen: t.variables.guests, nights: 3 }));
  worker.start();
  await until(() => engine.calls.some((c) => c.path.endsWith("/t1/complete")));
  await worker.stop(100);
  engine.close();
  const complete = engine.calls.find((c) => c.path.endsWith("/t1/complete"));
  assert.deepEqual(complete.body, { leaseToken: "l", attempt: 2, variables: { seen: "2", nights: 3 } });
  assert.equal(complete.apiKey, "k");
  assert.deepEqual(engine.calls[0].body.topics, ["rooms"]);
});

test("a TaskError fails the task with its code and retry flag; any other error fails it retryably", async () => {
  const engine = await fakeEngine([task("t1", "a"), task("t2", "b")]);
  const worker = new Worker({ url: engine.url, waitMs: 10, logger: quiet })
    .handle("a", () => { throw new TaskError("NO_ROOM", "full", { retryable: false }); })
    .handle("b", () => { throw new RangeError("boom"); });
  worker.start();
  await until(() => engine.calls.filter((c) => c.path.endsWith("/fail")).length === 2);
  await worker.stop(100);
  engine.close();
  const fails = Object.fromEntries(engine.calls.filter((c) => c.path.endsWith("/fail"))
    .map((c) => [c.path.split("/").at(-2), c.body]));
  assert.deepEqual(fails.t1, { leaseToken: "l", attempt: 2, code: "NO_ROOM", message: "full", retryable: false });
  assert.deepEqual(fails.t2, { leaseToken: "l", attempt: 2, code: "RangeError", message: "boom", retryable: true });
});

test("a reply the engine answers 404 is dropped, not retried", async () => {
  const engine = await fakeEngine([task("gone", "a")]);
  const worker = new Worker({ url: engine.url, waitMs: 10, logger: quiet }).handle("a", () => ({}));
  worker.start();
  await until(() => engine.calls.some((c) => c.path.endsWith("/gone/complete")));
  await new Promise((r) => setTimeout(r, 100));
  await worker.stop(100);
  engine.close();
  assert.equal(engine.calls.filter((c) => c.path.endsWith("/gone/complete")).length, 1);
});

test("heartbeats keep the lease while a handler runs", async () => {
  const engine = await fakeEngine([task("t1", "slow")]);
  const worker = new Worker({ url: engine.url, waitMs: 10, leaseMs: 150, logger: quiet })
    .handle("slow", () => new Promise((r) => setTimeout(() => r({ ok: true }), 200)));
  worker.start();
  await until(() => engine.calls.some((c) => c.path.endsWith("/t1/complete")));
  await worker.stop(100);
  engine.close();
  const beat = engine.calls.find((c) => c.path.endsWith("/t1/heartbeat"));
  assert.deepEqual(beat.body, { leaseToken: "l", extendMs: 150 });
});

test("ApiError says what is retryable", () => {
  assert.equal(new ApiError(429, null, "").retryable, true);
  assert.equal(new ApiError(503, null, "").retryable, true);
  assert.equal(new ApiError(409, "STALE_ATTEMPT", "").retryable, false);
  assert.equal(new EngineClient("http://x/").baseUrl, "http://x");
});
