const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { once } = require('node:events');
const { tryableSteps, samplesPath, isSamplesFile, parseSamples, newSamplesFile, chainVariables, formatResult, tryRequest, nextCursor } = require('../out/trySteps');
const { EngineClient } = require('../out/engineClient');

const DEFINITION = `id: guest-care
name: Look after a guest
steps:
  - { id: start, type: START, name: Start }
  - id: lookup
    type: HTTP_CALL
    name: Look the booking up
    http: { connection: pms, path: "/bookings/\${bookingId}" }
  - id: notify
    type: PUBLISH_EVENT
    name: Tell guest relations
    event: { destination: guest-relations, type: complaint, payload: { guest: "\${guest}" } }
  - id: body
    type: PROCESS
    name: Inline
    steps:
      - id: shape
        type: TRANSFORM
        name: Shape
        set: { headline: "Booking \${bookingId} for \${guest} at \${now}" }
  - { id: review, type: USER_TASK, name: Review, formId: review }
`;

test('the tryable steps are found with the line of their id, inline bodies included', () => {
  const steps = tryableSteps(DEFINITION);
  assert.deepEqual(steps.map(step => [step.id, step.type, step.line, step.executable, step.kind]), [
    ['lookup', 'HTTP_CALL', 4, true, 'step'],
    ['notify', 'PUBLISH_EVENT', 8, false, 'step'],
    ['shape', 'TRANSFORM', 16, true, 'step'],
  ]);
  assert.deepEqual(tryableSteps('steps: [ {id: x, type: HTTP_CALL'), []);
  assert.equal(tryableSteps('{"steps":[{"id":"t","type":"RULE","ruleId":"r"}]}')[0].id, 't');
});

test('the samples sidecar sits next to the definition', () => {
  assert.equal(samplesPath('/w/booking.ec.yaml'), '/w/booking.ec.samples.yaml');
  assert.equal(samplesPath('/w/booking.ec'), '/w/booking.ec.samples.yaml');
  assert.equal(samplesPath('/w/booking.workflow.yml'), '/w/booking.ec.samples.yaml');
  assert.ok(isSamplesFile('/w/booking.ec.samples.yaml'));
  assert.ok(!isSamplesFile('/w/booking.ec.yaml'));
});

test('samples are read, and a broken file says why', () => {
  const samples = parseSamples(`samples:
  - name: vip guest
    description: A returning guest
    variables: { bookingId: B-42, nights: 3, stays: [{ night: 1 }] }
  - name: empty
`);
  assert.equal(samples.length, 2);
  assert.deepEqual(samples[0].variables, { bookingId: 'B-42', nights: 3, stays: [{ night: 1 }] });
  assert.deepEqual(samples[1].variables, {});
  assert.deepEqual(parseSamples(''), []);
  assert.throws(() => parseSamples('samples: {a: 1}'), /samples:/);
  assert.throws(() => parseSamples('samples:\n  - variables: {}'), /no name/);
  assert.throws(() => parseSamples('samples:\n  - name: x\n    variables: [1]'), /mapping/);
});

test('a new sidecar lists the variables the step reads', () => {
  const created = parseSamples(newSamplesFile(DEFINITION, 'shape'));
  assert.deepEqual(Object.keys(created[0].variables).sort(), ['bookingId', 'guest']);
});

test('chain mode lays the previous output over the previous variables', () => {
  const result = { stepId: 'shape', stepType: 'TRANSFORM', mode: 'execute', outcome: 'COMPLETED',
    variables: { headline: 'Hi', nights: '4' }, removed: ['draft'] };
  assert.deepEqual(chainVariables({ bookingId: 'B-42', nights: 3, draft: 'x' }, result),
    { bookingId: 'B-42', nights: '4', headline: 'Hi' });
  assert.deepEqual(chainVariables({ a: 1 }, { ...result, outcome: 'FAILED', removed: [] }), { a: 1 });
});

test('a result reads as what was sent, then what came back', () => {
  const text = formatResult({ stepId: 'lookup', stepType: 'HTTP_CALL', mode: 'execute', outcome: 'COMPLETED', durationMs: 12,
    rendered: { path: '/bookings/B-42' }, request: { method: 'GET', headers: { Authorization: '••••' } },
    response: { status: 200, body: { roomType: 'suite' } }, variables: { roomType: 'suite' } }, 'vip guest');
  assert.match(text, /Executed step 'lookup' \(HTTP_CALL\) with sample 'vip guest'/);
  assert.match(text, /COMPLETED in 12 ms/);
  assert.ok(text.indexOf('request:') < text.indexOf('response:'));
  assert.match(text, /roomType: suite/);
});

test('the client posts the try and explains a disabled or forbidden engine', async t => {
  const received = [];
  let status = 200;
  const server = http.createServer((req, res) => {
    const chunks = []; req.on('data', c => chunks.push(c)); req.on('end', () => {
      received.push({ path: req.url, body: JSON.parse(Buffer.concat(chunks)) });
      res.writeHead(status, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(status === 200 ? { stepId: 'lookup', outcome: 'RENDERED', rendered: {} } : { detail: 'nope' }));
    });
  });
  server.listen(0, '127.0.0.1'); await once(server, 'listening');
  t.after(() => { server.closeAllConnections(); server.close(); });
  const client = new EngineClient(`http://127.0.0.1:${server.address().port}`, { apiKey: 'synthetic-key' });
  const request = { definition: DEFINITION, stepId: 'lookup', variables: { bookingId: 'B-42' }, mode: 'render' };
  assert.equal((await client.tryStep(request)).outcome, 'RENDERED');
  assert.equal(received[0].path, '/workflow/api/try/step');
  assert.deepEqual(received[0].body, request);
  status = 404;
  await assert.rejects(client.tryStep(request), /workflow.try.enabled=true/);
  status = 429;
  await assert.rejects(client.tryStep(request), /nope/);
});

