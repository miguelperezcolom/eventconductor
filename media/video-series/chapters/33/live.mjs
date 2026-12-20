// Chapter 33 (deep dive 16: REPLY) — the graph editor in real VS Code on the series app's restaurant-table.ec.yaml,
// then the series app itself, invoked over HTTP by callers that wait: Lena's table is confirmed while the process
// still tells the kitchen; Marco's time is full (an answer, 200); a restaurant that does not exist fails the step
// (502); and Lena's question asked twice with one Idempotency-Key gets one process and the same answer.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
/** A 16:9 frame inside the properties panel, from the Name field down to `last`: no graph, no cut field. */
const panelRect = async (s, vs, last) => {
  const name = await s.box(ed(vs).locator('.field').nth(1)), end = await s.box(last);
  const y = name.y - 14, h = end.y + end.height + 14 - y;
  return { x: name.x - 14, y, width: h * 16 / 9, height: h };
};
const STEPS = `jq -r '"\\(.stepId)\\t\\(.status)"' | column -t`;
const LENA = `'{"restaurant": "terrace", "time": "21:00", "guests": 2}'`;
const MARCO = `'{"restaurant": "terrace", "time": "20:30", "guests": 4}'`;
const INES = `'{"restaurant": "rooftop", "time": "21:00", "guests": 2}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('restaurant-table.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    // The palette from x=0 to just short of the first node: no letter of the graph cut at the edge.
    const flow = await s.box(ed(vs).locator('.palette-section').filter({ hasText: 'REPLY' }).first());
    const first = await s.box(vnode(vs, 'Table requested'));
    const pw = Math.min(first.x - 24, flow.x + flow.width + 260);
    await s.camera({ x: 0, y: flow.y - 8, width: pw, height: pw * 9 / 16 }, { zmax: 3.2, dur: 0.9, pad: 0 });
    await s.untilCue(1, -0.5);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0 });
    await s.untilCue(2, -1.2);
    s.cursor = true;
    await s.click(vnode(vs, 'Confirm the table'), { dur: 0.7 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const expr = ed(vs).locator(`.field:has(input[placeholder="{'id': bookingId}"])`).first();
    await s.camera(await panelRect(s, vs, expr), { zmax: 1.9, dur: 0.9, pad: 0 });
  });

  c.term('yes-ask', `scripts/ask.sh restaurant-table TABLE-1 ${LENA}`, SA);
  c.term('yes-steps', `scripts/steps.sh TABLE-1 | grep -E 'confirm-table|tell-kitchen' | ${STEPS}`, SA);
  await c.waitFor(async () => (await c.processByKey('TABLE-1'))?.status === 'COMPLETED', 'TABLE-1 completed');
  c.term('yes-later', `scripts/steps.sh TABLE-1 | grep -E 'tell-kitchen|done' | ${STEPS}`, SA);

  c.term('no-ask', `scripts/ask.sh restaurant-table TABLE-2 ${MARCO}`, SA);
  c.term('fail-ask', `scripts/ask.sh restaurant-table TABLE-3 ${INES}`, SA);

  c.term('again-ask', `scripts/ask.sh restaurant-table TABLE-1 ${LENA}`, SA);
  c.term('again-count', `curl -s "$ENGINE/workflow/api/processes?businessKey=TABLE-1" | jq -c '.content | map({businessKey, status})'`, SA);
}
