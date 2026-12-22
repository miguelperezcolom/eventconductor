// Chapter 25 (deep dive 8: Workers I — writing one) — no browser shots: code (the task module's pom, the checkout
// worker in examples/video-series/.../workers/checkout/CheckoutTasks.java) and two runs on the series app
// (checkout-extras.ec.yaml). The card gateway stand-in (fakes/FakeCardGateway) loses the answer to every new charge,
// so the retry has to find it by its idempotency key; a card ending in 0002 is declined.
const SA = { cwd: 'examples/video-series' };
const CLARA = `'{"guest": "Clara Novak", "room": "412", "card": "visa-4242", "amount": "64.50"}'`;
const TOM = `'{"guest": "Tom Weber", "room": "118", "card": "visa-0002", "amount": "38.00"}'`;

export async function run(c) {
  c.term('out-1', `scripts/start.sh checkout-extras OUT-1 ${CLARA} | jq '{businessKey, status}'`, SA);
  await c.waitFor(async () => { const x = await c.processByKey('OUT-1'); return x?.status === 'COMPLETED' && x; }, 'OUT-1 completed', 60000);
  c.term('steps-1', `scripts/steps.sh OUT-1`, SA);
  c.term('charges', `scripts/charges.sh`, SA);

  c.term('out-2', `scripts/start.sh checkout-extras OUT-2 ${TOM} | jq '{businessKey, status}'`, SA);
  await c.waitFor(async () => { const x = await c.processByKey('OUT-2'); return x?.status === 'ERROR' && x; }, 'OUT-2 in error', 60000);
  c.term('steps-2', `scripts/steps.sh OUT-2`, SA);
  c.term('incident', `curl -s $ENGINE/workflow/api/incidents | jq -c '.incidents[] | {stepId, sampleError, processes}'`,
    { ...SA, show: `curl -s localhost:8096/workflow/api/incidents | jq -c '.incidents[] | {stepId, sampleError, processes}'` });
}
