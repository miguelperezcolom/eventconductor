// Chapter 28 (deep dive 11: WAIT_FOR_MESSAGE) — the graph editor in real VS Code (this checkout's extension) on the
// series app's flight-pickup.ec.yaml, then the series app itself: two guests on one flight wait for its landing and one
// message resumes both; a message that comes before anyone waits is dropped; a flight that never lands reaches the
// deadline and the front desk is asked to call the guest.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const graph = (s) => s.locator('eventconductor-workflow-graph');
const node = (s, text) => graph(s).locator('g.node').filter({ hasText: text }).first();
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
/** A moment as an offset date-time in this machine's zone, to the minute: what a booking system would store. */
const moment = (ms) => {
  const d = new Date(Math.floor(ms / 60000) * 60000);
  const pad = (n) => String(Math.abs(n)).padStart(2, '0');
  const off = -d.getTimezoneOffset();
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}:00`
    + `${off >= 0 ? '+' : '-'}${pad(Math.trunc(off / 60))}:${pad(off % 60)}`;
};
const vars = (o) => `'${JSON.stringify(o).replace(/":/g, '": ').replace(/,"/g, ', "')}'`;
const reached = (c, key, stepId, states) => c.waitFor(async () => {
  const p = await c.processByKey(key); if (!p) return false;
  const steps = await c.api(`/workflow/api/processes/${p.id}/steps`);
  return steps.some((x) => x.stepId === stepId && states.includes(x.status)) && p;
}, `${key} at ${stepId}`, 180000);

export async function run(c) {
  // Off camera, first: Tom's pickup. His flight was due 1 h 58 min ago, so the deadline (two hours after) is two
  // minutes away: by the time the timeout scene is filmed it has been reached.
  await c.api('/workflow/api/processes', { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ definitionId: 'flight-pickup', businessKey: 'PICKUP-3',
      variables: { guest: 'Tom Weber', flight: 'LH1122', scheduledLanding: moment(Date.now() - 118 * 60000) } }) });

  // palette: Waiting & time → the wait → its panel (message name, correlation expression, deadline).
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('flight-pickup.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(ed(vs).locator('.palette-section').filter({ hasText: 'WAITING' }).first(), { zmax: 2.2, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0 });
    await s.untilCue(2, -1.2);
    s.cursor = true;
    await s.click(vnode(vs, 'Wait for the landing'), { dur: 0.7 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const msg = ed(vs).getByText('Message name', { exact: true }).first();
    await msg.evaluate((e) => e.scrollIntoView({ block: 'center' }));
    await s.settleFrames(6);
    const deadline = ed(vs).getByText('Deadline', { exact: true }).first();
    await s.camera([vnode(vs, 'Wait for the landing'), msg, deadline], { zmax: 1.9, dur: 0.9, pad: 40 });
  });

  // run: Ana and Leo, both on IB3170, landing in an hour.
  const landing = moment(Date.now() + 60 * 60000);
  c.term('pick1', `scripts/start.sh flight-pickup PICKUP-1 ${vars({ guest: 'Ana Silva', flight: 'IB3170', scheduledLanding: landing })} | jq -c '{businessKey, status}'`, SA);
  c.term('pick2', `scripts/start.sh flight-pickup PICKUP-2 ${vars({ guest: 'Leo Marin', flight: 'IB3170', scheduledLanding: landing })} | jq -c '{businessKey, status}'`, SA);
  const ana = await reached(c, 'PICKUP-1', 'wait-landing', ['PENDING']);
  await reached(c, 'PICKUP-2', 'wait-landing', ['PENDING']);
  c.term('steps1', `scripts/steps.sh PICKUP-1`, SA);

  // waiting: the step's card says what it waits for.
  await c.shot('waiting', openDiagram(c, ana.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    s.cursor = true;
    await s.moveTo(node(s, 'Wait for the landing'), 0.7);    // hovering a step opens its card (a click would close it)
    await s.settleFrames(12);
    s.cursor = false;                                         // the mouse stays on the step, so its card stays open
    await s.camera([node(s, 'Wait for the landing'), graph(s).locator('.ov-tip').first()], { zmax: 1.9, dur: 0.9, pad: 50 });
  });

  // landed: one message, both guests.
  c.term('landed', `scripts/message.sh flight-landed IB3170 '{"gate": "B12"}'`, SA);
  for (const k of ['PICKUP-1', 'PICKUP-2']) await c.waitFor(async () => (await c.processByKey(k))?.status === 'COMPLETED', `${k} completed`);
  c.term('vars', `for k in PICKUP-1 PICKUP-2; do scripts/variables.sh $k | jq -c '{guest, flight, gate, driver}'; done`, SA);

  // early: the message first, then the booking — the step still waits.
  c.term('early', `scripts/message.sh flight-landed AF1048 '{"gate": "C3"}'`, SA);
  await sleep(1500);
  c.term('pick4', `scripts/start.sh flight-pickup PICKUP-4 ${vars({ guest: 'Eva Klein', flight: 'AF1048', scheduledLanding: moment(Date.now() - 20 * 60000) })} | jq -c '{businessKey, status}'`, SA);
  await reached(c, 'PICKUP-4', 'wait-landing', ['PENDING']);
  c.term('steps4', `scripts/steps.sh PICKUP-4`, SA);

  // timeout: Tom's pickup, past its deadline — the front desk calls.
  const tom = await c.waitFor(async () => { const p = await c.processByKey('PICKUP-3'); return p?.status === 'COMPLETED' && p; }, 'PICKUP-3 completed', 300000);
  await c.shot('timeout', openDiagram(c, tom.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera([graph(s).locator('g.node'), ...tabs(s)], { zmax: 1.6, dur: 1.0, pad: 40 });
    await s.untilCue(1, -0.4);
    s.cursor = true;
    await s.moveTo(node(s, 'Wait for the landing'), 0.7);
    await s.settleFrames(12);
    s.cursor = false;
    await s.camera([node(s, 'Wait for the landing'), node(s, 'Call the guest'), graph(s).locator('.ov-tip').first()], { zmax: 1.8, dur: 0.9, pad: 60 });
  });
}
