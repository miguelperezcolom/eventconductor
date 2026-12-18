// Chapter 21 (deep dive 4: START and END) — the graph editor in real VS Code (the EventConductor extension) on a
// scratch copy of the series app, then the series app itself (examples/video-series): a webhook that starts
// booking-onboarding through its trigger, and date-change run twice — Alba accepts (the plain END), Bruno keeps his
// original dates (the END with compensate: true, which rolls the change back).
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
const status = (key) => `curl -s "$ENGINE/workflow/api/processes/by-key?businessKey=${key}" | jq -c '{businessKey, status}'`;
const ask = (key, json) => `scripts/start.sh date-change ${key} '${json}' | jq -c '{businessKey, status}'`;
const answer = (key, a) => `scripts/message.sh guest-answered ${key} '{"answer": "${a}"}' && sleep 1 && ${status(key)}`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('date-change.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(ed(vs).locator('.palette-section').filter({ hasText: 'FLOW' }).first(), { zmax: 2.2, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0 });
    await s.untilCue(3, -0.6);
    s.cursor = true;
    await s.click(vnode(vs, 'Original dates kept'), { dur: 0.7 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const roll = ed(vs).getByText('Compensate (roll back)', { exact: true }).first();
    await roll.evaluate((e) => e.scrollIntoView({ block: 'center' }));
    await s.settleFrames(6);
    // The panel alone, from its header to the two checkboxes: the END itself is under the panel.
    await s.camera([ed(vs).getByText('Step Properties', { exact: true }).first(), roll], { zmax: 1.8, dur: 1.0, pad: 60 });
  });

  c.term('webhook', 'scripts/webhook.sh CM-2104 Carla 2026-12-28', SA);
  await c.waitFor(async () => (await c.processByKey('booking-onboarding-CM-2104'))?.status === 'COMPLETED', 'onboarding completed');
  c.term('onboarded', status('booking-onboarding-CM-2104'), SA);

  c.term('alba', ask('DATES-1', '{"guest": "Alba Ruiz", "room": "214"}'), SA);
  await sleep(1500);
  c.term('alba-yes', answer('DATES-1', 'accept'), SA);
  c.term('bruno', ask('DATES-2', '{"guest": "Bruno Costa", "room": "305"}'), SA);
  await sleep(1500);
  c.term('bruno-keep', answer('DATES-2', 'keep'), SA);
  const bruno = await c.waitFor(async () => { const x = await c.processByKey('DATES-2'); return x?.status === 'COMPENSATED' && x; }, 'DATES-2 compensated');

  await c.shot('diagram', openDiagram(c, bruno.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.6);
    // The nodes, with the frame pushed down so the tab row above the graph stays out of the zoom, not half-cut.
    const rs = await graph(s).locator('g.node').evaluateAll((es) => es.map((e) => { const r = e.getBoundingClientRect(); return { x: r.x, y: r.y, r: r.right, b: r.bottom }; }).filter((r) => r.r > r.x));
    const x = Math.min(...rs.map((r) => r.x)), y = Math.min(...rs.map((r) => r.y));
    await s.camera({ x, y, width: Math.max(...rs.map((r) => r.r)) - x, height: Math.max(...rs.map((r) => r.b)) - y + 320 }, { zmax: 1.6, dur: 1.0, pad: 60 });
    await s.until(s.dur - 1.6);
    await s.camera('full', { dur: 0.9 });
  });
}
