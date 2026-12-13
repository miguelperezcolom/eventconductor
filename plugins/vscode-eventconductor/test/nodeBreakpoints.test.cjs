const test = require('node:test');
const assert = require('node:assert/strict');
const dapClient = require('./support/dapClient.cjs');
const path = require('node:path');
const {
  stepBlocks, stepAtLine, nodeBreakpoints, toggleNodeBreakpoint, definitionIdOf, DebugTracker, graphDebugState,
} = require('../out/nodeBreakpoints');
const { startRunner } = require('../out/localRun');

const DEFINITION = `id: booking
name: Book a room
steps:
  - { id: start, type: START, name: Start }
  - id: charge
    type: ACTION
    name: Charge the card

  - id: rooms
    type: PROCESS
    name: Each room
    steps:
      - id: hold
        type: ACTION
        name: Hold it
  - id: approve
    type: USER_TASK
    name: Approve
`;

test('step blocks: the id line and the lines of each item, inline bodies included', () => {
  const blocks = stepBlocks(DEFINITION);
  assert.deepEqual(blocks.map(b => [b.id, b.idLine, b.startLine, b.endLine]), [
    ['start', 3, 3, 3], ['charge', 4, 4, 6], ['rooms', 8, 8, 14], ['hold', 12, 12, 14], ['approve', 15, 15, 17],
  ]);
  assert.deepEqual(stepBlocks('steps: [unclosed'), [], 'a document that does not parse has none');
});

test('a line belongs to the innermost step whose item holds it', () => {
  const blocks = stepBlocks(DEFINITION);
  assert.equal(stepAtLine(blocks, 5), 'charge');
  assert.equal(stepAtLine(blocks, 9), 'rooms');
  assert.equal(stepAtLine(blocks, 13), 'hold', 'a body line is the body step\'s');
  assert.equal(stepAtLine(blocks, 7), undefined, 'the blank line between items is in none');
  assert.equal(stepAtLine(blocks, 0), undefined);
});

test('node breakpoints: enabled function breakpoints named with a step id, and line breakpoints inside a step', () => {
  const blocks = stepBlocks(DEFINITION);
  const functions = [{ name: 'charge', enabled: true }, { name: 'approve', enabled: false }, { name: 'elsewhere', enabled: true }];
  const lines = [{ line: 13, enabled: true }, { line: 15, enabled: false }, { line: 1, enabled: true }];
  assert.deepEqual(nodeBreakpoints(blocks, functions, lines), ['charge', 'hold']);
});

test('toggling a node without a breakpoint adds a function breakpoint named with its id', () => {
  const blocks = stepBlocks(DEFINITION);
  assert.deepEqual(toggleNodeBreakpoint('approve', blocks, [{ name: 'approve', enabled: false }], []),
    { removeFunctions: [0], removeLines: [], addFunction: 'approve' }, 'a disabled one is replaced, not doubled');
  assert.deepEqual(toggleNodeBreakpoint('start', blocks, [], []), { removeFunctions: [], removeLines: [], addFunction: 'start' });
});

test('toggling a node that has one clears every breakpoint that puts it there', () => {
  const blocks = stepBlocks(DEFINITION);
  const functions = [{ name: 'other', enabled: true }, { name: 'charge', enabled: true }];
  const lines = [{ line: 4, enabled: true }, { line: 6, enabled: false }, { line: 15, enabled: true }];
  assert.deepEqual(toggleNodeBreakpoint('charge', blocks, functions, lines), { removeFunctions: [1], removeLines: [0, 1] });
  // Shown only through a YAML line breakpoint: the node's dot removes that line breakpoint.
  assert.deepEqual(toggleNodeBreakpoint('approve', blocks, functions, lines), { removeFunctions: [], removeLines: [2] });
});

test('definition id: its id, else the file name without the workflow suffix', () => {
  assert.equal(definitionIdOf(DEFINITION, '/w/x.ec.yaml'), 'booking');
  assert.equal(definitionIdOf('name: x\nsteps: []\n', '/w/flows/order.ec.yaml'), 'order');
  assert.equal(definitionIdOf('name: x\n', 'C:\\w\\order.workflow.yml'), 'order');
  assert.equal(definitionIdOf('{"name":"x"}', '/w/order.ec'), 'order');
});

