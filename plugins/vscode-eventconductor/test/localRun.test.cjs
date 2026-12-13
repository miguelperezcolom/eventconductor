const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const {
  DEFAULT_RUNNER_VERSION, runnerVersion, runnerUrl, cachedRunner, parseSha256, resolveRunnerJar, NotFoundError, resolveJava,
  runnerCommand, timeoutArgument, parseListeningLine, LineBuffer, startRunner, exitMeaning,
} = require('../out/localRun');

const fakeRunner = path.join(__dirname, 'support', 'fakeRunner.cjs');
const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), 'ec-runner-'));
const quiet = { appendLine() {} };

test('versions: a release, with or without its v; empty is the built-in default; anything else is refused', () => {
  assert.equal(runnerVersion('v2.49.0'), '2.49.0');
  assert.equal(runnerVersion(' 2.49.1-rc.1 '), '2.49.1-rc.1');
  assert.equal(runnerVersion(''), DEFAULT_RUNNER_VERSION);
  assert.equal(runnerVersion(undefined), DEFAULT_RUNNER_VERSION);
  assert.throws(() => runnerVersion('../../etc'), /Not an engine version/);
  assert.equal(runnerUrl('2.49.0'),
    'https://github.com/miguelperezcolom/eventconductor/releases/download/v2.49.0/eventconductor-runner-2.49.0.jar');
  assert.equal(cachedRunner('/cache', 'v2.49.0'), path.join('/cache', '2.49.0', 'eventconductor-runner-2.49.0.jar'));
});

test('the .sha256 file: a bare digest or sha256sum output', () => {
  const digest = 'a'.repeat(64);
  assert.equal(parseSha256(digest + '\n'), digest);
  assert.equal(parseSha256(`${digest.toUpperCase()}  eventconductor-runner-2.49.0.jar\n`), digest);
  assert.throws(() => parseSha256('<html>Not Found</html>'), /no SHA-256/);
});

function downloader(files, log = []) {
  return {
    async text(url) { log.push(url); if (!(url in files)) throw new NotFoundError(url); return files[url]; },
    async toFile(url, target) { log.push(url); if (!(url in files)) throw new NotFoundError(url); fs.writeFileSync(target, files[url]); },
  };
}

test('jar: downloaded once, checked against its digest, then served from the cache per version', async () => {
  const cacheRoot = tmp();
  const jar = 'PK fake runner';
  const url = runnerUrl('2.49.0');
  const log = [];
  const files = { [url]: jar, [url + '.sha256']: crypto.createHash('sha256').update(jar).digest('hex') + '  x.jar\n' };
  const first = await resolveRunnerJar({ version: '2.49.0', cacheRoot, downloader: downloader(files, log) });
  assert.equal(first, cachedRunner(cacheRoot, '2.49.0'));
  assert.equal(fs.readFileSync(first, 'utf8'), jar);
  assert.equal(log.length, 2);
  const again = await resolveRunnerJar({ version: 'v2.49.0', cacheRoot, downloader: downloader({}, log) });
  assert.equal(again, first);
  assert.equal(log.length, 2, 'no download when cached');
});

test('jar: a digest that does not match runs nothing and caches nothing', async () => {
  const cacheRoot = tmp();
  const url = runnerUrl('2.49.0');
  const files = { [url]: 'tampered', [url + '.sha256']: 'b'.repeat(64) };
  await assert.rejects(resolveRunnerJar({ version: '2.49.0', cacheRoot, downloader: downloader(files) }), /does not match its published SHA-256/);
  assert.deepEqual(fs.readdirSync(path.join(cacheRoot, '2.49.0')), [], 'neither the jar nor the .part');
});

test('jar: a release without the runner (404) says to set the jar setting', async () => {
  await assert.rejects(resolveRunnerJar({ version: '2.48.1', cacheRoot: tmp(), downloader: downloader({}) }), error => {
    assert.match(error.message, /2\.48\.1 has no runner jar/);
    assert.match(error.message, /eventconductor\.localRunner\.jar/);
    assert.match(error.message, /eventconductor\.localRunner\.version/);
    return true;
  });
});

test('jar: the setting wins, and must exist', async () => {
  const dir = tmp();
  const jar = path.join(dir, 'workflow-runner-1.0-SNAPSHOT-exec.jar');
  fs.writeFileSync(jar, 'x');
  assert.equal(await resolveRunnerJar({ override: ` ${jar} `, cacheRoot: dir, downloader: downloader({}) }), jar);
  await assert.rejects(resolveRunnerJar({ override: path.join(dir, 'missing.jar'), cacheRoot: dir, downloader: downloader({}) }),
    /set in eventconductor\.localRunner\.jar does not exist/);
});

test('java: the configuration, then the setting, then JAVA_HOME, then the PATH', () => {
  assert.equal(resolveJava({ configured: '/opt/jdk/bin/java', setting: '/x', javaHome: '/y' }), '/opt/jdk/bin/java');
  assert.equal(resolveJava({ setting: '/x/java', javaHome: '/y' }), '/x/java');
  assert.equal(resolveJava({ javaHome: '/usr/lib/jvm/21', platform: 'linux' }), path.join('/usr/lib/jvm/21', 'bin', 'java'));
  assert.equal(resolveJava({ javaHome: 'C:\\jdk', platform: 'win32' }), path.join('C:\\jdk', 'bin', 'java.exe'));
  assert.equal(resolveJava({ platform: 'darwin' }), 'java');
});

