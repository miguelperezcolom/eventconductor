// Chapter 17 — namespaces. The series app (examples/video-series) with isolation ON
// (workflow.security.namespaces.enabled=true, from script.json's appArgs) and this chapter's definitions/ and forms/
// imported: minibar-restock (namespace housekeeping) and refund-approval (namespace finance), next to the app's own
// global definitions. Three users sign in with unsigned test tokens, which the app takes as they come because of
// workflow.security.trust-forwarded-token=true (laptop only, said so on screen): olga (namespace:*),
// hana (namespace:housekeeping), felix (namespace:finance). The console reads the token from Mateu's auth cookie.

const SA = 'examples/video-series';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const b64 = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
/** What scripts/token.sh prints: an unsigned JWT with the user and its roles. */
const token = (user, roles) => `${b64({ alg: 'none', typ: 'JWT' })}.${b64({ sub: user, preferred_username: user, realm_access: { roles } })}.`;
const OLGA = token('olga', ['namespace:*']), HANA = token('hana', ['namespace:housekeeping']), FELIX = token('felix', ['namespace:finance']);
const cookie = (t) => [{ name: '__mateu_auth_token', value: t }];
const api = (c, path, init = {}, t = OLGA) => fetch(c.base + path, { ...init, headers: { Authorization: `Bearer ${t}`, 'Content-Type': 'application/json' } }).then((r) => r.json());
const start = (c, definitionId, businessKey, variables = {}) => api(c, '/workflow/api/processes', { method: 'POST', body: JSON.stringify({ definitionId, businessKey, variables }) });
const shown = (cmd) => cmd.replaceAll('$ENGINE', 'localhost:8096');
const term = (c, id, cmd, env = {}) => c.term(id, cmd, { cwd: SA, show: shown(cmd), env });
const visibleText = (s, t) => s.page.getByText(t, { exact: true }).filter({ visible: true }).first();
/** The grid rows holding these texts, from the row's first column on: a camera box. */
const rows = async (s, texts, span = 1200) => {
  const bs = []; for (const t of texts) bs.push(await s.rowBox(visibleText(s, t), { before: 420, span }));
  const x = Math.min(...bs.map((b) => b.x)), y = Math.min(...bs.map((b) => b.y));
  return { x, y, width: Math.max(...bs.map((b) => b.x + b.width)) - x, height: Math.max(...bs.map((b) => b.y + b.height)) - y };
};

