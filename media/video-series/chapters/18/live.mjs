// Chapter 18 (deep dive 1: step inputs and outputs) — what is really run and filmed: the graph editor in real VS Code
// (the EventConductor extension from the Marketplace) on a scratch copy of the series app, then the series app itself
// (examples/video-series, take-deposit.ec.yaml) with its fake payment provider, which keeps what the worker sent.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ALBA = `'{"guest": "Alba Ruiz", "cardNumber": "4111 1111 1111 1111", "booking": {"deposit": 120, "room": "214", "nights": 3}}'`;
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};

export async function run(c) {
  await c.vscodeShot('panel', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('take-deposit.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.6);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.7, dur: 1.0 });
    await s.untilCue(1, -1.4);
    s.cursor = true;
    await s.click(vnode(vs, 'Charge the deposit'), { dur: 0.8 });
    await s.settleFrames(10);
    const inp = ed(vs).getByText('Only these reach the worker', { exact: false }).first();
    await inp.evaluate((e) => e.scrollIntoView({ block: 'center' }));
    await s.settleFrames(8);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    // The panel's Input and Output tables, whole: nothing of the graph half-cut at the edge.
    await s.camera([ed(vs).locator('[data-io="input"]').first(), ed(vs).getByText('Only these are written', { exact: false }).first()], { zmax: 2.0, dur: 0.9, pad: 50 });
  });

  c.term('dep-1', `scripts/start.sh take-deposit DEP-1 ${ALBA} | jq '{businessKey, status}'`, SA);
  await c.waitFor(async () => (await c.processByKey('DEP-1'))?.status === 'COMPLETED', 'DEP-1 completed');
  c.term('provider', `curl -s $ENGINE/fake/payments/last | jq`, SA);
  c.term('vars', `scripts/variables.sh DEP-1 | jq '{cardNumber, depositId, depositTakenAt, status, providerTrace}'`, SA);
}
