// A minimal DAP client over a socket, as VS Code's DebugAdapterServer is: requests, awaited responses and events,
// and every message fed to a DebugTracker in both directions (what the extension's tracker factory sees).
const net = require('node:net');

module.exports = async function dapClient(port, tracker) {
  const socket = net.connect(port, '127.0.0.1');
  await new Promise((resolve, reject) => socket.once('connect', resolve).once('error', reject));
  let seq = 1;
  let buffer = Buffer.alloc(0);
  const received = [];
  const all = [];
  const waiters = [];
  socket.on('data', chunk => {
    buffer = Buffer.concat([buffer, chunk]);
    for (;;) {
      const header = buffer.indexOf('\r\n\r\n');
      if (header < 0) break;
      const length = Number(/Content-Length: (\d+)/.exec(buffer.slice(0, header).toString())[1]);
      if (buffer.length < header + 4 + length) break;
      const message = JSON.parse(buffer.slice(header + 4, header + 4 + length).toString());
      buffer = buffer.slice(header + 4 + length);
      tracker?.fromAdapter(message);
      all.push(message);
      const waiter = waiters.find(w => w.test(message));
      if (waiter) { waiters.splice(waiters.indexOf(waiter), 1); waiter.resolve(message); } else received.push(message);
    }
  });
  const next = (test, timeoutMs = 60_000) => {
    const seen = received.find(test);
    if (seen) { received.splice(received.indexOf(seen), 1); return Promise.resolve(seen); }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('Timed out waiting for a DAP message')), timeoutMs);
      waiters.push({ test, resolve: m => { clearTimeout(timer); resolve(m); } });
    });
  };
  return {
    all,
    next,
    event: name => next(m => m.type === 'event' && m.event === name),
    request(command, args) {
      const message = { seq: seq++, type: 'request', command, arguments: args };
      tracker?.fromClient(message);
      const json = JSON.stringify(message);
      socket.write(`Content-Length: ${Buffer.byteLength(json)}\r\n\r\n${json}`);
      return next(m => m.type === 'response' && m.request_seq === message.seq);
    },
    close: () => socket.destroy(),
  };
};
