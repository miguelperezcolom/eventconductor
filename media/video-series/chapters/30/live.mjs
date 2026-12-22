// Chapter 30 (deep dive 13: RULE) — the graph editor in real VS Code on the series app's room-upgrade.ec.yaml, then
// the series app itself: three guests checked in, the decision table (rules/room-upgrade.yaml) decides each one's
// upgrade, a CHOICE acts on it. Alba (gold, quiet day) → a suite; Tom (silver, 4 nights) → a sea view for a fee;
// Lena (gold, hotel 94% full) → the catch-all row, room as booked.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
const stepStatus = async (c, key, stepId) => {
  const p = await c.processByKey(key); if (!p) return null;
  const steps = await c.api(`/workflow/api/processes/${p.id}/steps`);
  return steps.find((x) => x.stepId === stepId)?.status;
};
const STEPS = `jq -r '"\\(.stepId)\\t\\(.status)"' | column -t`;
const guest = (key, json, show) =>
  `scripts/start.sh room-upgrade ${key} '${json}' > /dev/null; sleep 1; scripts/variables.sh ${key} | jq -c '{guest, upgradeTo, price}'${show ? `; scripts/steps.sh ${key} | ${STEPS}` : ''}`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('room-upgrade.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    // The section and the first two nodes, so no node is cut at the frame's right edge.
    await s.camera([ed(vs).locator('.palette-section').filter({ hasText: 'WORK' }).first(), vnode(vs, 'Guest checked in'), vnode(vs, 'Upgrade eligibility')], { zmax: 2.2, dur: 0.9, pad: 50 });
    await s.untilCue(1, -0.4);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0, pad: 110 });   // the END labels sit below their circles
    await s.untilCue(2, -1.2);
    s.cursor = true;
    await s.click(vnode(vs, 'Upgrade eligibility'), { dur: 0.7 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const rule = ed(vs).locator('.field').filter({ hasText: 'Rule ID' }).first();
    await rule.evaluate((e) => e.scrollIntoView({ block: 'center' }));
    await s.settleFrames(6);
    await s.camera([vnode(vs, 'Guest checked in'), vnode(vs, 'Upgrade eligibility'), rule], { zmax: 2.0, dur: 0.9, pad: 60 });
  });

  c.term('alba', guest('UPG-1', '{"guest": "Alba Ruiz", "tier": "gold", "nights": 2, "occupancy": 72}'), SA);
  await c.waitFor(async () => (await c.processByKey('UPG-1'))?.status === 'COMPLETED', 'UPG-1 completed');
  c.term('tom', guest('UPG-2', '{"guest": "Tom Weber", "tier": "silver", "nights": 4, "occupancy": 72}'), SA);
  await c.waitFor(async () => (await c.processByKey('UPG-2'))?.status === 'COMPLETED', 'UPG-2 completed');
  c.term('lena', guest('UPG-3', '{"guest": "Lena Fischer", "tier": "gold", "nights": 3, "occupancy": 94}', true), SA);
  await c.waitFor(async () => (await stepStatus(c, 'UPG-3', 'as-booked')) === 'COMPLETED', 'UPG-3 as booked');
}