export async function run(c) {
  // Off camera: one process per namespace and a global one; the two namespaced ones wait at their human task.
  await start(c, 'minibar-restock', 'ROOM-204');
  await start(c, 'refund-approval', 'REFUND-31');
  await start(c, 'room-cleaning', 'CLEAN-204', { room: '204', cleanedBy: 'Hana' });
  await c.waitFor(async () => (await api(c, '/forms/api/tasks')).items?.length === 2, 'the two human tasks');
  await c.waitFor(async () => (await api(c, '/workflow/api/processes?businessKey=CLEAN-204')).content?.[0]?.status === 'COMPLETED', 'CLEAN-204 completed');
  const refund = (await api(c, '/workflow/api/processes?businessKey=REFUND-31')).content[0];
  await sleep(500);

  // definitions: olga — the Namespace column; the search box matches the namespace.
  await c.shot('definitions', c.open('/workflow/definitions', 'text=Airport transfer'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.5);
    await s.camera([visibleText(s, 'Namespace'), visibleText(s, 'Prepare a room')], { zmax: 1.5, dur: 1.0, pad: 60 });
    await s.untilCue(1, -1.4);
    await s.camera('full', { dur: 0.5 });
    s.cursor = true;
    await s.click(s.page.locator('vaadin-text-field, input').filter({ visible: true }).first(), { dur: 0.5 });
    await s.press('Escape');
    await s.type('finance');
    await s.press('Enter');
    await s.settleFrames(10);
    await s.park(0.3);
    s.cursor = false;
    await s.camera(await s.rowBox(visibleText(s, 'Refund approval'), { before: 160, span: 900 }), { zmax: 1.7, dur: 0.8, pad: 50 });
  }, { cookies: cookie(OLGA) });

  // filter: olga — Processes → the filter menu → Namespace → finance → only the refund.
  await c.shot('filter', c.open('/workflow/processes', 'text=REFUND-31'), async (s) => {
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.click(s.page.getByPlaceholder('Search').first(), { dur: 0.5 });
    await s.settleFrames(6);
    await s.camera(visibleText(s, 'Namespace'), { z: 1.6, dur: 0.7 });
    await s.untilCue(1, -1.6);
    await s.click(visibleText(s, 'Namespace'), { dur: 0.4 });
    await s.settleFrames(4);
    await s.click(s.page.getByPlaceholder('Namespace').first(), { dur: 0.4 });
    await s.type('finance');
    await s.click(visibleText(s, 'Apply'), { dur: 0.4 });
    await s.settleFrames(4);
    await s.press('Escape');
    await s.settleFrames(10);
    await s.park(0.3);
    s.cursor = false;
    await s.camera(await s.rowBox(visibleText(s, 'REFUND-31'), { before: 420, span: 1100 }), { zmax: 1.6, dur: 0.8, pad: 80 });
  }, { cookies: cookie(OLGA) });

  // api: the same filter over REST, for processes ('-': none) and tasks.
  term(c, 'olga', `OLGA=$(scripts/token.sh olga 'namespace:*'); echo "\${OLGA:0:40}…"`);
  term(c, 'ns-finance', `curl -s -H "Authorization: Bearer $OLGA" "$ENGINE/workflow/api/processes?namespace=finance" | jq -c '.content[] | {businessKey, name, status}'`, { OLGA });
  term(c, 'ns-none', `curl -s -H "Authorization: Bearer $OLGA" "$ENGINE/workflow/api/processes?namespace=-" | jq -c '.content[] | {businessKey, name, status}'`, { OLGA });
  term(c, 'tasks-hk', `curl -s -H "Authorization: Bearer $OLGA" "$ENGINE/forms/api/tasks?namespace=housekeeping" | jq -c '.items[] | {businessKey, formId, namespace}'`, { OLGA });

  // two: hana's processes, then felix's — same page, another user.
  await c.shot('two', c.open('/workflow/processes', 'text=ROOM-204'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.6);
    await s.camera(await rows(s, ['CLEAN-204', 'ROOM-204']), { zmax: 1.6, dur: 1.0, pad: 60 });
    await s.untilCue(1, -0.8);
    await s.camera('full', { dur: 0.4 });
    await s.page.context().clearCookies();
    await s.page.context().addCookies(cookie(FELIX).map((k) => ({ url: c.base, ...k })));
    await s.page.goto(c.base + '/workflow/processes');
    await s.settleFrames(14);
    for (let i = 0; i < 40 && !(await visibleText(s, 'REFUND-31').isVisible()); i++) await s.settleFrames(2);
    await s.camera(await rows(s, ['CLEAN-204', 'REFUND-31']), { zmax: 1.6, dur: 0.9, pad: 60 });
  }, { cookies: cookie(HANA) });

  // inbox: hana — Forms → Tasks: one task, housekeeping's.
  await c.shot('inbox', c.open('/', 'text=Forms'), async (s) => {
    await s.cameraNow('full');
    await s.hold(0.3);
    await s.click(visibleText(s, 'Forms'), { dur: 0.5 });
    await s.settleFrames(4);
    await s.click(visibleText(s, 'Tasks'), { dur: 0.5 });
    await s.settleFrames(14);
    await s.park(0.3);
    s.cursor = false;
    await s.camera(await s.rowBox(visibleText(s, 'ROOM-204'), { before: 420, span: 1300 }), { zmax: 1.6, dur: 0.9, pad: 60 });
  }, { cookies: cookie(HANA) });

  // refused: hana does not see the refund; by its id, 403 naming namespace:finance.
  term(c, 'hana', `HANA=$(scripts/token.sh hana namespace:housekeeping); echo "\${HANA:0:40}…"`);
  term(c, 'hana-list', `curl -s -H "Authorization: Bearer $HANA" "$ENGINE/workflow/api/processes?businessKey=REFUND-31" | jq -c '{totalElements}'`, { HANA });
  term(c, 'refund-id', `REFUND=$(curl -s -H "Authorization: Bearer $OLGA" "$ENGINE/workflow/api/processes?businessKey=REFUND-31" | jq -r '.content[0].id'); echo $REFUND`, { OLGA });
  term(c, 'hana-read', `curl -s -H "Authorization: Bearer $HANA" $ENGINE/workflow/api/processes/$REFUND | jq '{status, detail}'`, { HANA, REFUND: refund.id });

  // denied: hana opens the refund's page in the console.
  await c.shot('denied', c.open(`/workflow/processes/${refund.id}`, 'text=Not allowed'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.6);
    await s.camera(s.page.getByText('Not allowed', { exact: true }).first(), { z: 1.15, dur: 1.0 });
  }, { cookies: cookie(HANA) });
}
