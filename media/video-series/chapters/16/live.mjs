// Chapter 16 — what is really run and filmed, in order, against a fresh series app (examples/video-series).
// A refund approval: the manager decides in the forms console's task inbox (Forms → Tasks → Run), signed in
// with an unsigned test token the app takes as it comes (workflow.security.trust-forwarded-token=true —
// laptop only, said so on screen). Then the same rule over the task API: a value posted under an output
// field's id is dropped.

const SA = { cwd: 'examples/video-series' };
const ALBA = `'{"guest": "Alba Ruiz", "reason": "Room 214: no hot water for two nights", "amount": 180}'`;
const BRUNO = `'{"guest": "Bruno Costa", "reason": "Charged twice for parking", "amount": 40}'`;

const graph = (s) => s.locator('eventconductor-workflow-graph');
const node = (s, text) => graph(s).locator('g.node').filter({ hasText: text }).first();
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const b64 = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
/** What scripts/complete-task.sh sends: "mia", of front-desk-managers, unsigned. Mateu sends this cookie as the bearer token. */
const MANAGER = [{ name: '__mateu_auth_token', value: `${b64({ alg: 'none', typ: 'JWT' })}.${b64({ sub: 'mia', preferred_username: 'mia', realm_access: { roles: ['front-desk-managers'] } })}.` }];

const openTab = (c, id, name) => async (page) => {
  await c.open(`/workflow/processes/${id}`, `text=${name}`)(page);
  await page.getByText(name, { exact: true }).first().click();
  for (let i = 0; i < 25; i++) { await page.clock.runFor(100); await sleep(50); }
};
const waitingAtReview = (c, key) => c.waitFor(async () => {
  const p = await c.processByKey(key);
  if (!p) return false;
  const steps = await c.api(`/workflow/api/processes/${p.id}/steps`);
  return (Array.isArray(steps) ? steps : steps.content || []).some((x) => x.stepId === 'review' && x.status === 'PENDING') && p;
}, `${key} waiting at review`);

export async function run(c) {
  // waiting: REFUND-16 stops at the manager's review.
  c.term('refund-16', `scripts/start.sh refund-approval REFUND-16 ${ALBA} | jq '{businessKey, status}'`, SA);
  const p16 = await waitingAtReview(c, 'REFUND-16');
  await c.shot('waiting', openTab(c, p16.id, 'Diagram'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.untilCue(1, -0.3);
    await s.camera(node(s, 'Manager review'), { z: 2.0, dur: 1.0 });
  });

  // inbox: Forms → Tasks → Run → Claim; read the output fields; amount 180 → 120; approve; Complete.
  await c.shot('inbox', c.open('/', 'text=Forms'), async (s) => {
    await s.cameraNow('full');
    await s.hold(0.3);
    await s.click(s.page.getByText('Forms', { exact: true }).first(), { dur: 0.6 });
    await s.settleFrames(4);
    await s.click(s.page.getByText('Tasks', { exact: true }).first(), { dur: 0.5 });
    await s.settleFrames(14);
    // The Run action is the grid's last column, past the right edge: scroll it in, as a user would.
    const run = s.page.getByText('Run', { exact: true }).last();
    await run.scrollIntoViewIfNeeded();
    await s.settleFrames(6);
    await s.click(run, { dur: 0.6 });
    await s.settleFrames(16);
    await s.click(s.page.getByText('Claim', { exact: true }).first(), { dur: 0.6 });
    await s.settleFrames(10);
    await s.untilCue(1, -0.3);
    s.cursor = false;
    await s.camera([s.page.getByText('Guest', { exact: true }).first(), s.page.getByText('Room 214: no hot water for two nights').first()], { zmax: 2.0, dur: 0.9, pad: 50 });
    await s.untilCue(2, -0.2);
    const amount = s.page.getByLabel('Amount to refund (EUR)').first();
    await s.camera([amount, s.page.getByText('Approve the refund', { exact: true }).first()], { zmax: 2.0, dur: 0.8, pad: 60 });
    s.cursor = true;
    await s.hold(0.6);
    await s.click(amount, { dur: 0.6 });
    await s.page.keyboard.press('ControlOrMeta+a');
    await s.settleFrames(3);
    await s.type('120');
    await s.settleFrames(4);
    await s.click(s.page.getByText('Approve the refund', { exact: true }).first(), { dur: 0.5 });
    await s.settleFrames(4);
    await s.camera('full', { dur: 0.6 });
    await s.click(s.page.getByLabel('Comment').first(), { dur: 0.5 });
    await s.type('Hot water back on the second evening');
    await s.settleFrames(3);
    await s.click(s.page.getByText('Complete', { exact: true }).first(), { dur: 0.6 });
    await s.settleFrames(12);
    await s.park(0.4);
  }, { viewport: { w: 1280, h: 720 }, cookies: MANAGER });

  // after: the run went on; its Variables tab.
  await c.waitFor(async () => (await c.processByKey('REFUND-16'))?.status === 'COMPLETED', 'REFUND-16 completed after the form');
  await c.shot('after', openTab(c, p16.id, 'Variables'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.8);
    const rows = async (...names) => {
      const bs = await Promise.all(names.map((n) => s.rowBox(s.page.getByText(n, { exact: true }).filter({ visible: true }).first(), { before: 40, span: 900 })));
      const x = Math.min(...bs.map((b) => b.x)), y = Math.min(...bs.map((b) => b.y));
      return { x, y, width: Math.max(...bs.map((b) => b.x + b.width)) - x, height: Math.max(...bs.map((b) => b.y + b.height)) - y };
    };
    await s.camera(await rows('amount', 'approved'), { zmax: 1.8, dur: 1.0, pad: 60 });
    await s.untilCue(1, -0.3);
    await s.camera(await rows('guest', 'reason'), { zmax: 1.8, dur: 0.9, pad: 60 });
  }, { viewport: { w: 1280, h: 720 } });

  // api: REFUND-17, completed over the task API with a value under the guest's id; the variables after.
  c.term('refund-17', `scripts/start.sh refund-approval REFUND-17 ${BRUNO} | jq '{businessKey, status}'`, SA);
  await waitingAtReview(c, 'REFUND-17');
  c.term('refund-17-post', `scripts/complete-task.sh REFUND-17 '{"guest": "Someone else", "amount": 30, "approved": true}'`, SA);
  await c.waitFor(async () => (await c.processByKey('REFUND-17'))?.status === 'COMPLETED', 'REFUND-17 completed');
  c.term('refund-17-vars', 'scripts/variables.sh REFUND-17 | jq', SA);
}
