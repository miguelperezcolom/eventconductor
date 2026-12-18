// Chapter 26 (deep dive 9: Workers II — connecting one) — no browser shots: code (the door-card handler in
// examples/video-series/door-tasks, the remote-doors profile, door-worker's properties) and two real runs of
// door-card.ec.yaml. The main app (this chapter's `app`) runs the handler embedded; a second instance of the same app,
// started with the remote-doors profile (script.json "apps": ENGINE_DOORS), serves topic "doors" over HTTP, and
// door-worker/ (built by "before") is started for real as a separate process that long-polls it.
const SA = { cwd: 'examples/video-series' };
const DOORS = process.env.ENGINE_DOORS || 'http://localhost:18227';
const INES = `'{"guest": "Ines Duarte", "room": "214", "nights": "3"}'`;
const MARCO = `'{"guest": "Marco Bellini", "room": "308", "nights": "2"}'`;
const LOG = '../../media/video-series/build/door-worker.log';
const ON_DOORS = { ...SA, env: { ENGINE: DOORS } };

export async function run(c) {
  // 1. Embedded: the series app runs the handler in its own JVM.
  c.term('door-1', `scripts/start.sh door-card DOOR-1 ${INES} | jq -c '{businessKey, status}'`, SA);
  await c.waitFor(async () => { const x = await c.processByKey('DOOR-1'); return x?.status === 'COMPLETED' && x; }, 'DOOR-1 completed', 60000);
  c.term('steps-1', `scripts/steps.sh DOOR-1`, SA);
  c.term('vars-1', `scripts/variables.sh DOOR-1 | jq -c '{guest, doorCard, programmedBy, textedTo}'`, SA);

  // 2. The engine with the remote-doors profile: the task waits in its queue until door-worker comes.
  c.term('door-2', `scripts/start.sh door-card DOOR-2 ${MARCO} | jq -c '{businessKey, status}'`,
    { ...ON_DOORS, show: `export ENGINE=http://localhost:8097; scripts/start.sh door-card DOOR-2 ${MARCO} | jq -c '{businessKey, status}'` });
  await new Promise((r) => setTimeout(r, 3000));
  c.term('steps-2a', `scripts/steps.sh DOOR-2`, ON_DOORS);
  c.term('worker-run',
    `(ENGINE_URL=$ENGINE nohup java -jar door-worker/target/door-worker.jar > ${LOG} 2>&1 &); `
    + `for i in $(seq 1 120); do grep -q 'Door card for room' ${LOG} && break; sleep 0.5; done; `
    + `sed -E 's/^.* : //' ${LOG} | grep -E "remote worker 'door-worker-1' started|Started DoorWorkerApplication|Door card for room" | sed "s#localhost:${new URL(DOORS).port}#localhost:8097#g"`,
    { ...ON_DOORS, show: 'ENGINE_URL=$ENGINE java -jar door-worker/target/door-worker.jar' });
  for (let i = 0; i < 60; i++) {
    const r = await fetch(`${DOORS}/workflow/api/processes/by-key?businessKey=DOOR-2`).then((x) => x.json()).catch(() => null);
    if (r?.status === 'COMPLETED') break;
    await new Promise((res) => setTimeout(res, 500));
  }
  c.term('steps-2b', `scripts/steps.sh DOOR-2`, ON_DOORS);
  c.term('vars-2', `scripts/variables.sh DOOR-2 | jq -c '{guest, doorCard, programmedBy, textedTo}'`, ON_DOORS);
  c.term('stop-worker', `pkill -f door-worker/target/door-worker.jar || true`, SA);
}
