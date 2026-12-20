// Chapter 35 (deep dive 18: LLM_CALL and AGENT) — the graph editor in real VS Code on the series app's
// guest-request.ec.yaml, then the series app itself: a request a model sorts and an agent prepares, one that never
// reaches the agent, and one the model first answers outside the step's schema (refused and asked again).
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
const start = (key, guest, room, request) => `scripts/start.sh guest-request ${key} '${JSON.stringify({ guest, room, request })}' | jq -c '{businessKey, status}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('guest-request.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    // The palette from x=0 to just short of the first node, above the status bar: no letter cut at the edge.
    const section = (name) => s.box(ed(vs).locator('.palette-section').filter({ hasText: name }).first());
    const first = await s.box(vnode(vs, 'Request received'));
    // ...and from the Work section to right above Decisions: the People & AI section whole, no row cut.
    const next = await section('DECISIONS');
    const top = (await section('WORK')).y - 6, pw = Math.min(first.x - 24, (next.y - 3 - top) * 16 / 9);
    await s.camera({ x: 0, y: top, width: pw, height: pw * 9 / 16 }, { zmax: 3.2, dur: 0.9, pad: 0 });
    await s.untilCue(1, -0.5);
    await s.camera('full', { dur: 0.8 });
  });

  c.term('run-start', start('REQ-1', 'Nora', '204', 'I use a wheelchair. Is the bathroom step-free?'), SA);
  await c.waitFor(async () => (await c.processByKey('REQ-1'))?.status === 'COMPLETED', 'REQ-1 completed');
  c.term('run-sorted', `scripts/variables.sh REQ-1 | jq -c '{category, needsStaff, tokens: (.tokens | fromjson | .totalTokens)}'`, SA);
  c.term('run-prepared', `scripts/variables.sh REQ-1 | jq '.preparation | fromjson | .actions'`, SA);
  c.term('run-late', `${start('REQ-2', 'Omar', '118', 'We will arrive late, around midnight.')}; sleep 2; scripts/steps.sh REQ-2 | grep -E 'prepare|file' | jq -r '"\\(.stepId)\\t\\(.status)"' | column -t`, SA);

  c.term('retry-start', start('REQ-3', 'Ines', '310', 'A small surprise for my son, he turns six.'), SA);
  await c.waitFor(async () => (await c.processByKey('REQ-3'))?.status === 'COMPLETED', 'REQ-3 completed');
  c.term('retry-logs', `scripts/logs.sh REQ-3 'LLM_INVALID|retry'`, SA);
  c.term('retry-vars', `scripts/variables.sh REQ-3 | jq -c '{category, needsStaff}'`, SA);
}
