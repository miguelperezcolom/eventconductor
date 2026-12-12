// The IntelliJ graph editor's execution dock: its committed page bundles and the controller in them.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const webview = path.join(__dirname, '..', '..', 'intellij-eventconductor', 'src', 'main', 'resources', 'webview');

test('the IntelliJ execution bundle and dock assets are up to date (npm run bundle-intellij)', () => {
  const esbuild = require('esbuild');
  const { executionOptions, executionOutfile, copies } = require('../scripts/bundle-intellij');
  const fresh = esbuild.buildSync({ ...executionOptions, write: false }).outputFiles[0].text;
  assert.equal(fs.readFileSync(executionOutfile, 'utf8'), fresh, 'run `npm run bundle-intellij` and commit the result');
  for (const copy of copies) assert.equal(fs.readFileSync(copy.to, 'utf8'), fs.readFileSync(copy.from, 'utf8'), copy.to);
});

function load() {
  const window = { crypto: { randomUUID: () => 'run-1' }, atob: s => Buffer.from(s, 'base64').toString('binary'), TextDecoder };
  const sandbox = { window, self: window, setTimeout, clearTimeout, AbortController, console };
  vm.runInNewContext(fs.readFileSync(path.join(webview, 'ec-execution.js'), 'utf8') + '\nwindow.ecExecution = ecExecution;', sandbox);
  return window;
}
const tick = () => new Promise(resolve => setImmediate(resolve));

test('Run → input template → Execute: one test run, then the monitor', async () => {
  const window = load();
  const calls = [], posted = [];
  const graph = { process: { id: 'run-1', name: 'w', status: 'COMPLETED', definitionId: 'w', definitionVersion: 1, variables: {} },
    testRun: true, definition: { steps: [] }, overlay: {}, steps: [] };
  const call = async (op, args) => {
    calls.push([op, args]);
    if (op === 'open') return { endpoint: 'http://127.0.0.1:8080/' };
    if (op === 'start') return { id: args.runId, status: 'PENDING' };
    if (op === 'graph') return graph;
    if (op === 'children') return { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 };
    if (op === 'logs') return [];
    throw new Error('unexpected ' + op);
  };
  const text = 'name: w\nsteps:\n  - { id: s, type: START, name: S }\n  - id: h\n    type: HTTP_CALL\n    name: H\n    http: { url: "https://x/${bookingId}" }\n';
  const controller = new window.ecExecution.IntellijExecutionController(call, () => text, m => posted.push(m));
  await controller.message({ type: 'runWorkflow' });
  assert.deepEqual(posted.map(m => m.type), ['executionOpen', 'variables']);
  assert.deepEqual(JSON.parse(posted[1].value), { bookingId: '' });
  await controller.message({ type: 'startRun', variables: '{"bookingId":"B-1"}' });
  await tick();
  const start = calls.find(([op]) => op === 'start')[1];
  assert.equal(start.runId, 'run-1');
  assert.equal(JSON.stringify(start.variables), '{"bookingId":"B-1"}');
  assert.equal(start.definition.steps[1].type, 'HTTP_CALL');
  assert.ok(posted.some(m => m.type === 'execution' && m.state.graph?.process.status === 'COMPLETED'));
  assert.equal(calls.filter(([op]) => op === 'start').length, 1);
  controller.dispose();
});

test('an uncertain start keeps its runId for Check / Retry, and bad JSON never reaches the host', async () => {
  const window = load();
  const calls = [], posted = [];
  let failures = 1;
  const call = async (op, args) => {
    calls.push([op, args]);
    if (op === 'open') return { endpoint: 'e' };
    if (op === 'start') { if (failures-- > 0) throw new Error('timeout'); return { id: args.runId }; }
    if (op === 'graph') return { process: { id: args.id, status: 'COMPLETED', variables: {} }, definition: { steps: [] }, overlay: {}, steps: [] };
    if (op === 'children') return { content: [], totalPages: 0 };
    return [];
  };
  const controller = new window.ecExecution.IntellijExecutionController(call, () => 'steps: []', m => posted.push(m));
  await controller.message({ type: 'runWorkflow' });
  await controller.message({ type: 'startRun', variables: '[1]' });
  assert.equal(posted.at(-1).type, 'error');
  await controller.message({ type: 'startRun', variables: '{}' });
  assert.equal(posted.at(-1).type, 'submissionError');
  assert.equal(posted.at(-1).uncertain, true);
  await controller.message({ type: 'retrySubmission' });
  await tick();
  const starts = calls.filter(([op]) => op === 'start').map(([, a]) => a.runId);
  assert.deepEqual(starts, ['run-1', 'run-1']);
  controller.dispose();
});

test('the JCEF transport decodes the host reply, errors keep their status', async () => {
  const window = load();
  const sent = [];
  window.__ecHostQuery = json => sent.push(JSON.parse(json));
  const call = window.ecExecution.jcefHostCall();
  const ok = call('graph', { id: 'p' });
  const bad = call('graph', { id: 'q' });
  bad.catch(() => {}); // asserted below
  const b64 = o => Buffer.from(JSON.stringify(o), 'utf8').toString('base64');
  window.__ecHostReply(sent[0].id, b64({ id: sent[0].id, ok: true, value: { ñ: 'é' } }));
  window.__ecHostReply(sent[1].id, b64({ id: sent[1].id, ok: false, message: 'gone', status: 404 }));
  assert.equal(JSON.stringify(await ok), '{"ñ":"é"}');
  await assert.rejects(bad, e => e.message === 'gone' && e.status === 404);
  assert.deepEqual(sent.map(s => s.op), ['graph', 'graph']);
});
