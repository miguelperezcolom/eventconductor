const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { runnerCommand, resolveJava, startRunner } = require('../out/localRun');
const { DebugTracker, graphDebugState, stepBlocks, definitionIdOf } = require('../out/nodeBreakpoints');
const dapClient = require('./support/dapClient.cjs');

// End to end against the real workflow-runner: the command line the extension builds, its listening line, and the
// DAP conversation VS Code has with it, seen through the extension's tracker. Needs the runner jar — set
// EC_RUNNER_JAR, or build it (mvn -pl modules/workflow-test,modules/workflow-runner -am install); skipped without.
const repo = path.resolve(__dirname, '../../..');
const jar = process.env.EC_RUNNER_JAR || path.join(repo, 'modules/workflow-runner/target/workflow-runner-1.0-SNAPSHOT-exec.jar');
const program = path.join(repo, 'modules/workflow-runner/src/test/resources/runs/approval.ec.yaml');
const skip = !fs.existsSync(jar) || !fs.existsSync(program) ? 'no runner jar (set EC_RUNNER_JAR or build modules/workflow-runner)' : false;
const quiet = { appendLine() {} };

async function session(configuration, launch, t) {
  const { command, args } = runnerCommand({ program, ...configuration }, resolveJava({ javaHome: process.env.JAVA_HOME }), jar);
  const { process: child, port } = await startRunner(command, args, repo, quiet, 120_000);
  const exited = new Promise(resolve => child.once('exit', code => resolve(code)));
  t.after(() => { if (child.exitCode === null) child.kill(); });
  const tracker = new DebugTracker();
  const client = await dapClient(port, tracker);
  t.after(() => client.close());
  const initialize = await client.request('initialize', { adapterID: 'eventconductor', linesStartAt1: true, columnsStartAt1: true });
  assert.equal(initialize.body.supportsFunctionBreakpoints, true);
  await client.event('initialized');
  await client.request('launch', { type: 'eventconductor', request: 'launch', program, ...launch });
  return { client, tracker, exited };
}

/** The console text mirrored so far (output events). */
const consoleText = client => client.all.filter(m => m.event === 'output').map(m => m.body.output).join('');
const until = async (check, ms = 60_000) => {
  const end = Date.now() + ms;
  while (!check()) { if (Date.now() > end) throw new Error('timed out'); await new Promise(r => setTimeout(r, 50)); }
};

test('debug: a node breakpoint stops before its step, the graph lights it, and the REPL answers the USER_TASK', { skip, timeout: 180_000 }, async t => {
  const { client, tracker, exited } = await session({}, {}, t);
  const set = await client.request('setFunctionBreakpoints', { breakpoints: [{ name: 'approve' }] });
  assert.equal(set.body.breakpoints[0].verified, true);
  await client.request('setExceptionBreakpoints', { filters: [] });
  await client.request('configurationDone');
  const stopped = await client.event('stopped');
  assert.equal(stopped.body.reason, 'function breakpoint');

  const text = fs.readFileSync(program, 'utf8');
  const blocks = stepBlocks(text);
  const definitionId = definitionIdOf(text, program);
  assert.equal(definitionId, 'approval');
  await until(() => graphDebugState(tracker.view, definitionId, program, blocks).stoppedStepId === 'approve');
  // VS Code asks for threads and the stack next; the top frame is the same step, on its id line.
  await client.request('threads');
  const frames = (await client.request('stackTrace', { threadId: stopped.body.threadId })).body.stackFrames;
  assert.equal(frames[0].line, blocks.find(b => b.id === 'approve').idLine + 1);
  assert.equal(graphDebugState(tracker.view, definitionId, program, blocks).overlay.start.state, 'COMPLETED');

  await client.request('continue', { threadId: stopped.body.threadId });
  assert.equal(graphDebugState(tracker.view, definitionId, program, blocks).stoppedStepId, '', 'running again: nothing lit');
  await until(() => /waiting for a person/.test(consoleText(client)));
  const answer = await client.request('evaluate', { expression: 'approved=false', context: 'repl' });
  assert.equal(answer.success, true, JSON.stringify(answer));
  assert.equal((await client.event('exited')).body.exitCode, 0);
  await client.event('terminated');
  assert.equal(await exited, 0);
  assert.equal(tracker.view.states.approval.rejected, 'COMPLETED');
});

test('run without debugging: noDebug ignores breakpoints and still mirrors the console', { skip, timeout: 180_000 }, async t => {
  const { client, exited } = await session({ variables: { approved: true }, offline: true }, { noDebug: true }, t);
  await client.request('setFunctionBreakpoints', { breakpoints: [{ name: 'start' }] });
  await client.request('configurationDone');
  await until(() => /waiting for a person/.test(consoleText(client)));
  assert.equal(client.all.some(m => m.event === 'stopped'), false);
  await client.request('evaluate', { expression: ':abort', context: 'repl' });
  await client.event('terminated');
  assert.notEqual(await exited, null);
});

test('disconnecting ends the run (the session\'s Stop)', { skip, timeout: 180_000 }, async t => {
  const { client, exited } = await session({}, {}, t);
  await client.request('setFunctionBreakpoints', { breakpoints: [{ name: 'approve' }] });
  await client.request('configurationDone');
  await client.event('stopped');
  await client.request('disconnect', { terminateDebuggee: true });
  assert.equal(await exited, 130);
});
