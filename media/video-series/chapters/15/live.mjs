// Chapter 15 — what is really run and filmed, in order, against a fresh series app (examples/video-series,
// H2 in memory). Commands are the series app's own scripts; ENGINE (set by the recorder) is the app.
// Timing: each shot lasts its scene's narration; s.untilCue(i) waits for sentence i of THIS language.

const SA = { cwd: 'examples/video-series' };
const BEA = '{"guest": "Bea", "room": "sea-view", "card": "visa", "deposit": 120}';
const CARL = '{"guest": "Carl", "room": "sea-view", "card": "closed", "deposit": 120}';

const graph = (s) => s.locator('eventconductor-workflow-graph');
const node = (s, text) => graph(s).locator('g.node').filter({ hasText: text }).first();
const frame = (s) => graph(s).locator('g.group-frame').first();
const card = (s) => graph(s).locator('g.group-node').first();
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** Open a process page on its Diagram tab, off camera. */
const openDiagram = (c, id) => async (page) => {
  await c.open(`/workflow/processes/${id}`, 'text=Diagram')(page);
  await page.getByText('Diagram', { exact: true }).first().click();
  for (let i = 0; i < 25; i++) { await page.clock.runFor(100); await sleep(50); }
};

/** A run that went to the group's route: completed, and the alternatives offered. */
const settled = (c, key) => c.waitFor(async () => {
  const p = await c.processByKey(key);
  if (p?.status !== 'COMPLETED') return false;
  const steps = await c.api(`/workflow/api/processes/${p.id}/steps`);
  return steps.some((x) => x.stepId === 'alternatives-offered' && x.status === 'COMPLETED') && p;
}, `${key} completed at the group's route`, 60000);

export async function run(c) {
  // failure: STAY-1 — the hotel cannot confirm; the group is undone (refund, then release) and routes on.
  c.term('stay-1', `scripts/start.sh reserve-stay STAY-1 '${BEA}' | jq '{businessKey, status}'`, SA);
  const s1 = await settled(c, 'STAY-1');
  await c.shot('failure', openDiagram(c, s1.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.untilCue(1, -0.2);
    await s.camera(node(s, 'Confirm with the hotel'), { zmax: 2.0, dur: 0.9, pad: 90 });
    await s.untilCue(2, -0.2);
    await s.camera([node(s, 'Refund the deposit'), node(s, 'Release the room'), node(s, 'Charge the deposit')], { zmax: 1.8, dur: 1.0 });
    await s.untilCue(3, -0.2);
    await s.camera([node(s, 'Confirm with the hotel'), node(s, 'Offer the guest'), node(s, 'Alternatives offered')], { zmax: 1.5, dur: 1.0, pad: 60 });
    await s.untilCue(4, -0.2);
    await s.camera('full', { dur: 0.9 });
    await s.hold(1.0);
    await s.camera([node(s, 'Stay reserved'), node(s, 'Ask the front desk'), node(s, 'Front desk asked')], { zmax: 1.6, dur: 1.0 });
  });

  // collapse: the same diagram — the group's toggle collapses it into one card; a double click opens it again.
  await c.shot('collapse', openDiagram(c, s1.id), async (s) => {
    s.cursor = false;
    await s.cameraNow(frame(s), { zmax: 1.6, pad: 60 });
    s.cursor = true;
    await s.hold(0.6);
    await s.click(frame(s).locator('g.group-head'), { dur: 0.8 });
    await s.settleFrames(14);
    s.cursor = false;
    await s.moveTo({ x: 40, y: s.vh / 2 }, 0.3);     // off the graph: no hover popover
    await s.camera(graph(s).locator('g.node'), { zmax: 1.7, dur: 0.8 });
    await s.untilCue(1, -0.2);
    await s.camera([card(s), node(s, 'Offer the guest')], { zmax: 2.0, dur: 1.0, pad: 80 });
    // Come up to the card from the empty space below it: a path over another node opens its hover card,
    // which would sit over the group's card and take the double click.
    const cb = await s.box(card(s));
    await s.moveTo({ x: cb.x + cb.width / 2, y: s.vh - 60 }, 0.2);
    await s.untilCue(2, -1.2);
    s.cursor = true;
    await s.dblclick(card(s), { dur: 0.7 });
    await s.settleFrames(14);
    s.cursor = false;
    await s.moveTo({ x: 40, y: s.vh / 2 }, 0.3);
    await s.camera(graph(s).locator('g.node'), { zmax: 1.7, dur: 0.8 });
  });

  // fallback: STAY-2 — the refund bounces; its fallback runs, the room is still released, alternatives offered.
  c.term('stay-2', `scripts/start.sh reserve-stay STAY-2 '${CARL}' | jq '{businessKey, status}'`, SA);
  const s2 = await settled(c, 'STAY-2');
  await c.shot('fallback', openDiagram(c, s2.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.untilCue(1, -0.2);
    await s.camera([node(s, 'Refund the deposit'), node(s, 'Ask accounts')], { zmax: 2.0, dur: 1.0, pad: 80 });
    await s.hold(2.4);
    await s.camera([node(s, 'Release the room'), node(s, 'Refund the deposit'), node(s, 'Ask accounts')], { zmax: 1.8, dur: 0.9 });
    await s.untilCue(2, -0.2);
    await s.camera([node(s, 'Confirm with the hotel'), node(s, 'Offer the guest'), node(s, 'Alternatives offered')], { zmax: 1.5, dur: 1.0, pad: 60 });
    await s.until(s.dur - 1.2);
    await s.camera('full', { dur: 0.9 });
  });
}