const POLLING = `id: partner-bookings
name: Bookings from the partner sheet
triggers:
  - id: complaints
    destination: guest-relations
    type: complaint
  - id: partner-rows
    poll:
      every: PT5M
      http: { connection: partner-sheet, method: GET, path: /rows, query: { since: "\${cursor}" } }
      items: body.values
      itemId: "\${item[0]}"
steps:
  - { id: start, type: START, name: Start }
  - id: lookup
    type: HTTP_CALL
    name: Look the booking up
    http: { connection: pms, path: "/bookings/\${bookingId}" }
`;

test('a trigger with poll: gets a ▶ too, an event trigger does not', () => {
  assert.deepEqual(tryableSteps(POLLING).map(step => [step.id, step.type, step.line, step.executable, step.kind]), [
    ['partner-rows', 'POLL', 6, true, 'poll'],
    ['lookup', 'HTTP_CALL', 14, true, 'step'],
  ]);
});

test('a poll is tried with a cursor on try/poll, a step with variables on try/step', () => {
  const [poll, step] = tryableSteps(POLLING);
  assert.deepEqual(tryRequest(POLLING, poll, { variables: {}, cursor: '2026-12-01' }, 'execute'),
    { definition: POLLING, triggerId: 'partner-rows', cursor: '2026-12-01', mode: 'execute' });
  assert.deepEqual(tryRequest(POLLING, poll, { variables: {} }, 'render'),
    { definition: POLLING, triggerId: 'partner-rows', cursor: null, mode: 'render' });
  assert.deepEqual(tryRequest(POLLING, step, { variables: { bookingId: 'B-42' } }, 'render'),
    { definition: POLLING, stepId: 'lookup', variables: { bookingId: 'B-42' }, mode: 'render' });
});

test('samples can carry a cursor, and a new sidecar for a poll asks for one', () => {
  const samples = parseSamples(`samples:
  - name: since December
    cursor: 2026-12-01
  - name: vip guest
    variables: { bookingId: B-42 }
`);
  assert.equal(samples[0].cursor, '2026-12-01');
  assert.equal(samples[1].cursor, undefined);
  assert.throws(() => parseSamples('samples:\n  - name: x\n    cursor: { a: 1 }'), /cursor must be text/);
  const created = parseSamples(newSamplesFile(POLLING, 'partner-rows'));
  assert.equal(created[0].cursor, '');
  assert.deepEqual(Object.keys(parseSamples(newSamplesFile(POLLING, 'lookup'))[0].variables), ['bookingId']);
});

test('an executed poll leaves its next cursor, and reads as a poll', () => {
  const result = { stepId: 'partner-rows', stepType: 'POLL', mode: 'execute', outcome: 'COMPLETED', durationMs: 7,
    request: { method: 'GET', url: 'https://sheet.example.com/rows?since=2026-12-01' },
    response: { status: 200, body: { values: [['B-1', 'Ana']] } },
    variables: { __pollResult: { status: 200, items: [{ id: 'B-1', data: ['B-1', 'Ana'] }], cursor: '2026-12-02', found: 1, truncated: false } } };
  assert.equal(nextCursor(result), '2026-12-02');
  assert.equal(nextCursor({ ...result, outcome: 'FAILED' }), undefined);
  assert.equal(nextCursor({ ...result, mode: 'render', outcome: 'RENDERED', variables: null }), undefined);
  assert.equal(nextCursor({ ...result, stepType: 'HTTP_CALL' }), undefined);
  const text = formatResult(result, "cursor '2026-12-01' (sample 'since December')");
  assert.match(text, /Executed poll trigger 'partner-rows' with cursor '2026-12-01'/);
  assert.match(text, /cursor: 2026-12-02/);
});

test('the client posts a poll try to try/poll', async t => {
  const received = [];
  let status = 200;
  const server = http.createServer((req, res) => {
    const chunks = []; req.on('data', c => chunks.push(c)); req.on('end', () => {
      received.push({ path: req.url, body: JSON.parse(Buffer.concat(chunks)) });
      res.writeHead(status, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(status === 200 ? { stepId: 'partner-rows', stepType: 'POLL', outcome: 'RENDERED', rendered: {} } : { detail: 'nope' }));
    });
  });
  server.listen(0, '127.0.0.1'); await once(server, 'listening');
  t.after(() => { server.closeAllConnections(); server.close(); });
  const client = new EngineClient(`http://127.0.0.1:${server.address().port}`, { apiKey: 'synthetic-key' });
  const request = { definition: POLLING, triggerId: 'partner-rows', cursor: null, mode: 'render' };
  assert.equal((await client.tryStep(request)).outcome, 'RENDERED');
  assert.equal(received[0].path, '/workflow/api/try/poll');
  assert.deepEqual(received[0].body, request);
  await assert.rejects(client.tryStep({ ...request, triggerId: 'other' }), /invalid try result/);
  status = 404;
  await assert.rejects(client.tryStep(request), /workflow.try.enabled=true/);
});
