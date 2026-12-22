// Chapter 31 (deep dive 14: HTTP_CALL) — the graph editor in real VS Code on the series app's pms-stay.ec.yaml, then
// the series app itself against its local PMS stand-in (/fake/pms): Lena's stay is registered and the answer mapped
// into variables; the PMS restarts (503) and Marco's call is retried; Inés's arrival is past (422), not retried; and
// the step tried alone over REST — the key masked, a secret that is not listed refused, a literal key refused.
// The app runs with a 1 s scan (appArgs) so a retry goes out when its backoff ends rather than up to 10 s later.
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
const W = 'src/main/resources/workflows/pms-stay.ec.yaml';
const LENA = `'{"guest": "Lena Fischer", "arrival": "2026-12-22", "nights": 3}'`;
const MARCO = `'{"guest": "Marco Bianchi", "arrival": "2026-12-23", "nights": 2}'`;
const INES = `'{"guest": "Inés Costa", "arrival": "2026-12-01", "nights": 2}'`;

export async function run(c) {
  await c.vscodeShot('palette', { workspace: 'examples/video-series' }, async (vs) => { await hideSidebar(vs); await vs.quickOpen('pms-stay.ec.yaml'); await sleep(2500); }, async (s, vs) => {
    s.cursor = false;
    await s.cameraNow('full');
    await s.hold(0.4);
    // The palette, from x=0 to just short of the first node's label, so no letter of the graph is cut at the edge;
    // its top on a section heading.
    const section = (name) => s.box(ed(vs).locator('.palette-section').filter({ hasText: name }).first());
    const first = await s.box(vnode(vs, 'Booking confirmed'));
    const waiting = await section('WAITING'), integ = await section('INTEGRATIONS');
    const status = await s.box(vs.page.locator('.part.statusbar').first());
    const ptop = waiting.y - 8;
    const pw = Math.min(first.x - 24, integ.x + integ.width + 260, (status.y - 4 - ptop) * 16 / 9);   // above the status bar
    await s.camera({ x: 0, y: ptop, width: pw, height: pw * 9 / 16 }, { zmax: 3.2, dur: 0.9, pad: 0 });
    await s.untilCue(1, -0.4);
    await s.camera(ed(vs).locator('g.node'), { zmax: 1.6, dur: 1.0 });
    await s.untilCue(2, -1.6);
    s.cursor = true;
    await s.click(vnode(vs, 'Register at the PMS'), { dur: 0.7 });
    await s.settleFrames(10);
    // Wider panel, so the body and each output expression are read whole.
    const grip = await s.box(ed(vs).locator('.prop-resizer').first());
    await s.moveTo({ x: grip.x + grip.width / 2, y: grip.y + grip.height / 2 }, 0.5);
    await s.drag({ x: grip.x + grip.width / 2 - 200, y: grip.y + grip.height / 2 }, { dur: 0.7 });
    await s.settleFrames(6);
    s.cursor = false;
    await s.moveTo({ x: 60, y: s.vh - 60 }, 0.3);
    // A 16:9 frame from just left of the node to the window's right edge, its top at `top`, its bottom moved down
    // into the gap after the field it would cut — so no field is cut at the top or the bottom.
    const fields = ed(vs).locator('.field');
    const panelFrame = async (top) => {
      const pageW = await vs.page.evaluate(() => innerWidth), pageH = await vs.page.evaluate(() => innerHeight);
      const n = await s.box(vnode(vs, 'Register at the PMS'));
      const startLabel = await vnode(vs, 'Booking confirmed').boundingBox();
      let left = n.x - 30;
      const count = await fields.count();
      for (let pass = 0; pass < 3; pass++) {
        let bottom = top + (pageW - left) * 9 / 16;
        for (let i = 0; i < count; i++) {
          const f = await fields.nth(i).boundingBox();   // no wait: hidden fields answer null
          if (f && f.height > 0 && f.y < bottom && f.y + f.height > bottom) bottom = f.y + f.height + 8;
        }
        const h = Math.min(bottom - top, pageH - top);
        left = pageW - h * 16 / 9;
        // the start node's label: wholly in the frame or wholly out of it
        if (startLabel && left > startLabel.x - 12 && left < startLabel.x + startLabel.width + 12) { left = startLabel.x - 16; continue; }
        return { x: left, y: top, width: h * 16 / 9, height: h };
      }
      const h = (pageW - left) * 9 / 16;
      return { x: left, y: top, width: pageW - left, height: h };
    };
    const scrollTo = (loc, by) => loc.evaluate((e, by) => {
      e.scrollIntoView({ block: 'start' });
      let p = e.parentElement; while (p && p.scrollHeight <= p.clientHeight) p = p.parentElement;
      if (p) p.scrollTop -= by;
    }, by);
    const methodField = fields.filter({ hasText: 'Method' }).first();
    await scrollTo(methodField, 60);
    await s.settleFrames(6);
    const header = await s.box(ed(vs).getByText('Step Properties', { exact: true }).first());
    await s.camera(await panelFrame(header.y - 10), { zmax: 3, dur: 0.9, pad: 0 });
    await s.untilCue(2, 2.4);
    const bodyField = ed(vs).locator('.field:has([data-http="body"])').first();
    await scrollTo(bodyField, 70);
    await s.settleFrames(6);
    await s.camera(await panelFrame((await s.box(bodyField)).y - 10), { zmax: 3, dur: 0.8, pad: 0 });
  });

  c.term('lena-start', `scripts/start.sh pms-stay PMS-1 ${LENA} | jq -c '{businessKey, status}'`, SA);
  await c.waitFor(async () => (await c.processByKey('PMS-1'))?.status === 'COMPLETED', 'PMS-1 completed');
  c.term('lena-vars', `scripts/variables.sh PMS-1 | jq -c '{pmsStayId, roomNumber, floor}'`, SA);

  c.term('marco-start', `scripts/http-pms-busy.sh 1 && scripts/start.sh pms-stay PMS-2 ${MARCO} | jq -c '{businessKey, status}'`, SA);
  await c.waitFor(async () => (await c.processByKey('PMS-2'))?.status === 'COMPLETED', 'PMS-2 completed', 30000);
  c.term('marco-log', `scripts/logs.sh PMS-2 'HTTP_|retry|Backoff'; scripts/steps.sh PMS-2 | grep '"pms-register"'; scripts/variables.sh PMS-2 | jq -c '{pmsStayId, roomNumber}'`, SA);

  c.term('ines-start', `scripts/start.sh pms-stay PMS-3 ${INES} > /dev/null && sleep 1 && scripts/steps.sh PMS-3 | grep '"pms-register"'`, SA);
  await c.waitFor(async () => (await stepStatus(c, 'PMS-3', 'pms-register')) === 'ERROR', 'PMS-3 failed', 30000);
  c.term('ines-log', `scripts/logs.sh PMS-3 'HTTP_'`, SA);

  c.term('try-ok', `scripts/http-try.sh pms-register ${LENA} execute < ${W} | jq -c '{outcome, sent: .request.headers, variables}'`, SA);
  c.term('try-home', `sed 's/PMS_API_KEY/HOME/' ${W} | scripts/http-try.sh pms-register ${LENA} execute | jq -r .error`, SA);
  c.term('try-literal', `sed 's/\${secret:PMS_API_KEY}/my-pms-key/' ${W} | scripts/http-try.sh pms-register ${LENA} execute | jq -r .detail`, SA);
}
