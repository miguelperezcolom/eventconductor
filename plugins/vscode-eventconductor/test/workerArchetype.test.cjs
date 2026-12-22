const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { render, workerFiles, stepWorkerFiles, targetPath, withModule, archetypeDefaults } = require('../out/workerArchetype');

// The templates as the extension bundles them (scripts/sync-assets.js copies them from the archetype module).
const ARCHETYPE = path.join(__dirname, '..', 'worker-archetype');
function templates() {
  const root = path.join(ARCHETYPE, 'archetype-resources');
  const out = {};
  const walk = dir => {
    for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, e.name);
      if (e.isDirectory()) walk(full); else out[path.relative(root, full).split(path.sep).join('/')] = fs.readFileSync(full, 'utf8');
    }
  };
  walk(root);
  return out;
}
const defaults = () => archetypeDefaults(fs.readFileSync(path.join(ARCHETYPE, 'archetype-metadata.xml'), 'utf8'));
const options = framework => ({ groupId: 'com.acme', artifactId: 'payments-worker', packageName: 'com.acme.payments', framework, topic: 'payments' });
const text = (files, p) => { const f = files.find(x => x.path === p); assert.ok(f, `no ${p} in ${files.map(x => x.path)}`); return f.content; };

test('directive lines leave nothing; the branch taken is kept', () => {
  const t = '#set( $d = \'$\' )\na\n#if( $f == \'x\' )\nX\n#elseif( $f == \'y\' || $f == \'z\' )\nYZ\n#else\nOTHER\n#end\nb ${d}{URL:http://h} $f\n';
  assert.equal(render(t, { f: 'z' }), 'a\nYZ\nb ${URL:http://h} z\n');
  assert.equal(render(t, { f: 'x' }), 'a\nX\nb ${URL:http://h} x\n');
  assert.equal(render(t, { f: 'q' }), 'a\nOTHER\nb ${URL:http://h} q\n');
});