test('tracker: eventconductor.step colours the steps and lights the stopped one; running on clears it', () => {
  const tracker = new DebugTracker();
  const step = (stepId, status, stopped = false, definitionId = 'booking') =>
    tracker.fromAdapter({ type: 'event', event: 'eventconductor.step', body: { threadId: 1, definitionId, stepId, status, stopped } });
  assert.equal(step('start', 'COMPLETED'), true);
  step('charge', 'PENDING', true);
  tracker.fromAdapter({ type: 'event', event: 'stopped', body: { reason: 'function breakpoint', threadId: 1 } });
  const blocks = stepBlocks(DEFINITION);
  assert.deepEqual(graphDebugState(tracker.view, 'booking', '/w/booking.ec.yaml', blocks),
    { stoppedStepId: 'charge', overlay: { start: { state: 'COMPLETED' }, charge: { state: 'PENDING' } } });
  assert.deepEqual(graphDebugState(tracker.view, 'other', '/w/other.ec.yaml', []), { stoppedStepId: '', overlay: undefined },
    'another definition\'s graph shows nothing');
  assert.equal(tracker.fromClient({ type: 'request', command: 'continue' }), true);
  assert.equal(graphDebugState(tracker.view, 'booking', '/w/booking.ec.yaml', blocks).stoppedStepId, '');
  step('child-step', 'PENDING', true, 'room');
  assert.equal(tracker.fromAdapter({ type: 'event', event: 'terminated' }), true);
  assert.equal(tracker.view.stopped, undefined);
});

test('tracker: without eventconductor.step, the top stack frame says where it stopped', () => {
  const tracker = new DebugTracker();
  tracker.fromAdapter({ type: 'event', event: 'stopped', body: { reason: 'step', threadId: 1 } });
  const changed = tracker.fromAdapter({ type: 'response', command: 'stackTrace', success: true,
    body: { stackFrames: [{ id: 1, name: "'Hold it' (ACTION)", line: 13, source: { path: '/w/booking.ec.yaml' } }] } });
  assert.equal(changed, true);
  const blocks = stepBlocks(DEFINITION);
  assert.equal(graphDebugState(tracker.view, 'booking', '/w/booking.ec.yaml', blocks).stoppedStepId, 'hold');
  assert.equal(graphDebugState(tracker.view, 'booking', '/w/elsewhere.ec.yaml', blocks).stoppedStepId, '');
});

// The DAP conversation VS Code has with the runner, against the fake runner: listening line → connect → initialize,
// launch, a function breakpoint on a node, configurationDone → stopped there (the tracker lights it) → continue →
// the run waits for a USER_TASK → a REPL evaluate is the answer → exited 0, terminated.
test('end to end with a fake runner: node breakpoint, stop, continue, answer from the REPL', async t => {
  const program = path.join(__dirname, 'booking.ec.yaml');
  const { process: child, port } = await startRunner(process.execPath, [path.join(__dirname, 'support', 'fakeRunner.cjs'), program, '--debug', '0'],
    __dirname, { appendLine() {} });
  t.after(() => child.kill());
  const tracker = new DebugTracker();
  const client = await dapClient(port, tracker);
  const { request, event, next } = client;

  await request('initialize', { adapterID: 'eventconductor', linesStartAt1: true });
  await event('initialized');
  await request('launch', { program });
  const set = await request('setFunctionBreakpoints', { breakpoints: [{ name: 'charge' }] });
  assert.deepEqual(set.body.breakpoints, [{ verified: true }]);
  await request('configurationDone');
  await event('stopped');
  assert.equal(graphDebugState(tracker.view, 'booking', program, stepBlocks(DEFINITION)).stoppedStepId, 'charge');
  await request('continue', { threadId: 1 });
  assert.equal(tracker.view.stopped, undefined);
  const waiting = await next(m => m.event === 'output' && /waits/.test(m.body.output));
  assert.match(waiting.body.output, /answer in the Debug Console/);
  const answer = await request('evaluate', { expression: 'approved=true', context: 'repl' });
  assert.equal(answer.body.result, 'answered approve: approved=true');
  assert.equal((await event('exited')).body.exitCode, 0);
  await event('terminated');
  assert.deepEqual(tracker.view.states.booking, { start: 'COMPLETED', charge: 'COMPLETED', approve: 'COMPLETED' });
  client.close();
});
