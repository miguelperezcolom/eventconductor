// Chapter 34 (deep dive 17: PROCESS) — the graph editor in real VS Code on the series app's group-checkin.ec.yaml, then
// the series app itself: three rooms, three child processes (room-checkin), their keys collected in order and nothing
// else crossing over; then a room that does not exist: its child fails, its sibling is rolled back, the step fails.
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
const STEPS = `jq -r '"\\(.stepId)\\t\\(.status)"' | column -t`;
const ACME = `'{"cardToken": "tok-9", "rooms": [{"number": "201", "guest": "Lena"}, {"number": "202", "guest": "Marco"}, {"number": "203", "guest": "Inés"}]}'`;
const BAD = `'{"cardToken": "tok-9", "rooms": [{"number": "204", "guest": "Omar"}, {"number": "999", "guest": "Nora"}]}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('group-checkin.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    // The palette from x=0 to just short of the first node, above the status bar: no letter cut at the edge.
    const section = (name) => s.box(ed(vs).locator('.palette-section').filter({ hasText: name }).first());
    const first = await s.box(vnode(vs, 'Group at reception'));
    // ...and ending right above the Concurrency section, so no row is cut at the bottom either.
    const conc = await section('CONCURRENCY');
    const top = (await section('WAITING')).y - 6, pw = Math.min(first.x - 24, (conc.y - 3 - top) * 16 / 9);
    await s.camera({ x: 0, y: top, width: pw, height: pw * 9 / 16 }, { zmax: 3.2, dur: 0.9, pad: 0 });
    await s.untilCue(1, -0.5);
    await s.camera('full', { dur: 0.8 });
    await s.untilCue(2, -1.2);
    s.cursor = true;
    await s.click(vnode(vs, 'Check in rooms'), { dur: 0.7 });
    await s.settleFrames(10);
    const grip = await s.box(ed(vs).locator('.prop-resizer').first());
    await s.moveTo({ x: grip.x + grip.width / 2, y: grip.y + grip.height / 2 }, 0.4);
    await s.drag({ x: grip.x - 380, y: grip.y + grip.height / 2 }, { dur: 0.6 });
    await s.settleFrames(6);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const out = ed(vs).locator('.field:has(input[placeholder="total, invoiceId"])').first();
    await s.camera(await panelRect(s, vs, out), { zmax: 2.4, dur: 0.9, pad: 0 });
  });

  c.term('group-start', `scripts/start.sh group-checkin GROUP-1 ${ACME} | jq -c '{businessKey, status}'`, SA);
  await c.waitFor(async () => (await c.processByKey('GROUP-1'))?.status === 'COMPLETED', 'GROUP-1 completed');
  c.term('group-children', `scripts/children.sh GROUP-1`, SA);
  c.term('group-vars', `scripts/variables.sh GROUP-1 | jq -c '{keys, registration}'`, SA);

  c.term('fail-start', `scripts/start.sh group-checkin GROUP-2 ${BAD} | jq -c '{businessKey, status}'`, SA);
  await c.waitFor(async () => (await c.processByKey('GROUP-2'))?.status === 'ERROR', 'GROUP-2 failed');
  await sleep(1500);
  c.term('fail-logs', `scripts/logs.sh GROUP-2 'Iteration'`, SA);
  c.term('fail-children', `scripts/children.sh GROUP-2`, SA);
}