test('references to nothing stay; method calls on a value', () => {
  assert.equal(render('${EVENTCONDUCTOR_URL:x} ${eventconductor.version} $unknown [$]\\\\{', {}), '${EVENTCONDUCTOR_URL:x} ${eventconductor.version} $unknown [$]\\\\{');
  assert.equal(render('${h.substring(0,1).toLowerCase()}${h.substring(1)}Task', { h: 'ChargeCard' }), 'chargeCardTask');
  assert.throws(() => render('#if( $a == \'b\' )\n', {}), /without #end/);
});

test('paths: the chosen framework, the package, the handler, .gitignore', () => {
  const o = { ...options('quarkus'), handler: 'Charge' };
  assert.equal(targetPath('frameworks/quarkus/src/main/java/__handler__.java', o), 'src/main/java/com/acme/payments/Charge.java');
  assert.equal(targetPath('frameworks/micronaut/src/main/java/Worker.java', o), undefined);
  assert.equal(targetPath('src/test/java/__handler__Test.java', o), 'src/test/java/com/acme/payments/ChargeTest.java');
  assert.equal(targetPath('gitignore', o), '.gitignore');
  assert.equal(targetPath('src/main/resources/application.properties', o), 'src/main/resources/application.properties');
});

test('each framework gets its own sources', () => {
  for (const [fw, sources] of Object.entries({
    'spring-boot': ['SayHello.java', 'Tasks.java', 'Worker.java'], java: ['SayHello.java', 'Tasks.java', 'Worker.java'],
    micronaut: ['RemoteWorkerService.java', 'SayHello.java', 'Tasks.java', 'Worker.java'],
    quarkus: ['RemoteWorkerProducer.java', 'SayHello.java', 'Tasks.java', 'Worker.java'],
  })) {
    const files = workerFiles(options(fw), templates(), defaults());
    assert.deepEqual(files.filter(f => f.path.startsWith('src/main/java/com/acme/payments/')).map(f => path.basename(f.path)).sort(), sources, fw);
    assert.ok(!files.some(f => f.path.startsWith('frameworks/') || f.path.includes('__')), fw);
    assert.match(text(files, 'pom.xml'), /<artifactId>payments-worker<\/artifactId>/);
    assert.doesNotMatch(text(files, 'src/main/resources/application.properties'), /#if|#set/);
  }
});

test('a worker for a step: its id, version, topic and a handler for its fields', () => {
  const o = { ...options('spring-boot'), stepId: 'charge-card', stepVersion: 2, handler: 'ChargeCardHandler', eventconductorVersion: '2.51.0' };
  const files = stepWorkerFiles(o, { describe: 'the step', input: [{ name: 'amount', java: 'Long' }], output: [{ name: 'chargeId', java: 'String' }],
    inputFrom: 'mapping', outputFrom: 'mapping', topic: 'payments' }, templates(), defaults());
  const handler = text(files, 'src/main/java/com/acme/payments/ChargeCardHandler.java');
  assert.match(handler, /@Component\npublic class ChargeCardHandler implements TaskHandler<ChargeCardHandler.In, ChargeCardHandler.Out>/);
  assert.match(handler, /public record In\(Long amount\) \{\}/);
  assert.match(text(files, 'src/main/java/com/acme/payments/Tasks.java'), /new TaskRegistration<>\("charge-card", 2, "payments", ChargeCardHandler.In.class/);
  assert.match(text(files, 'pom.xml'), /<eventconductor.version>2.51.0<\/eventconductor.version>/);
  assert.ok(!files.some(f => f.path.endsWith('ChargeCardHandlerTest.java')));
});

test('the reactor gets the module once', () => {
  const pom = '<project>\n  <modules>\n    <module>app</module>\n  </modules>\n</project>';
  assert.equal(withModule(pom, 'w'), '<project>\n  <modules>\n    <module>app</module>\n    <module>w</module>\n  </modules>\n</project>');
  assert.equal(withModule(withModule(pom, 'w'), 'w'), undefined);
  assert.equal(withModule('<project/>', 'w'), undefined);
});

// The same files as Maven: the archetype's integration-test projects, generated by mvn archetype:generate (build the
// archetype with -Darchetype.test.skip=false first; skipped when they are not there).
const MAVEN = path.join(__dirname, '..', '..', '..', 'modules', 'worker-archetype', 'target');
for (const fw of ['spring-boot', 'java', 'micronaut', 'quarkus']) {
  const project = path.join(MAVEN, 'test-classes', 'projects', fw);
  const generated = path.join(project, 'project', 'greetings-worker');
  test(`renders what mvn archetype:generate gives (${fw})`, { skip: !fs.existsSync(generated) && 'no Maven-generated project' }, () => {
    const props = Object.fromEntries(fs.readFileSync(path.join(project, 'archetype.properties'), 'utf8').split('\n')
      .filter(l => l.includes('=')).map(l => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1).trim()]));
    const mavenDefaults = archetypeDefaults(fs.readFileSync(path.join(MAVEN, 'classes', 'META-INF', 'maven', 'archetype-metadata.xml'), 'utf8'));
    const files = workerFiles({ groupId: props.groupId, artifactId: props.artifactId, version: props.version, packageName: props.package,
      framework: props.framework, topic: props.topic, stepId: props.stepId, stepVersion: props.stepVersion && Number(props.stepVersion),
      handler: props.handler, eventconductorVersion: mavenDefaults.eventconductorVersion }, templates(), mavenDefaults);
    const expected = [];
    const walk = dir => {
      for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
        if (['target', 'build.log'].includes(e.name)) continue;
        const full = path.join(dir, e.name);
        if (e.isDirectory()) walk(full); else expected.push(path.relative(generated, full).split(path.sep).join('/'));
      }
    };
    walk(generated);
    assert.deepEqual(files.map(f => f.path).sort(), expected.sort());
    for (const f of files) assert.equal(f.content, fs.readFileSync(path.join(generated, f.path), 'utf8'), f.path);
  });
}
