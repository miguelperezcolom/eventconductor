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
const rows = async (s, texts, span = 1200, before = 420) => {
  const bs = []; for (const t of texts) bs.push(await s.rowBox(visibleText(s, t), { before, span }));
  const x = Math.min(...bs.map((b) => b.x)), y = Math.min(...bs.map((b) => b.y));
  return { x, y, width: Math.max(...bs.map((b) => b.x + b.width)) - x, height: Math.max(...bs.map((b) => b.y + b.height)) - y };
};

/** A camera box from the page's heading down to these rows, the grid's whole left part included — so a zoom
 *  never cuts the heading, the filter chips or the first column. */
const framed = async (s, heading, texts, span = 1250) => {
  const h = await s.box(s.page.locator('h1, h2, h3').filter({ hasText: heading }).filter({ visible: true }).first());
  const r = await rows(s, texts, span, 4000);
  const x = 0, y = Math.min(h.y, r.y) - 10;   // from the window's left edge: the app's tabs are never cut either
  return { x, y, width: Math.max(h.x + h.width, r.x + r.width) - x, height: Math.max(h.y + h.height, r.y + r.height) - y };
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

  // definitions: olga — sorted by the Namespace column, the namespaced ones come first; the search box matches the namespace.
  await c.shot('definitions', c.open('/workflow/definitions', 'text=Airport transfer'), async (s) => {
    await s.cameraNow('full');
    await s.hold(0.4);
    await s.click(visibleText(s, 'Namespace'), { dur: 0.6 });
    await s.settleFrames(10);
    await s.park(0.3);
    s.cursor = false;
    await s.camera(await framed(s, 'Workflow definitions', ['Refund approval', 'Minibar restock', 'Airport transfer'], 900), { zmax: 1.7, dur: 0.9, pad: 40 });
    await s.untilCue(1, -1.4);
    await s.camera('full', { dur: 0.5 });
    s.cursor = true;
    await s.click(s.page.getByPlaceholder('Search').first(), { dur: 0.5 });
    await s.type('finance');
    await s.press('Enter');
    await s.settleFrames(10);
    await s.park(0.3);
    s.cursor = false;
    await s.camera(await framed(s, 'Workflow definitions', ['Refund approval'], 900), { zmax: 1.7, dur: 0.8, pad: 40 });
  }, { cookies: cookie(OLGA) });

  // filter: olga — Processes → the Namespace filter, beside status, tag and definition → finance → only the refund.
  await c.shot('filter', c.open('/workflow/processes', 'text=REFUND-31'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    const head = await s.box(s.page.locator('h1, h2, h3').filter({ hasText: 'Processes' }).filter({ visible: true }).first());
    const st = await s.box(s.page.getByText('Status', { exact: true }).filter({ visible: true }).first());
    const ns = await s.box(s.page.getByLabel('Namespace').first());
    await s.camera({ x: 0, y: head.y - 10, width: st.x + 200, height: ns.y + ns.height + 10 - (head.y - 10) }, { zmax: 2.0, dur: 0.8, pad: 30 });
    await s.untilCue(1, -1.8);
    s.cursor = true;
    await s.click(s.page.getByLabel('Namespace').first(), { dur: 0.5 });
    await s.type('finance');
    await s.click(s.page.getByRole('button', { name: 'Search', exact: true }).first(), { dur: 0.4 });
    await s.settleFrames(12);
    await s.park(0.3);
    s.cursor = false;
    await s.camera(await framed(s, 'Processes', ['REFUND-31']), { zmax: 1.6, dur: 0.8, pad: 40 });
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
    await s.camera(await framed(s, 'Processes', ['CLEAN-204', 'ROOM-204']), { zmax: 1.6, dur: 1.0, pad: 40 });
    await s.untilCue(1, -0.8);
    await s.camera('full', { dur: 0.4 });
    await s.page.context().clearCookies();
    await s.page.context().addCookies(cookie(FELIX).map((k) => ({ url: c.base, ...k })));
    await s.page.goto(c.base + '/workflow/processes');
    await s.settleFrames(14);
    for (let i = 0; i < 40 && !(await visibleText(s, 'REFUND-31').isVisible()); i++) await s.settleFrames(2);
    await s.camera(await framed(s, 'Processes', ['CLEAN-204', 'REFUND-31']), { zmax: 1.6, dur: 0.9, pad: 40 });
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
    await s.camera(await framed(s, 'Tasks', ['ROOM-204']), { zmax: 1.6, dur: 0.9, pad: 40 });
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
    // The toast, whole: from its 'Not allowed' to the end of its message (the message's text node also sits in an
    // off-screen live region, so it is not a usable camera target itself).
    const na = await s.box(s.page.getByText('Not allowed', { exact: true }).filter({ visible: true }).first());
    await s.camera({ x: na.x - 12, y: na.y - 24, width: 1000, height: na.height + 48 }, { zmax: 1.6, dur: 1.0, pad: 40 });
  }, { cookies: cookie(HANA) });
}
