// Chapter 36 (deep dive 19) — the graph editor in real VS Code on the series app's room-setup.ec.yaml, then the series app
// itself: a room with three extras whose worker adds six steps to the process, the console's diagram of it, and a plan
// past maxSteps, refused as a whole.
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

const ANA = `'{"guest": "Ana Silva", "room": "305", "extras": ["cot", "flowers", "cake"]}'`;
const LONG = `'{"guest": "Leo Marin", "room": "306", "extras": ["cot", "flowers", "cake", "wine", "fruit", "robe", "kettle", "iron", "fan"]}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('room-setup.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(await palette(s, vs, 'DECISIONS', 'COMPOSITION'), { zmax: 3.4, dur: 0.9, pad: 0 });
    await s.untilCue(1, -0.4);
    await s.camera('full', { dur: 0.7 });
    await s.camera([vnode(vs, 'Extras asked'), vnode(vs, 'Plan the room')], { zmax: 2.2, dur: 0.9, pad: 160 });
  });

  c.term('run-start', `scripts/start.sh room-setup SETUP-1 ${ANA} | jq -c '{businessKey, status}'`, SA);
  const ana = await ended(c, 'SETUP-1', 'COMPLETED');
  c.term('run-steps', `scripts/steps.sh SETUP-1 | ${STEPS}`, SA);
  c.term('run-vars', `scripts/variables.sh SETUP-1 | jq -c '{planned, reception}'`, SA);

  await c.shot('diagram', openDiagram(c, ana.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera([graph(s).locator('g.node'), ...tabs(s)], { zmax: 1.6, dur: 1.0, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera([node(s, 'Plan the room'), node(s, 'Bring: cot'), node(s, 'Check the cot'), node(s, 'Bring: flowers'), node(s, 'Bring: cake'), node(s, 'All set')], { zmax: 2.2, dur: 0.9, pad: 40 });
  });

  c.term('guard-start', `scripts/start.sh room-setup SETUP-2 ${LONG} | jq -c '{businessKey, status}'`, SA);
  await ended(c, 'SETUP-2', 'ERROR');
  c.term('guard-steps', `scripts/steps.sh SETUP-2 | ${STEPS}`, SA);
  c.term('guard-logs', `scripts/logs.sh SETUP-2 'rejected'`, SA);
}
