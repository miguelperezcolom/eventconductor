// Chapter 23 (deep dive 6: USER_TASK) — the graph editor in real VS Code on a scratch copy of the series app, then the
// series app itself (examples/video-series, goodwill-gesture.ec.yaml + forms/goodwill-gesture.ecform): three gestures.
// Alba's (priority 80) is completed by mia in the forms console; Bruno's and Clara's (priority 40) wait ten minutes,
// are reassigned to the duty managers; dan completes Bruno's over the task API; an operator completes Clara's step by
// hand. People sign in with unsigned test tokens, which the app takes as they come because of
// workflow.security.trust-forwarded-token=true (laptop only, said so on screen).
/** Under ONLY=…, terminal items of a skipped scene don't run: don't wait for what they would do. */
const records = (id) => !process.env.ONLY || process.env.ONLY.split(',').includes(id);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const SA = { cwd: 'examples/video-series' };
const b64 = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
/** What scripts/token.sh prints: an unsigned JWT with the user and its roles. */
const token = (user, roles) => `${b64({ alg: 'none', typ: 'JWT' })}.${b64({ sub: user, preferred_username: user, realm_access: { roles } })}.`;
const MIA = token('mia', ['front-desk-managers']), DAN = token('dan', ['duty-managers']), OLGA = token('olga', ['namespace:*']);
const cookie = (t) => [{ name: '__mateu_auth_token', value: t }];
const ed = (vs) => vs.webview().locator('eventconductor-workflow-graph');
const vnode = (vs, text) => ed(vs).locator('g.node').filter({ hasText: text }).first();
const hideSidebar = async (vs) => {
  for (let i = 0; i < 3 && await vs.page.locator('.part.sidebar').first().isVisible().catch(() => false); i++) { await vs.page.keyboard.press('Meta+B'); await sleep(1200); }
  await sleep(1000);
};
const visibleText = (s, t) => s.page.getByText(t, { exact: true }).filter({ visible: true }).first();
const union = (bs) => { const x = Math.min(...bs.map((b) => b.x)), y = Math.min(...bs.map((b) => b.y)); return { x, y, width: Math.max(...bs.map((b) => b.x + b.width)) - x, height: Math.max(...bs.map((b) => b.y + b.height)) - y }; };
/** A camera box from the page's heading down to these grid rows (the whole row width): a zoom never cuts the heading. */
const framed = async (s, heading, texts, span = 2400) => {
  const bs = [await s.box(s.page.locator('h1, h2, h3').filter({ hasText: heading }).filter({ visible: true }).first())];
  for (const t of texts) bs.push(await s.rowBox(visibleText(s, t), { before: 4000, span }));
  const u = union(bs); return { x: u.x - 10, y: u.y - 10, width: u.width + 20, height: u.height + 20 };
};
const tasksAs = (c, t, query = '') => fetch(`${c.base}/forms/api/tasks${query}`, { headers: { Authorization: `Bearer ${t}` } }).then((r) => r.json());
const start = (c, key, vars) => fetch(`${c.base}/workflow/api/processes`, { method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ definitionId: 'goodwill-gesture', businessKey: key, variables: vars }) }).then((r) => r.json());

