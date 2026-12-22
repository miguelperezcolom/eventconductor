// Chapter 37 (deep dive 20) — the graph editor in real VS Code on the series app's last-suite.ec.yaml, then the series app
// itself: two guests want the last suite and the second waits at the LOCK while a double goes ahead; the first takes it,
// UNLOCK lets the second in, and it reads zero.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
/** A 16:9 frame that fits inside the (widest) properties panel and ends under `last`, starting at a whole field: no
 *  graph beside it, no cut field. */
const panelRect = async (s, vs, last) => {
  const fields = ed(vs).locator('.field'), end = await s.box(last), bottom = end.y + end.height + 5;
  const x = end.x - 14, width = s.vw - x - 4, height = width * 9 / 16;
  for (let i = 0; i < await fields.count(); i++) {
    const f = await s.box(fields.nth(i)).catch(() => null);
    if (f && f.y - 10 >= bottom - height) return { x, y: f.y - 10, width, height };
  }
  return { x, y: bottom - height, width, height };
};
const graph = (s) => s.locator('eventconductor-workflow-graph');
const node = (s, text) => graph(s).locator('g.node').filter({ hasText: text }).first();
/** The process page's tab strip: a zoom on the diagram frames from it down, so it is never cut at the top. */
const tabs = (s) => [s.page.getByText('Steps', { exact: true }).filter({ visible: true }).first(),
  s.page.getByText('Name', { exact: true }).filter({ visible: true }).first()];
const openDiagram = (c, id) => async (page) => {
  await c.open(`/workflow/processes/${id}`, 'text=Diagram')(page);
  await page.getByText('Diagram', { exact: true }).first().click();
  for (let i = 0; i < 25; i++) { await page.clock.runFor(100); await sleep(50); }
};
const stepIs = (c, key, stepId, states) => c.waitFor(async () => {
  const p = await c.processByKey(key); if (!p) return false;
  const steps = await c.api(`/workflow/api/processes/${p.id}/steps`);
  return steps.some((x) => x.stepId === stepId && states.includes(x.status)) && p;
}, `${key} at ${stepId}`);
const ended = (c, key, status) => c.waitFor(async () => { const p = await c.processByKey(key); return p?.status === status && p; }, `${key} ${status}`);
/** The palette's sections from one to another, whole: scrolled into view first (the last ones are below the fold). */
const palette = async (s, vs, from, last) => {
  const section = (name) => ed(vs).locator('.palette-section').filter({ hasText: name }).first();
  await section(last).evaluate((e) => e.scrollIntoView({ block: 'end' }));
  await s.settleFrames(4);
  const a = await s.box(section(from)), b = await s.box(section(last));
  const top = a.y - 2, h = b.y + b.height + 4 - top, w = h * 16 / 9;
  return { x: 0, y: top, width: w, height: h };
};
/** Widen the properties panel as far as it goes. */
const widen = async (s, vs) => {
  const grip = await s.box(ed(vs).locator('.prop-resizer').first());
  await s.moveTo({ x: grip.x + grip.width / 2, y: grip.y + grip.height / 2 }, 0.4);
  await s.drag({ x: grip.x - 380, y: grip.y + grip.height / 2 }, { dur: 0.6 });
  await s.settleFrames(6);
  s.cursor = false;
  await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
};
const STEPS = `jq -r '"\\(.stepId)\\t\\(.status)"' | column -t`;

const guest = (name, type) => `'{"guest": "${name}", "roomType": "${type}"}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('last-suite.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(await palette(s, vs, 'WAITING', 'CONCURRENCY'), { zmax: 3.4, dur: 0.9, pad: 0 });
    await s.untilCue(1, -0.4);
    await s.camera('full', { dur: 0.8 });
    await s.untilCue(2, -1.2);
    s.cursor = true;
    await s.click(vnode(vs, 'Wait my turn'), { dur: 0.7 });
    await s.settleFrames(10);
    await widen(s, vs);
    const key = ed(vs).locator('.field').filter({ hasText: /lock key/i }).first();
    await s.camera(await panelRect(s, vs, key), { zmax: 2.4, dur: 0.9, pad: 0 });
  });

  c.term('wait-start', [['SUITE-1', 'Ana', 'suite'], ['SUITE-2', 'Leo', 'suite'], ['SUITE-3', 'Eva', 'double']]
    .map(([k, g, t]) => `scripts/start.sh last-suite ${k} ${guest(g, t)} | jq -c '{businessKey, variables}'`).join('\n'), SA);
  await stepIs(c, 'SUITE-1', 'card-held', ['PENDING']);
  const leo = await stepIs(c, 'SUITE-2', 'lock-type', ['WAITING_ON_LOCK']);
  await stepIs(c, 'SUITE-3', 'card-held', ['PENDING']);
  c.term('wait-steps', `for k in SUITE-1 SUITE-2 SUITE-3; do echo "$k"; scripts/steps.sh $k | jq -r 'select(.stepId | test("lock-type|card-held")) | "  \\(.stepId)  \\(.status)"'; done`, SA);

  await c.shot('diagram', openDiagram(c, leo.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera([graph(s).locator('g.node'), ...tabs(s)], { zmax: 1.6, dur: 1.0, pad: 40 });
    await s.hold(1.5);
    s.cursor = true;
    await s.moveTo(node(s, 'Wait my turn'), 0.7);
    await s.settleFrames(12);
    s.cursor = false;
    await s.camera([node(s, 'Room requested'), node(s, 'Take the room'), node(s, 'Offered another'), graph(s).locator('.ov-tip').first()], { zmax: 1.7, dur: 0.9, pad: 14 });
  });

  c.term('next-msg', `scripts/message.sh card-held SUITE-1`, SA);
  await ended(c, 'SUITE-1', 'COMPLETED');
  await ended(c, 'SUITE-2', 'COMPLETED');
  c.term('next-ana', `scripts/variables.sh SUITE-1 | jq -c '{guest, left, bookedRoom}'`, SA);
  c.term('next-leo', `scripts/variables.sh SUITE-2 | jq -c '{guest, left, offer}'`, SA);
}
