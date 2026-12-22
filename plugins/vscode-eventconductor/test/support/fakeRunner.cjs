// A stand-in for `java -jar eventconductor-runner.jar <file> … --debug 0`, speaking just enough DAP
// (DEBUG-PROTOCOL.md) for the extension's tests: the listening line, a run of two steps that stops at a function
// breakpoint, the console mirrored as output events, and a REPL evaluate answering a waiting USER_TASK.
// FAKE_RUNNER_MODE=exit makes it fail before listening, as a runner with bad arguments does (exit code 2).
const net = require('node:net');

const args = process.argv.slice(2);
if (process.env.FAKE_RUNNER_MODE === 'exit') {
  console.error('Unknown option --bogus');
  process.exit(2);
}
if (process.env.FAKE_RUNNER_MODE === 'silent') {
  setTimeout(() => {}, 60_000);
  return;
}
const program = args.find(a => !a.startsWith('-'));
const server = net.createServer(socket => {
  server.close();
  let seq = 1;
  let buffer = Buffer.alloc(0);
  const send = message => {
    const json = JSON.stringify({ seq: seq++, ...message });
    socket.write(`Content-Length: ${Buffer.byteLength(json)}\r\n\r\n${json}`);
  };
  const event = (name, body) => send({ type: 'event', event: name, body });
  const respond = (request, body = {}) => send({ type: 'response', request_seq: request.seq, command: request.command, success: true, body });
  let breakpoints = [];
  let noDebug = false;
  let waiting = false;
  const step = (stepId, status, stopped = false) =>
    event('eventconductor.step', { threadId: 1, processId: 'p1', definitionId: 'booking', stepId, status, stopped });
  // Runs the steps from `index`; `resumed` is the step it was stopped at, which runs now without stopping again.
  const runFrom = (index, resumed = -1) => {
    const steps = ['start', 'charge', 'approve'];
    for (let i = index; i < steps.length; i++) {
      const id = steps[i];
      if (!noDebug && i !== resumed && breakpoints.includes(id)) {
        step(id, 'PENDING', true);
        event('stopped', { reason: 'function breakpoint', threadId: 1, description: `Before '${id}'` });
        current = i;
        return;
      }
      if (id === 'approve') {
        step(id, 'RUNNING');
        event('output', { category: 'stdout', output: "USER_TASK 'approve' waits: answer in the Debug Console (key=value, JSON, :fail CODE)\n" });
        waiting = true;
        return;
      }
      step(id, 'COMPLETED');
      event('output', { category: 'stdout', output: `✓ ${id}\n` });
    }
  };
  let current = 0;
  const finish = code => { event('exited', { exitCode: code }); event('terminated', {}); setTimeout(() => process.exit(code), 20); };
  socket.on('data', chunk => {
    buffer = Buffer.concat([buffer, chunk]);
    for (;;) {
      const header = buffer.indexOf('\r\n\r\n');
      if (header < 0) return;
      const length = Number(/Content-Length: (\d+)/.exec(buffer.slice(0, header).toString())[1]);
      if (buffer.length < header + 4 + length) return;
      const request = JSON.parse(buffer.slice(header + 4, header + 4 + length).toString());
      buffer = buffer.slice(header + 4 + length);
      switch (request.command) {
        case 'initialize': respond(request, { supportsConfigurationDoneRequest: true, supportsFunctionBreakpoints: true }); event('initialized'); break;
        case 'launch': noDebug = !!request.arguments?.noDebug; respond(request); break;
        case 'setFunctionBreakpoints':
          breakpoints = request.arguments.breakpoints.map(b => b.name);
          respond(request, { breakpoints: breakpoints.map(name => ({ verified: ['start', 'charge', 'approve'].includes(name) })) });
          break;
        case 'setBreakpoints': respond(request, { breakpoints: (request.arguments.breakpoints ?? []).map(() => ({ verified: false })) }); break;
        case 'configurationDone': respond(request); event('output', { category: 'stdout', output: `▶ ${program}\n` }); runFrom(0); break;
        case 'threads': respond(request, { threads: [{ id: 1, name: 'booking (bk-1)' }] }); break;
        case 'stackTrace':
          respond(request, { stackFrames: [{ id: 1, name: "'Charge' (ACTION)", line: 7, column: 1, source: { path: program } }], totalFrames: 1 });
          break;
        case 'continue': respond(request, { allThreadsContinued: true }); event('continued', { threadId: 1 }); runFrom(current, current); break;
        case 'evaluate':
          if (request.arguments.context === 'repl' && waiting) {
            waiting = false;
            respond(request, { result: `answered approve: ${request.arguments.expression}`, variablesReference: 0 });
            step('approve', 'COMPLETED');
            finish(0);
          } else respond(request, { result: 'not waiting', variablesReference: 0 });
          break;
        case 'disconnect': case 'terminate': respond(request); finish(130); break;
        default: respond(request);
      }
    }
  });
});
server.listen(0, '127.0.0.1', () => {
  process.stdout.write('Picked up JAVA_TOOL_OPTIONS: -Dfile.encoding=UTF-8\n');
  process.stdout.write(`EventConductor debugger listening on 127.0.0.1:${server.address().port}\n`);
});
