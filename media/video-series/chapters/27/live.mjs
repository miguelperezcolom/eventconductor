// Chapter 27 (deep dive 10: TIMER) — the graph editor in real VS Code on the series app's pre-arrival.ec.yaml, then
// the series app itself: Marta arrives in three days and twenty seconds, so "three days before" is twenty seconds
// away and fires on camera; then "a day to pay" (20 seconds here). Jonas books two days ahead: "three days before" is
// already past, and fires at once (ifPast: fire). The app runs with a 1 s deadline scan (appArgs) so the timers fire
// within a second of their moment rather than the default 10.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const graph = (s) => s.locator('eventconductor-workflow-graph');
const node = (s, text) => graph(s).locator('g.node').filter({ hasText: text }).first();
const tab = (s, name) => s.page.getByText(name, { exact: true }).filter({ visible: true }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
const openTab = (c, id, name) => async (page) => {
  await c.open(`/workflow/processes/${id}`, `text=${name}`)(page);
  await page.getByText(name, { exact: true }).first().click();
  for (let i = 0; i < 25; i++) { await page.clock.runFor(100); await sleep(50); }
};
/** A wall-clock date-time in the hotel's zone, `ms` from now: what a booking's arrival looks like. */
const madrid = (ms) => new Intl.DateTimeFormat('sv-SE', { timeZone: 'Europe/Madrid', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }).format(new Date(Date.now() + ms)).replace(' ', 'T');
const DAY = 86400000;
const STEPS = `jq -r '"\\(.stepId)\\t\\(.status)"' | column -t`;
const stepStatus = async (c, key, stepId) => {
  const p = await c.processByKey(key); if (!p) return null;
  const steps = await c.api(`/workflow/api/processes/${p.id}/steps`);
  return steps.find((x) => x.stepId === stepId)?.status;
};

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('pre-arrival.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(ed(vs).locator('.palette-section').filter({ hasText: 'WAITING' }).first(), { zmax: 2.2, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera('full', { dur: 1.0 });
    await s.untilCue(1, 1.6);
    await s.camera([vnode(vs, 'Booking confirmed'), vnode(vs, 'A day to pay')], { zmax: 1.8, dur: 0.9, pad: 50 });
    await s.untilCue(2, -0.8);
    s.cursor = true;
    await s.click(vnode(vs, 'Three days before'), { dur: 0.7 });
    await s.settleFrames(10);
    // Wider panel, so the Until line is read whole.
    const grip = await s.box(ed(vs).locator('.prop-resizer').first());
    await s.moveTo({ x: grip.x + grip.width / 2, y: grip.y + grip.height / 2 }, 0.4);
    await s.drag({ x: grip.x + grip.width / 2 - 120, y: grip.y + grip.height / 2 }, { dur: 0.6 });
    await s.settleFrames(6);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const dur = ed(vs).getByText('Duration', { exact: true }).first();
    await dur.evaluate((e) => e.scrollIntoView({ block: 'center' }));
    await s.settleFrames(6);
    await s.camera([dur, ed(vs).locator('input[title="Edit the until block in the YAML"]').first()], { zmax: 2.0, dur: 0.9, pad: 70 });
  });

  // runs: Marta (due in 20 s), then the same process 20 s later, then Jonas (already past: at once).
  const arrival = madrid(3 * DAY + 20000);
  c.term('marta', `scripts/start.sh pre-arrival ARR-1 '{"guest": "Marta Ruiz", "arrival": "${arrival}"}' | jq -c '{businessKey, status}'`, SA);
  await c.waitFor(async () => (await stepStatus(c, 'ARR-1', 'three-days-before')) === 'PENDING', 'ARR-1 waiting');
  c.term('armed', `scripts/logs.sh ARR-1 'Timer armed'`, SA);
  await c.waitFor(async () => (await stepStatus(c, 'ARR-1', 'remind-balance')) === 'COMPLETED', 'ARR-1 reminded', 60000);
  c.term('fired', `scripts/steps.sh ARR-1 | ${STEPS}`, SA);
  c.term('jonas', `scripts/start.sh pre-arrival ARR-2 '{"guest": "Jonas Berg", "arrival": "${madrid(2 * DAY)}"}' > /dev/null; sleep 1; scripts/steps.sh ARR-2 | ${STEPS}`, SA);

  const marta = await c.waitFor(async () => { const x = await c.processByKey('ARR-1'); return x?.status === 'COMPLETED' && x; }, 'ARR-1 completed', 90000);

  // console: the finished process's diagram, then its messages — armed and fired, twice.
  await c.shot('console', openTab(c, marta.id, 'Diagram'), async (s) => {
    s.cursor = false;
    for (let i = 0; i < 25; i++) { await s.page.clock.runFor(100); await sleep(50); }
    await s.cameraNow('full');
    await s.hold(0.5);
    // From x=0 and the tab row down to the nodes: the zoom keeps the tabs whole and cuts no letter at its edges.
    const dt = await s.box(tab(s, 'Diagram')), end = await s.box(node(s, 'Ready for arrival'));
    await s.camera({ x: 0, y: dt.y - 14, width: end.x + end.width + 40, height: end.y + end.height + 40 - (dt.y - 14) }, { zmax: 1.6, dur: 1.0, pad: 10 });
    await s.untilCue(1, -0.9);
    await s.camera('full', { dur: 0.6 });
    s.cursor = true;
    await s.click(tab(s, 'Messages'), { dur: 0.6 });
    await s.settleFrames(14);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const tb = await s.box(tab(s, 'Messages'));
    const last = await s.rowBox(s.page.getByText(/Timer fired/).filter({ visible: true }).last(), { before: 1500, span: 2400 });
    await s.camera({ x: 0, y: tb.y - 12, width: last.x + last.width, height: last.y + last.height - tb.y + 24 }, { zmax: 1.6, dur: 1.0, pad: 16 });
  });
}
