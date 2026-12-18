// Chapter 24 (deep dive 7: incidents) — the series app (examples/video-series), fresh. Off camera: a tour group's
// booking (group-guarantee, GROUP-7) whose card the issuer declines, then the payment provider's outage switch on
// and four bookings (card-guarantee, GUAR-1..4) whose guarantee fails until its retries run out. On camera: the
// Incidents page, an incident's detail, the group's Errors tab with its child's reason, the gauge and the REST
// API, Complete step on the group with a reason, and — the outage off — Retry all, its batch, nothing left.
const SA = 'examples/video-series';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const shown = (cmd) => cmd.replaceAll('$ENGINE', 'localhost:8096');
const term = (c, id, cmd) => c.term(id, cmd, { cwd: SA, show: shown(cmd) });
const visibleText = (s, t) => s.page.getByText(t, { exact: true }).filter({ visible: true }).first();
const tab = (s, name) => s.page.getByText(name, { exact: true }).filter({ visible: true }).first();
const union = (bs) => {
  const x = Math.min(...bs.map((b) => b.x)), y = Math.min(...bs.map((b) => b.y));
  return { x, y, width: Math.max(...bs.map((b) => b.x + b.width)) - x, height: Math.max(...bs.map((b) => b.y + b.height)) - y };
};
const openTab = (c, id, name) => async (page) => {
  await c.open(`/workflow/processes/${id}`, `text=${name}`)(page);
  await page.getByText(name, { exact: true }).first().click();
  for (let i = 0; i < 25; i++) { await page.clock.runFor(100); await sleep(50); }
};
const typeInto = async (s, label, text) => {
  await s.page.getByLabel(label).first().scrollIntoViewIfNeeded();
  await s.settleFrames(4);
  await s.click(s.page.getByLabel(label).first(), { dur: 0.6 });
  await s.type(text);
};
/** Click, and click again if the dialog it opens is not there yet (a click before the page is ready is lost). */
const clickUntil = async (s, target, dialogText) => {
  for (let i = 0; i < 3; i++) {
    await s.click(target, { dur: i ? 0.3 : 0.6 });
    await s.settleFrames(8);
    if (await s.page.getByText(dialogText).first().isVisible().catch(() => false)) return;
  }
};
const incidents = async (c) => (await c.api('/workflow/api/incidents')).incidents;
const byFamily = (list, text) => list.find((i) => i.errorFamily.includes(text));

