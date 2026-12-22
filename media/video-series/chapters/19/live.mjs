// Chapter 19 (deep dive 2: ACTION) — the graph editor in real VS Code (the extension from the Marketplace) on a
// scratch copy of the series app, then the series app itself (examples/video-series, room-key.ec.yaml): the key
// encoder (DeepDiveHandlers) is busy for the first two tries; the engine retries with its backoff.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const BRUNO = `'{"guest": "Bruno Costa", "room": "305"}'`;
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const graph = (s) => s.locator('eventconductor-workflow-graph');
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
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('room-key.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    const action = ed(vs).locator('.palette-item').filter({ hasText: 'ACTION' }).first();
    await s.camera(ed(vs).locator('.palette-section').filter({ hasText: 'WORK' }).first(), { zmax: 2.2, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.6);
    await s.camera('full', { dur: 0.7 });
    s.cursor = true;
    const canvas = await s.box(ed(vs));
    await s.moveTo(action, 0.6);
    await s.drag({ x: canvas.x + canvas.width * 0.55, y: canvas.y + canvas.height * 0.78 }, { dur: 1.0 });
    await s.settleFrames(12);
    const close = ed(vs).locator('button.close-btn:visible').first();   // the panel covers the right of the graph
    if (await close.count()) await s.click(close, { dur: 0.5 });
    await s.settleFrames(6);
    // …and wired in: Shift-drag from the step before it draws the link, so no step is left floating.
    await s.moveTo(vnode(vs, 'Send the key'), 0.6);
    await s.drag(vnode(vs, 'New Action'), { dur: 0.9, shift: true });
    await s.settleFrames(8);
    if (await close.count()) await s.click(close, { dur: 0.4 });
    await s.settleFrames(4);
    await s.untilCue(2, -0.3);
    s.cursor = false;
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 0.9 });
    await s.untilCue(3, -1.2);
    s.cursor = true;
    await s.click(vnode(vs, 'Encode the room key'), { dur: 0.7 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    await ed(vs).getByText('Timeout (ms)', { exact: true }).first().evaluate((e) => e.scrollIntoView({ block: 'start' }));
    await s.settleFrames(6);
    await s.camera([ed(vs).getByText('Timeout (ms)', { exact: true }).first(), ed(vs).getByText('Topic', { exact: true }).first()], { zmax: 2.0, dur: 0.9, pad: 120 });
  });

  c.term('key-1', `scripts/start.sh room-key KEY-1 ${BRUNO} | jq '{businessKey, status}'`, SA);
  const p = await c.waitFor(async () => { const x = await c.processByKey('KEY-1'); return x?.status === 'COMPLETED' && x; }, 'KEY-1 completed', 60000);
  c.term('steps', `scripts/steps.sh KEY-1`, SA);
  c.term('vars', `scripts/variables.sh KEY-1 | jq`, SA);

  await c.shot('diagram', openDiagram(c, p.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.8);
    await s.camera(graph(s).locator('g.node'), { zmax: 1.6, dur: 1.0 });
  });
}
