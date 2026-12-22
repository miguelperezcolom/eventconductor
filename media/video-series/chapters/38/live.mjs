// Chapter 38 (deep dive 21) — the graph editor in real VS Code on the series app's member-account.ec.yaml, then the series
// app itself: a loyalty account, one run per month under one business key, the runs linked in REST and in the console,
// and the last one when the member leaves.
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

const M7 = `'{"member": "M-7", "month": 1, "active": true, "lastMail": "welcome"}'`;
const runs = async (c) => (await c.api('/workflow/api/processes?businessKey=ACCOUNT-1&size=50')).content;
const waits = (c, n) => c.waitFor(async () => {
  const all = await runs(c); if (all.length !== n) return false;
  const live = all.find((p) => p.status === 'RUNNING'); if (!live) return false;
  return (await c.api(`/workflow/api/processes/${live.id}/steps`)).some((x) => x.stepId === 'month-closed' && x.status === 'PENDING');
}, `run ${n} waiting`);

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('member-account.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    // from the search box to just above People & AI: wider, the first node would be cut at the edge.
    const box = await s.box(ed(vs).locator('input[type=search]').first());
    const people = await s.box(ed(vs).locator('.palette-section').filter({ hasText: 'PEOPLE' }).first());
    const top = box.y - 8, h = people.y - 2 - top;
    await s.camera({ x: 0, y: top, width: h * 16 / 9, height: h }, { zmax: 3.8, dur: 0.9, pad: 0 });
    await s.untilCue(1, -0.4);
    await s.camera('full', { dur: 0.8 });
    await s.untilCue(2, -1.2);
    s.cursor = true;
    await s.click(vnode(vs, 'Next month'), { dur: 0.7 });
    await s.settleFrames(10);
    await widen(s, vs);
    const carried = ed(vs).locator('.field').filter({ hasText: /carried variables/i }).first();
    await s.camera(await panelRect(s, vs, carried), { zmax: 2.4, dur: 0.9, pad: 0 });
  });

  c.term('run-start', `scripts/start.sh member-account ACCOUNT-1 ${M7} | jq -c '{businessKey, status}'`, SA);
  await waits(c, 1);
  const close = `scripts/message.sh month-closed M-7`;
  const january = await c.processByKey('ACCOUNT-1');
  c.term('run-msgs', close + ' && sleep 2 && ' + close, SA);
  await waits(c, 3);
  c.term('run-runs', `scripts/runs.sh ACCOUNT-1`, SA);

  const february = (await c.api(`/workflow/api/processes/${january.id}`)).continuedAs;
  await c.shot('links', c.open(`/workflow/processes/${february}`, 'text=Diagram'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(1.2);
    // wide enough for the second id, whose label is all the locator would measure.
    const label = await s.box(s.page.getByText('Continued as run').first());
    const width = label.x * 1.42;
    await s.camera({ x: 0, y: 0, width, height: width * 9 / 16 }, { zmax: 2.2, dur: 0.9, pad: 0 });
  });

  c.term('last-vars', `scripts/variables.sh ACCOUNT-1`, SA);
  c.term('last-msg', `scripts/message.sh month-closed M-7 '{"active": false}'`, SA);
  await c.waitFor(async () => (await runs(c)).every((p) => p.status === 'COMPLETED'), 'ACCOUNT-1 closed');
  c.term('last-runs', `scripts/runs.sh ACCOUNT-1 | tail -1`, SA);
}