export async function run(c) {
  // Off camera: the evening's group booking (declined card), then the night's outage and four bookings.
  term(c, 'group', `scripts/start.sh group-guarantee GROUP-7 '{"guest": "Sunway Tours", "booking": "GROUP-7", "card": "**** 0002"}' > /dev/null`);
  await c.waitFor(async () => (await incidents(c)).length >= 2, 'the declined group', 60000);
  term(c, 'outage-on', `curl -s -X POST "$ENGINE/fake/card-guarantees/outage?on=true"`);
  for (const [i, guest] of [[1, 'Alba Ruiz'], [2, 'Bruno Costa'], [3, 'Chen Wei'], [4, 'Dana Levi']]) {
    term(c, `guar-${i}`, `scripts/start.sh card-guarantee GUAR-${i} '{"guest": "${guest}", "booking": "GUAR-${i}", "card": "**** 4242"}' > /dev/null`);
    await sleep(1500);
  }
  const outage = await c.waitFor(async () => { const i = byFamily(await incidents(c), 'PROVIDER_UNAVAILABLE'); return i?.processes === 4 && i; }, 'the outage incident with four bookings', 120000);
  const group = await c.processByKey('GROUP-7');
  await sleep(2500);   // the gauge is counted every 2 s in the series app

  // incidents: the page, the three groups.
  await c.shot('incidents', c.open('/workflow/incidents', 'text=group-guarantee'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.untilCue(2, -0.3);
    const h1 = await s.box(s.page.locator('h1, h2, h3').filter({ hasText: 'Incidents' }).filter({ visible: true }).first());
    const l1 = await s.box(s.page.getByText(/^CARD_DECLINED/).first());
    await s.camera({ x: 0, y: h1.y - 10, width: 1300, height: l1.y + l1.height + 14 - (h1.y - 10) }, { zmax: 1.8, dur: 1.0, pad: 20 });
    await s.untilCue(3, 0.2);
    // Step, Error, Failed steps and Processes of the three rows, with their header.
    const hd = await s.box(visibleText(s, 'Failed steps'));
    await s.camera({ x: 570, y: hd.y - 12, width: 720, height: l1.y + l1.height + 12 - (hd.y - 12) }, { zmax: 2.0, dur: 0.9, pad: 20 });
  });

  // detail: the outage incident — family, latest error, counts; then its processes.
  await c.shot('detail', c.open(`/workflow/incidents/${outage.key}`, 'text=Error family'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.3);
    await s.camera(union([await s.box(s.page.locator('h1, h2, h3').filter({ hasText: 'Incident' }).filter({ visible: true }).first()),
      await s.box(visibleText(s, 'Last seen'))]), { zmax: 1.6, dur: 0.9, pad: 40 });
    await s.untilCue(1, -0.2);
    const t = await s.box(s.page.locator('h4').filter({ hasText: 'Processes' }).first()), r = await s.box(visibleText(s, 'GUAR-1'));
    await s.camera({ x: 0, y: t.y - 10, width: 1700, height: r.y + r.height + 10 - (t.y - 10) }, { zmax: 1.6, dur: 0.9, pad: 20 });
  });

  // child: the group's Errors tab — its own line, and the child's reason against the step that started it.
  await c.shot('child', openTab(c, group.id, 'Errors'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    const tb = await s.box(tab(s, 'Errors')), row = await s.rowBox(s.page.getByText(/CARD_DECLINED/).first(), { before: 1200, span: 1700 });
    await s.camera({ x: 0, y: tb.y - 10, width: row.x + row.width, height: row.y + row.height - tb.y + 20 }, { zmax: 1.5, dur: 1.0, pad: 20 });
    await s.untilCue(1, 0.6);
    // Step and Message columns of the two rows, with room below so the toolbar stays out of the frame.
    const st = await s.box(visibleText(s, 'Step')), m = await s.box(s.page.getByText(/CARD_DECLINED/).first());
    await s.camera({ x: st.x - 20, y: st.y - 12, width: m.x + m.width + 20 - (st.x - 20), height: 480 }, { zmax: 1.7, dur: 0.9, pad: 10 });
  });

  // byhand: the group's toolbar; Complete step with a reason; the Operations tab.
  await c.shot('byhand', openTab(c, group.id, 'Steps'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.3);
    await s.camera(['Migrate…', 'Retry from step', 'Complete step', 'Copy state', 'Retry from failure', 'Restart from the beginning', 'Set variables'].map((t) => visibleText(s, t)), { zmax: 1.7, dur: 0.9, pad: 20 });
    await s.untilCue(3, -0.6);
    await s.camera('full', { dur: 0.5 });
    s.cursor = true;
    await clickUntil(s, visibleText(s, 'Complete step'), 'Complete a step by hand');
    await s.camera([s.page.getByText('Complete a step by hand').first(), s.page.getByRole('button', { name: 'Complete step' }).last()], { zmax: 1.8, dur: 0.7, pad: 50 });
    await typeInto(s, 'Reason', 'Tour operator guaranteed the group by phone');
    await s.click(s.page.getByRole('button', { name: 'Complete step' }).last(), { dur: 0.6 });
    await s.settleFrames(12);
    await s.camera('full', { dur: 0.6 });
    await s.settleFrames(12);
    await s.untilCue(4, -0.8);
    await s.click(tab(s, 'Operations'), { dur: 0.6 });
    await s.settleFrames(10);
    await s.park(0.3);
    s.cursor = false;
    const ot = await s.box(tab(s, 'Operations')), line = await s.rowBox(s.page.getByText(/\[complete-step\]/).first(), { before: 1500, span: 1800 });
    await s.camera({ x: 0, y: ot.y - 10, width: 1350, height: line.y + line.height - ot.y + 20 }, { zmax: 1.6, dur: 1.0, pad: 20 });
  });

  // watch: the audit line over REST, the gauge, then the incidents over REST.
  term(c, 'audit', `ID=$(curl -s "$ENGINE/workflow/api/processes/by-key?businessKey=GROUP-7" | jq -r .id); curl -s $ENGINE/workflow/api/processes/$ID/logs | jq -r '.[].message | select(startswith("[complete-step]"))'`);
  term(c, 'gauge', `curl -s $ENGINE/actuator/prometheus | grep '^eventconductor_incidents_open'`);
  term(c, 'api', `curl -s $ENGINE/workflow/api/incidents | jq -r '.incidents[] | "\\(.processes) × \\(.stepId): \\(.errorFamily)"'`);

  // Off camera: the declined card's run is settled — the group was guaranteed by phone — so it is cancelled.
  const child = (await c.api(`/workflow/api/processes?definitionId=card-guarantee&status=ERROR&size=50`)).content.find((p) => p.businessKey.startsWith('parent:'));
  if (child) await fetch(`${c.base}/workflow/api/processes/${child.id}/cancel`, { method: 'POST' });
  term(c, 'outage-off', `curl -s -X POST "$ENGINE/fake/card-guarantees/outage?on=false"`);

  // batch: Retry all on the outage incident, the batch's page, then the incident again: resolved.
  await c.shot('batch', c.open(`/workflow/incidents/${outage.key}`, 'text=Error family'), async (s) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.untilCue(1, -0.4);
    s.cursor = true;
    await clickUntil(s, s.page.getByText('Retry all', { exact: true }).first(), 'Retry every process of this incident');
    await s.camera([s.page.getByText('Retry every process of this incident').first(), s.page.getByRole('button', { name: 'Retry all' }).last()], { zmax: 1.8, dur: 0.7, pad: 50 });
    await typeInto(s, 'Reason', 'Payment provider back up');
    await s.click(s.page.getByRole('button', { name: 'Retry all' }).last(), { dur: 0.6 });
    await s.settleFrames(6);
    await s.camera('full', { dur: 0.6 });
    await s.settleFrames(12);
    await sleep(6000);   // real time: the batch runs in the app meanwhile
    const batch = (await c.api('/workflow/api/batch-operations'))[0];
    await s.untilCue(3, -0.6);
    await s.page.goto(`${c.base}/workflow/batchOperations/${batch.id}`);
    await s.settleFrames(14);
    await s.park(0.3);
    s.cursor = false;
    // The page as it is: its two columns span the width, so a zoom would cut the right one.
    await s.camera('full', { dur: 0.6 });
    await c.waitFor(async () => (await incidents(c)).length === 0, 'every incident resolved', 60000);
    await s.untilCue(4, -0.5);
    // The resolved incident's own page fails to render (IncidentDetailView leaves `members` null — a product bug,
    // reported), so the scene ends on the Incidents page: empty.
    await s.page.goto(`${c.base}/workflow/incidents`);
    await s.settleFrames(14);
    await s.camera('full', { dur: 0.6 });
  });
}
