// Chapter 29 (deep dive 12: TRANSFORM) — the graph editor in real VS Code on the series app, then the series app
// itself (examples/video-series, welcome-message.ec.yaml): Alba's welcome is shaped in the engine; Tom has no room
// yet, so the TRANSFORM fails and writes nothing — until the front desk assigns one and the run is retried.
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
const EXTRAS = '[{"name": "Breakfast", "price": 18, "nights": 3}, {"name": "Parking", "price": 12, "nights": 3}]';
const ALBA = `'{"guest": "Alba Ruiz", "room": "214", "tier": "gold", "arrival": "2026-12-19T14:30:00Z", "extras": ${EXTRAS}}'`;
const TOM = `'{"guest": "Tom Weber", "tier": "silver", "arrival": "2026-12-19T21:10:00Z", "extras": []}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('welcome-message.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(ed(vs).locator('.palette-section').filter({ hasText: 'WORK' }).first(), { zmax: 2.2, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0 });
    await s.untilCue(2, -1.6);
    s.cursor = true;
    await s.click(vnode(vs, 'Write the welcome'), { dur: 0.7 });
    await s.settleFrames(10);
    // The panel is resizable by its left edge: wider, so each template is read whole.
    const grip = await s.box(ed(vs).locator('.prop-resizer').first());
    await s.moveTo({ x: grip.x + grip.width / 2, y: grip.y + grip.height / 2 }, 0.5);
    await s.drag({ x: grip.x + grip.width / 2 - 260, y: grip.y + grip.height / 2 }, { dur: 0.7 });
    await s.settleFrames(6);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    const setLabel = ed(vs).getByText('Set', { exact: true }).first();
    await setLabel.evaluate((e) => e.scrollIntoView({ block: 'start' }));
    await s.settleFrames(6);
    await s.camera([vnode(vs, 'Write the welcome'), setLabel, ed(vs).locator('input[placeholder="raw, tmp"]').first()], { zmax: 2.0, dur: 0.9, pad: 14 });
  });

  c.term('alba-start', `scripts/start.sh welcome-message WELCOME-1 ${ALBA} | jq -c '{businessKey, status}'`, SA);
  await c.waitFor(async () => (await c.processByKey('WELCOME-1'))?.status === 'COMPLETED', 'WELCOME-1 completed');
  c.term('alba-vars', `scripts/variables.sh WELCOME-1 | jq '{greeting, arrivesAt, perks: (.perks | fromjson), extrasTotal, extras, sentTo}'`, SA);

  c.term('tom-start', `scripts/start.sh welcome-message WELCOME-2 ${TOM} > /dev/null && sleep 1 && scripts/steps.sh WELCOME-2`, SA);
  await c.waitFor(async () => (await c.processByKey('WELCOME-2'))?.status === 'ERROR', 'WELCOME-2 failed');
  c.term('tom-log', `scripts/logs.sh WELCOME-2 | grep 'rendered to null'; scripts/variables.sh WELCOME-2 | jq -c '{greeting}'`, SA);
  c.term('tom-fix', `scripts/fix.sh WELCOME-2 '{"room": "118"}' 'Room assigned at the front desk' && sleep 1 && scripts/variables.sh WELCOME-2 | jq -c '{greeting, sentTo}'`, SA);
}
