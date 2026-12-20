// Chapter 32 (deep dive 15: PUBLISH_EVENT and SEND_MESSAGE) — the graph editor in real VS Code on the series app's
// booking-confirmed.ec.yaml, then the series app itself: Lena's spa treatment waits (spa-hold) until her booking is
// confirmed; the confirmation publishes an event (seen by the app's stand-in subscriber, GET /fake/events) and sends
// the spa a message carrying only the confirmation. Omar's booking is confirmed before his spa request exists: the
// message is dropped (not kept), and the spa waits until the message is sent again over the message API.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
/** A 16:9 frame inside the properties panel, from the Name field down to `last`: no graph, no cut field. */
const panelRect = async (s, vs, last) => {
  const name = await s.box(ed(vs).locator('.field').nth(1)), end = await s.box(last);
  const y = name.y - 14, h = end.y + end.height + 14 - y;
  return { x: name.x - 14, y, width: h * 16 / 9, height: h };
};
const STEPS = `jq -r '"\\(.stepId)\\t\\(.status)"' | column -t`;
const stepStatus = async (c, key, stepId) => {
  const p = await c.processByKey(key); if (!p) return null;
  const steps = await c.api(`/workflow/api/processes/${p.id}/steps`);
  return steps.find((x) => x.stepId === stepId)?.status;
};
const LENA_SPA = `'{"guest": "Lena Fischer", "bookingRef": "BK-1042", "treatment": "hot stone massage", "checkIn": "2026-12-22"}'`;
const LENA = `'{"guest": "Lena Fischer", "bookingRef": "BK-1042", "checkIn": "2026-12-22", "deposit": "120"}'`;
const OMAR = `'{"guest": "Omar Haddad", "bookingRef": "BK-1043", "checkIn": "2026-12-23", "deposit": "90"}'`;
const OMAR_SPA = `'{"guest": "Omar Haddad", "bookingRef": "BK-1043", "treatment": "facial", "checkIn": "2026-12-23"}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('booking-confirmed.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    // The section with the first two nodes beside it, whole: a frame that cuts no node at its edge.
    await s.camera([ed(vs).locator('.palette-section').filter({ hasText: 'INTEGRATIONS' }).first(), vnode(vs, 'Confirm booking')], { zmax: 2.2, dur: 0.9, pad: 30 });
    await s.untilCue(1, -1.0);
    s.cursor = true;
    await s.camera('full', { dur: 0.6 });
    await s.click(vnode(vs, 'Announce it'), { dur: 0.7 });
    await s.settleFrames(10);
    // Wider panel, so the event's type and destination are read whole.
    const grip = await s.box(ed(vs).locator('.prop-resizer').first());
    await s.moveTo({ x: grip.x + grip.width / 2, y: grip.y + grip.height / 2 }, 0.4);
    await s.drag({ x: grip.x + grip.width / 2 - 380, y: grip.y + grip.height / 2 }, { dur: 0.6 });
    await s.settleFrames(6);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const ev = ed(vs).locator('.field:has(input[title="Edit the event block in the YAML"])').first();
    await s.camera(await panelRect(s, vs, ev), { zmax: 1.9, dur: 0.9, pad: 0 });
    await s.untilCue(2, -1.2);
    await s.camera('full', { dur: 0.6 });
    s.cursor = true;
    // The open panel covers the right of the graph: close it, then pick the SEND_MESSAGE.
    await s.click(ed(vs).locator('button[title="Close properties"]').first(), { dur: 0.5 });
    await s.settleFrames(10);
    await s.click(vnode(vs, 'Tell the spa'), { dur: 0.7 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const vars = ed(vs).locator('.field:has(input[placeholder="bookingId, status"])').first();
    await s.camera(await panelRect(s, vs, vars), { zmax: 1.9, dur: 0.9, pad: 0 });
  });

  // Lena: the spa waits; the confirmation announces the booking and tells the spa.
  c.term('lena-spa', `scripts/start.sh spa-hold SPA-1042 ${LENA_SPA} > /dev/null; sleep 1; scripts/steps.sh SPA-1042 | ${STEPS}`, SA);
  await c.waitFor(async () => (await stepStatus(c, 'SPA-1042', 'wait-booking')) === 'PENDING', 'SPA-1042 waiting');
  c.term('lena-confirm', `scripts/start.sh booking-confirmed BK-1042 ${LENA} > /dev/null; sleep 2; scripts/steps.sh BK-1042 | ${STEPS}`, SA);
  await c.waitFor(async () => (await c.processByKey('SPA-1042'))?.status === 'COMPLETED', 'SPA-1042 completed');
  c.term('lena-event', `scripts/event-inbox.sh | jq '.[-1] | {eventId, destination, eventType, key, data: (.data | fromjson)}'`, SA);
  c.term('lena-spa-vars', `scripts/variables.sh SPA-1042 | jq -c '{confirmation, treatmentAt, deposit}'`, SA);

  // Omar: confirmed before anyone waits — the message is dropped; sent again, the spa books it.
  c.term('omar-confirm', `scripts/start.sh booking-confirmed BK-1043 ${OMAR} > /dev/null; sleep 2; scripts/logs.sh BK-1043 'Message'`, SA);
  await c.waitFor(async () => (await c.processByKey('BK-1043'))?.status === 'COMPLETED', 'BK-1043 completed');
  c.term('omar-spa', `scripts/start.sh spa-hold SPA-1043 ${OMAR_SPA} > /dev/null; sleep 1; scripts/steps.sh SPA-1043 | ${STEPS}`, SA);
  await c.waitFor(async () => (await stepStatus(c, 'SPA-1043', 'wait-booking')) === 'PENDING', 'SPA-1043 waiting');
  c.term('omar-resend', `scripts/message.sh booking-confirmed BK-1043 '{"confirmation": "CNF-1043"}' && sleep 1 && scripts/steps.sh SPA-1043 | ${STEPS}`, SA);
}