test('command line: vmArgs before -jar, the run options, extra args, and always --debug 0 last', () => {
  const { command, args } = runnerCommand({
    program: '/ws/flows/booking.ec.yaml', variables: { guest: 'Ann', nights: 2 }, variablesFile: '/ws/vars.yaml',
    scenario: '/ws/s.yaml#happy', offline: true, timeout: 'pt2m', config: '/ws/eventconductor-dev.properties',
    args: ['--verbose'], vmArgs: ['-Xmx512m'],
  }, '/jdk/bin/java', '/cache/runner.jar');
  assert.equal(command, '/jdk/bin/java');
  assert.deepEqual(args, [
    '-Xmx512m', '-jar', '/cache/runner.jar', '/ws/flows/booking.ec.yaml',
    '--variables', '{"guest":"Ann","nights":2}', '--variables-file', '/ws/vars.yaml', '--scenario', '/ws/s.yaml#happy',
    '--offline', '--timeout', 'PT2M', '--config', '/ws/eventconductor-dev.properties', '--verbose', '--debug', '0',
  ]);
  assert.deepEqual(runnerCommand({ program: 'f.ec.yaml' }, 'java', 'r.jar').args, ['-jar', 'r.jar', 'f.ec.yaml', '--debug', '0']);
  assert.throws(() => runnerCommand({ program: 'f.ec.yaml', variables: [1] }, 'java', 'r.jar'), /variables must be an object/);
  assert.throws(() => runnerCommand({}, 'java', 'r.jar'), /names no program/);
});

test('timeout: an ISO-8601 duration or seconds', () => {
  assert.equal(timeoutArgument(90), 'PT90S');
  assert.equal(timeoutArgument('30'), 'PT30S');
  assert.equal(timeoutArgument('PT1H'), 'PT1H');
  assert.throws(() => timeoutArgument('2 minutes'), /ISO-8601/);
  assert.throws(() => timeoutArgument(-1), /positive/);
});

test('the listening line gives the port; anything else does not', () => {
  assert.equal(parseListeningLine('EventConductor debugger listening on 127.0.0.1:50123'), 50123);
  assert.equal(parseListeningLine('EventConductor debugger listening on 127.0.0.1:50123\r'), 50123);
  assert.equal(parseListeningLine('Picked up JAVA_TOOL_OPTIONS: -Dfile.encoding=UTF-8'), undefined);
  assert.equal(parseListeningLine('EventConductor debugger listening on 10.0.0.5:50123'), undefined, 'loopback only');
  assert.equal(parseListeningLine('EventConductor debugger listening on 127.0.0.1:0'), undefined);
  assert.equal(parseListeningLine('EventConductor debugger listening on 127.0.0.1:99999'), undefined);
});

test('lines split across chunks are put back together', () => {
  const lines = [];
  const buffer = new LineBuffer(line => lines.push(line));
  buffer.push('EventConductor debugger list');
  buffer.push('ening on 127.0.0.1:4711\r\nnext');
  buffer.end();
  assert.deepEqual(lines, ['EventConductor debugger listening on 127.0.0.1:4711', 'next']);
});

test('startRunner: resolves with the port once the line comes, past what the JVM prints first', async t => {
  const { process: child, port } = await startRunner(process.execPath, [fakeRunner, 'flow.ec.yaml'], __dirname, quiet);
  t.after(() => child.kill());
  assert.ok(port > 0);
  await new Promise((resolve, reject) => net.connect(port, '127.0.0.1', resolve).on('error', reject).unref());
});

test('startRunner: a runner that exits first says how, with what it printed', async () => {
  process.env.FAKE_RUNNER_MODE = 'exit';
  try {
    await assert.rejects(startRunner(process.execPath, [fakeRunner], __dirname, quiet), error => {
      assert.match(error.message, /exited before its debugger listened \(bad arguments or definitions\)/);
      assert.match(error.message, /Unknown option --bogus/);
      return true;
    });
  } finally { delete process.env.FAKE_RUNNER_MODE; }
});

test('startRunner: no java, or a runner that never listens, are clear errors', async () => {
  await assert.rejects(startRunner('/no/such/java', ['-jar', 'x.jar'], __dirname, quiet), /Java was not found.*eventconductor\.localRunner\.java/s);
  process.env.FAKE_RUNNER_MODE = 'silent';
  try {
    await assert.rejects(startRunner(process.execPath, [fakeRunner], __dirname, quiet, 300), /did not start its debugger within/);
  } finally { delete process.env.FAKE_RUNNER_MODE; }
});

test('exit codes read as the runner documents them', () => {
  assert.match(exitMeaning(2), /bad arguments/);
  assert.match(exitMeaning(130), /aborted/);
  assert.match(exitMeaning(null, 'SIGKILL'), /SIGKILL/);
});
