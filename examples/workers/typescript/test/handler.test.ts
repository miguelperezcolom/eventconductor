// The worker end to end with a fake engine client: one task leased, the handler run, the reply checked.

import { test } from "node:test";
import assert from "node:assert/strict";
import { buildWorker } from "../src/worker.ts";

const VARIABLES: Record<string, string> = {
  roomType: "DOUBLE", checkIn: "2027-05-01", checkOut: "2027-05-04", guests: "2", extras: '["cot"]',
};

function fakeClient(variables: Record<string, string> = VARIABLES) {
  let leased = false;
  let resolveDone: (value: Record<string, unknown>) => void = () => {};
  const done = new Promise<Record<string, unknown>>((resolve) => { resolveDone = resolve; });
  return {
    done,
    async activate() {
      if (leased) {
        await new Promise((r) => setTimeout(r, 20));
        return [];
      }
      leased = true;
      return [{ id: "t-1", processId: "p-1", stepId: "step", topic: "reservas", attempt: 1, leaseToken: "lease", variables }];
    },
    async complete(_id: string, lease: string, _attempt: number | null, variables: Record<string, unknown> = {}) {
      assert.equal(lease, "lease");
      resolveDone({ completed: variables });
    },
    async fail(_id: string, lease: string, _attempt: number | null, code: string, message?: string | null) {
      assert.equal(lease, "lease");
      resolveDone({ failed: `${code}: ${message}` });
    },
    async heartbeat() {
      return { cancelled: false };
    },
    async inject() {
      return null;
    },
  };
}

test("serves the task", async () => {
  const client = fakeClient();
  const worker = buildWorker({ client, logger: { info() {}, warn() {}, error() {} } });
  worker.start();
  const outcome = await client.done;
  await worker.stop(100);

  assert.equal(outcome.failed, undefined);
  const completed = outcome.completed as Record<string, string>;
  assert.equal(completed.nights, "3");
  assert.equal(completed.total, "360");
  assert.equal(completed.confirmed, "true");
  // The same reference the Java and Python examples give for the same request.
  assert.equal(completed.reference, "R-C1C2C65F");
});

test("too many guests fails the task without retries", async () => {
  const client = fakeClient({ ...VARIABLES, roomType: "STANDARD", guests: "5" });
  const worker = buildWorker({ client, logger: { info() {}, warn() {}, error() {} } });
  worker.start();
  const outcome = await client.done;
  await worker.stop(100);

  assert.equal(outcome.failed, "TOO_MANY_GUESTS: STANDARD takes at most 2 guests");
});
