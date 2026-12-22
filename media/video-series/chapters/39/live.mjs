// Chapter 39 (deep dive 22) — the graph editor in real VS Code on the series app's spa-visit.ec.yaml with its four relations
// taken out, drawn back one by one from the palette; then the series app itself: a guest who wants another time (loop
// back), one who never answers (on timeout) and a visit that cannot be confirmed (compensation).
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

/** A moment as an offset date-time in this machine's zone. */
const moment = (ms) => {
  const d = new Date(ms), pad = (n) => String(Math.abs(n)).padStart(2, '0'), off = -d.getTimezoneOffset();
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
    + `${off >= 0 ? '+' : '-'}${pad(Math.trunc(off / 60))}:${pad(off % 60)}`;
};
const visit = (guest, treatment, answerBy) => ({ guest, treatment, answerBy });
const vars = (o) => `'${JSON.stringify(o).replace(/":/g, '": ').replace(/,"/g, ', "')}'`;
/** The definition with its four relations still to draw: what the scene draws back. */
const draft = (yaml) => {
  const cut = (s, re) => { if (!re.test(s)) throw new Error(`the draft expects ${re}`); return s.replace(re, ''); };
  return [/^    preconditionStepId: hold-therapist.*\n/m, /^    loopBack:.*\n(^      .*\n)+/m, /^    onTimeoutStepId:.*\n/m, /^    compensationStepId:.*\n/m].reduce(cut, yaml);
};
const DEF = 'src/main/resources/workflows/spa-visit.ec.yaml';

export async function run(c) {
  // Off camera, first: Tom, whose answer is due in a minute. By the time his scene is filmed, it is.
  await c.api('/workflow/api/processes', { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ definitionId: 'spa-visit', businessKey: 'SPA-3', variables: visit('Tom', 'massage', moment(Date.now() + 60000)) }) });

  const open = async (vs) => {
    const { readFileSync, writeFileSync } = await import('node:fs');
    writeFileSync(`${vs.dir}/${DEF}`, draft(readFileSync(`${vs.dir}/${DEF}`, 'utf8')));
    await hideSidebar(vs); await vs.quickOpen('spa-visit.ec.yaml'); await sleep(2500);
  };
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, open, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(await palette(s, vs, 'INTEGRATIONS', 'RELATIONS'), { zmax: 3.4, dur: 0.9, pad: 0 });
    await s.untilCue(1, -0.4);
    await s.camera('full', { dur: 0.8 });
  });
  await c.vscodeShot('draw', { workspace: 'examples/video-series' }, open, async (s, vs) => {
    const pick = (kind) => ed(vs).locator(`[data-link="${kind}"]`).first();
    const draw = async (cue, kind, from, to) => {
      await s.untilCue(cue, -0.3);
      await s.click(pick(kind), { dur: 0.6 });
      await s.click(vnode(vs, from), { dur: 0.7 });
      await s.click(vnode(vs, to), { dur: 0.8 });
      await s.settleFrames(10);
    };
    await pick('loop').evaluate((e) => e.scrollIntoView({ block: 'end' }));   // the relations are below the fold
    await s.cameraNow('full');
    const fit = async () => { await ed(vs).locator('button[title^="Fit graph"]').first().evaluate((e) => e.click()); await s.settleFrames(6); };
    await draw(0, 'precondition', 'Hold a therapist', 'Confirm');
    await fit();   // the new line lays the graph out wider: every step stays in the picture
    await draw(1, 'loop', 'Note the change', 'Offer a time');
    await draw(2, 'timeout', "Guest's answer", 'Call the guest');
    await draw(3, 'compensation', 'Hold a therapist', 'Free the therapist');
    await fit();
    s.cursor = false;
    await s.camera(['Visit asked', 'Free the therapist', 'Confirmed'].map((n) => vnode(vs, n)), { zmax: 1.6, dur: 0.9, pad: 24 });
  });

  const later = moment(Date.now() + 2 * 3600000);
  const start = (key, g, t) => `scripts/start.sh spa-visit ${key} ${vars(visit(g, t, later))} | jq -c '{businessKey, status}'`;
  c.term('loop-start', start('SPA-1', 'Ana', 'massage'), SA);
  await stepIs(c, 'SPA-1', 'guest-answer', ['PENDING']);
  c.term('loop-another', `scripts/message.sh spa-answer SPA-1 '{"answer": "another"}'`, SA);
  await c.waitFor(async () => { const p = await c.processByKey('SPA-1'); return (await c.api(`/workflow/api/processes/${p.id}/variables`)).time === '12:00'; }, 'SPA-1 offered 12:00');
  await stepIs(c, 'SPA-1', 'guest-answer', ['PENDING']);
  await sleep(1000);
  c.term('loop-yes', `scripts/message.sh spa-answer SPA-1 '{"answer": "yes"}'`, SA);
  await ended(c, 'SPA-1', 'COMPLETED');
  c.term('loop-vars', `scripts/variables.sh SPA-1 | jq -c '{guest, offers, confirmation}'`, SA);

  const tom = await ended(c, 'SPA-3', 'COMPLETED');
  await c.shot('timeout', openDiagram(c, tom.id), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera([graph(s).locator('g.node'), ...tabs(s)], { zmax: 1.6, dur: 1.0, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera(['Offer a time', "Guest's answer", 'Call the guest', 'Does it suit', 'Hold a therapist', 'Note the change'].map((n) => node(s, n)), { zmax: 2, dur: 0.9, pad: 24 });
  });

  c.term('undo-start', start('SPA-2', 'Eva', 'hot stones'), SA);
  await stepIs(c, 'SPA-2', 'guest-answer', ['PENDING']);
  c.term('undo-yes', `scripts/message.sh spa-answer SPA-2 '{"answer": "yes"}'`, SA);
  await ended(c, 'SPA-2', 'COMPENSATED');
  c.term('undo-steps', `scripts/steps.sh SPA-2 | ${STEPS}`, SA);
}
