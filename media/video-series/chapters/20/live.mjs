// Chapter 20 (deep dive 3: CHOICE) — the graph editor in real VS Code (the extension from the Marketplace) on a
// scratch copy of the series app, then the series app itself (examples/video-series, late-checkout.ec.yaml): three
// guests, three ways out.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const graph = (s) => s.locator('eventconductor-workflow-graph');
const node = (s, text) => graph(s).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
const openDiagram = (c, id) => async (page) => {
  await c.open(`/workflow/processes/${id}`, 'text=Diagram')(page);
  await page.getByText('Diagram', { exact: true }).first().click();
  for (let i = 0; i < 25; i++) { await page.clock.runFor(100); await sleep(50); }
};
const guest = (key, json) => `scripts/start.sh late-checkout ${key} '${json}' > /dev/null && sleep 1 && scripts/variables.sh ${key} | jq -c '{guest, tier, hours, answer}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('late-checkout.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(ed(vs).locator('.palette-section').filter({ hasText: 'DECISIONS' }).first(), { zmax: 2.2, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0 });
    s.cursor = true;
    await s.click(vnode(vs, 'Which late checkout?'), { dur: 0.7 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    await s.untilCue(2, -0.3);
    await s.camera([vnode(vs, 'Which late checkout?'), vnode(vs, 'Grant it free'), vnode(vs, 'Offer to keep')], { zmax: 1.8, dur: 1.0, pad: 90 });
  });

  c.term('ana', guest('LATE-1', '{"guest": "Ana", "tier": "gold", "hours": 3}'), SA);
  c.term('ben', guest('LATE-2', '{"guest": "Ben", "tier": "silver", "hours": 2}'), SA);
  c.term('cy', guest('LATE-3', '{"guest": "Cy", "tier": "silver", "hours": 5}'), SA);
  const ben = await c.waitFor(async () => { const x = await c.processByKey('LATE-2'); return x?.status === 'COMPLETED' && x; }, 'LATE-2 completed');

  await c.shot('diagram', openDiagram(c, ben.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.6);
    await s.camera([node(s, 'Which late checkout?'), node(s, 'Offer it for a fee'), node(s, 'Guest answered')], { zmax: 1.7, dur: 1.0, pad: 90 });
    await s.until(s.dur - 1.6);
    await s.camera('full', { dur: 0.9 });
  });
}