export async function run(c) {
  // Off camera, first: Bruno's and Clara's gestures — nobody takes them, so in ten minutes they escalate.
  await start(c, 'GOOD-2', { guest: 'Bruno Costa', complaint: 'Noisy room, next to the lift', gesture: 'A bottle of wine', amount: 40 });
  await start(c, 'GOOD-3', { guest: 'Clara Vidal', complaint: 'Breakfast served cold', gesture: 'Breakfast in the room', amount: 30 });
  const t0 = Date.now();

  // palette: People & AI → the USER_TASK → its panel (Form ID, assignment, escalation).
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('goodwill-gesture.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera(ed(vs).locator('.palette-section').filter({ hasText: 'PEOPLE' }).first(), { zmax: 2.2, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.4);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0 });
    s.cursor = true;
    await s.click(vnode(vs, 'Approve the gesture'), { dur: 0.7 });
    await s.settleFrames(10);
    // The panel is resizable by its left edge: wider, so the escalation line is read whole.
    const grip = await s.box(ed(vs).locator('.prop-resizer').first());
    await s.moveTo({ x: grip.x + grip.width / 2, y: grip.y + grip.height / 2 }, 0.5);
    await s.drag({ x: grip.x + grip.width / 2 - 170, y: grip.y + grip.height / 2 }, { dur: 0.7 });
    await s.settleFrames(6);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    await s.untilCue(2, -0.3);
    const form = ed(vs).getByText('Form ID', { exact: true }).first();
    await form.evaluate((e) => e.scrollIntoView({ block: 'start' }));
    await s.settleFrames(6);
    await s.camera([form, ed(vs).getByText('Task priority', { exact: true }).first()], { zmax: 2.0, dur: 0.9, pad: 60 });
    await s.untilCue(2, 3.2);
    const esc = ed(vs).getByText('Escalation', { exact: true }).first();
    await esc.evaluate((e) => e.scrollIntoView({ block: 'center' }));
    await s.settleFrames(6);
    await s.camera([ed(vs).getByText('Due', { exact: true }).first(), ed(vs).locator('input[title="Edit the escalation list in the YAML"]').first()], { zmax: 2.0, dur: 0.8, pad: 60 });
  });

  // inbox: mia — Forms → Tasks: Alba's first (priority 80) → Run → Claim → approve → Complete.
  await start(c, 'GOOD-1', { guest: 'Alba Ruiz', complaint: 'Room 214: no hot water for two nights', gesture: 'Dinner for two', amount: 120 });
  await c.waitFor(async () => (await tasksAs(c, MIA, '?businessKey=GOOD-1')).items?.length === 1, 'GOOD-1 offered to mia');
  await c.shot('inbox', c.open('/', 'text=Forms'), async (s) => {
    await s.cameraNow('full');
    await s.hold(0.3);
    await s.click(s.page.getByText('Forms', { exact: true }).first(), { dur: 0.6 });
    await s.settleFrames(4);
    await s.click(s.page.getByText('Tasks', { exact: true }).first(), { dur: 0.5 });
    await s.settleFrames(14);
    await s.park(0.3);
    s.cursor = false;
    await s.camera(await framed(s, 'Tasks', ['GOOD-1', 'GOOD-3']), { zmax: 1.6, dur: 0.9, pad: 30 });
    await s.untilCue(1, -0.6);
    await s.camera('full', { dur: 0.5 });
    s.cursor = true;
    await s.click(s.page.getByText('Run', { exact: true }).nth(1), { dur: 0.6 });   // the first row's: nth(0) is the column header
    await s.settleFrames(16);
    await s.click(s.page.getByText('Claim', { exact: true }).first(), { dur: 0.6 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.camera([s.page.getByText('Guest', { exact: true }).first(), s.page.getByText('Approve the gesture', { exact: true }).first()], { zmax: 1.8, dur: 0.9, pad: 60 });
    await s.untilCue(2, -0.2);
    s.cursor = true;
    await s.click(s.page.getByText('Approve the gesture', { exact: true }).first(), { dur: 0.6 });
    await s.settleFrames(4);
    await s.camera('full', { dur: 0.6 });
    await s.click(s.page.getByText('Complete', { exact: true }).first(), { dur: 0.6 });
    await s.settleFrames(12);
    await s.park(0.4);
  }, { viewport: { w: 1600, h: 900 }, cookies: cookie(MIA) });
  if (!records('inbox')) {   // re-recording other scenes: mia's answer, off camera, so Alba's doesn't escalate too
    const t = (await tasksAs(c, MIA, '?businessKey=GOOD-1')).items[0].id, h = { Authorization: `Bearer ${MIA}`, 'Content-Type': 'application/json' };
    await fetch(`${c.base}/forms/api/tasks/${t}/claim`, { method: 'POST', headers: h });
    await fetch(`${c.base}/forms/api/tasks/${t}/complete`, { method: 'POST', headers: h, body: JSON.stringify({ values: { gesture: 'Dinner for two', amount: 120, approved: true } }) });
  }
  await c.waitFor(async () => (await c.processByKey('GOOD-1'))?.status === 'COMPLETED', 'GOOD-1 completed');

  // escalated: dan — ten minutes after they were created, Bruno's and Clara's are the duty managers'.
  console.log(`  waiting for the escalation (${Math.round((Date.now() - t0) / 1000)} s of 600 gone)`);
  if (records('escalated') || records('api')) await c.waitFor(async () => (await tasksAs(c, DAN)).items?.filter((t) => t.escalationLevel === 1 && ['GOOD-2', 'GOOD-3'].includes(t.businessKey)).length === 2, 'GOOD-2 and GOOD-3 escalated', 900000);
  await c.shot('escalated', c.open('/forms/tasks', 'text=GOOD-2'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.8);
    await s.camera(await framed(s, 'Tasks', ['GOOD-2', 'GOOD-3']), { zmax: 1.6, dur: 1.0, pad: 30 });
  }, { viewport: { w: 1600, h: 900 }, cookies: cookie(DAN) });

  // api: dan, over the task API — list, claim Bruno's, complete it; the process's answer.
  if (records('api')) {
  const task = (await tasksAs(c, DAN, '?businessKey=GOOD-2')).items[0].id;
  c.term('dan', `DAN=$(scripts/token.sh dan duty-managers); echo "\${DAN:0:40}…"`, SA);
  c.term('list', `curl -s -H "Authorization: Bearer $DAN" "$ENGINE/forms/api/tasks" | jq -c '.items[] | {businessKey, candidateGroups, priority, escalationLevel}'`, { ...SA, env: { DAN } });
  c.term('claim', `TASK=$(curl -s -H "Authorization: Bearer $DAN" "$ENGINE/forms/api/tasks?businessKey=GOOD-2" | jq -r '.items[0].id'); curl -s -o /dev/null -w '%{http_code}\\n' -X POST -H "Authorization: Bearer $DAN" "$ENGINE/forms/api/tasks/$TASK/claim"`, { ...SA, env: { DAN } });
  c.term('complete', `curl -s -o /dev/null -w '%{http_code}\\n' -X POST -H "Authorization: Bearer $DAN" -H 'Content-Type: application/json' "$ENGINE/forms/api/tasks/$TASK/complete" -d '{"values": {"gesture": "A bottle of wine", "amount": 40, "approved": true}}'`, { ...SA, env: { DAN, TASK: task } });
  await c.waitFor(async () => (await c.processByKey('GOOD-2'))?.status === 'COMPLETED', 'GOOD-2 completed');
  c.term('vars', `scripts/variables.sh GOOD-2 | jq '{gesture, approved, toldGuest}'`, SA);
  }

  // operator: Clara's process → Complete step → a reason → Complete step; then its Operations tab.
  const clara = await c.processByKey('GOOD-3');
  await c.shot('operator', c.open(`/workflow/processes/${clara.id}`, 'text=Complete step'), async (s) => {
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.camera([s.page.locator('h1, h2, h3').filter({ hasText: 'Process' }).filter({ visible: true }).first(), s.page.getByText('Copy state', { exact: true }).filter({ visible: true }).first(), s.page.getByText('done', { exact: true }).first()], { zmax: 1.5, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.8);
    await s.camera('full', { dur: 0.5 });
    await s.click(s.page.getByText('Complete step', { exact: true }).first(), { dur: 0.5 });
    await s.settleFrames(12);
    const reason = s.page.getByLabel('Reason').first();
    s.cursor = false;
    await s.camera([s.page.getByText('Complete a step by hand', { exact: true }).first(), s.page.getByRole('button', { name: 'Complete step' }).last()], { zmax: 1.6, dur: 0.8, pad: 60 });
    s.cursor = true;
    await s.click(reason, { dur: 0.5 });
    await s.type('GM approved it on the phone');
    await s.settleFrames(4);
    await s.untilCue(2, -0.6);
    await s.camera('full', { dur: 0.5 });
    await s.click(s.page.getByRole('button', { name: 'Complete step' }).last(), { dur: 0.6 });
    await s.settleFrames(14);
    s.cursor = false;
    await s.page.reload();
    for (let i = 0; i < 30 && !(await s.page.getByText('Operations', { exact: true }).first().isVisible().catch(() => false)); i++) await s.settleFrames(2);
    s.cursor = true;
    await s.click(s.page.getByText('Operations', { exact: true }).first(), { dur: 0.6 });
    await s.settleFrames(10);
    s.cursor = false;
    await s.park(0.3);
    await s.camera([s.page.locator('h1, h2, h3').filter({ hasText: 'Process' }).filter({ visible: true }).first(), s.page.getByText(/complete-step/).first()], { zmax: 1.8, dur: 0.9, pad: 40 });
  }, { cookies: cookie(OLGA) });
}
