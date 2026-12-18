// Chapter 22 (deep dive 5: FORK and JOIN) — the graph editor in real VS Code (this checkout's extension) on a scratch
// copy of the series app, then the series app itself (examples/video-series, room-for-arrival.ec.yaml): the minibar
// and the welcome pack are done at once; the cleaning waits for housekeeping's message, and so does the AND join.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ALBA = `'{"guest": "Alba Ruiz", "room": "214"}'`;
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const graph = (s) => s.locator('eventconductor-workflow-graph');
/** The process page's tab strip: a zoom on the diagram frames from it down, so it is never cut at the top. */
const tabs = (s) => [s.page.getByText('Steps', { exact: true }).filter({ visible: true }).first(),
  s.page.getByText('Name', { exact: true }).filter({ visible: true }).first()];
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
const openDiagram = (c, id) => async (page) => {
  await c.open(`/workflow/processes/${id}`, 'text=Diagram')(page);
  await page.getByText('Diagram', { exact: true }).first().click();
  for (let i = 0; i < 25; i++) { await page.clock.runFor(100); await sleep(50); }
};

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('room-for-arrival.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(ed(vs).locator('.palette-section').filter({ hasText: 'DECISIONS' }).first(), { zmax: 2.2, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0 });
    await s.untilCue(2, -1.2);
    s.cursor = true;
    await s.click(vnode(vs, 'All three done'), { dur: 0.7 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const label = ed(vs).getByText('Join type', { exact: true }).first();
    await label.evaluate((e) => e.scrollIntoView({ block: 'center' }));
    await s.settleFrames(6);
    // The whole graph and the panel's Join type: nothing half-cut at the left edge.
    await s.camera([ed(vs).locator('g.node'), label, ed(vs).locator('select').filter({ hasText: 'AND — wait for all' }).first()], { zmax: 1.9, dur: 0.9, pad: 40 });
  });

  c.term('arrival', `scripts/start.sh room-for-arrival ARRIVAL-1 ${ALBA} | jq '{businessKey, status}'`, SA);
  const p = await c.waitFor(async () => {
    const x = await c.processByKey('ARRIVAL-1'); if (!x) return null;
    const steps = await c.api(`/workflow/api/processes/${x.id}/steps`);
    return steps.filter((st) => ['fill-minibar', 'place-welcome-pack'].includes(st.stepId) && st.status === 'COMPLETED').length === 2 && x;
  }, 'ARRIVAL-1 two branches done');
  c.term('steps1', `scripts/steps.sh ARRIVAL-1`, SA);

  await c.shot('waiting', openDiagram(c, p.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.6);
    await s.camera([graph(s).locator('g.node'), ...tabs(s)], { zmax: 1.6, dur: 1.0, pad: 40 });
  });

  c.term('message', `scripts/message.sh room-clean 214`, SA);
  await c.waitFor(async () => (await c.processByKey('ARRIVAL-1'))?.status === 'COMPLETED', 'ARRIVAL-1 completed');
  c.term('steps2', `scripts/steps.sh ARRIVAL-1`, SA);

  await c.shot('done', openDiagram(c, p.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.6);
    await s.camera([graph(s).locator('g.node'), ...tabs(s)], { zmax: 1.6, dur: 1.0, pad: 40 });
  });
}
