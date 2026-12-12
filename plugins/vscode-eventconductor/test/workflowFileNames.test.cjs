const assert = require('node:assert/strict');
const test = require('node:test');
const manifest = require('../package.json');

// Every place the extension recognises a workflow file must accept the same names: `*.ec.yaml` is
// the recommended one, `.ec` and `*.workflow.yaml` (and the `.yml` twins) stay supported.
const WORKFLOWS = ['order.ec', 'order.ec.yaml', 'order.ec.yml', 'order.workflow.yaml', 'order.workflow.yml', 'Order.EC.YAML'];
const OTHERS = ['order.yaml', 'contact.ecform', 'pricing.ecrule', 'send.ectask', 'order.ec.json', 'spec.yaml',
  'send.ectask.yaml', 'contact.ecform.yaml', 'slack.ecconnector.yaml', 'pricing.ecrule.yml'];

/** The `resourceFilename =~ /.../flags` regex of a when clause. */
function filenameRegex(when) {
  const m = /resourceFilename =~ \/(.+?)\/([a-z]*)(?:\s|$)/.exec(when);
  assert.ok(m, `when clause does not match on the file name: ${when}`);
  return new RegExp(m[1], m[2]);
}

function glob(pattern) {
  return new RegExp('^' + pattern.replace(/[.+^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*') + '$', 'i');
}

test('Run Workflow is offered in the explorer for every workflow file name, and only for those', () => {
  const entry = manifest.contributes.menus['explorer/context'].find(m => m.command === 'eventconductor.runWorkflow');
  assert.doesNotMatch(entry.when, /resourceExtname/, 'resourceExtname of order.ec.yaml is .yaml');
  assert.match(entry.when, /isWorkspaceTrusted/);
  const regex = filenameRegex(entry.when);
  for (const name of WORKFLOWS) assert.ok(regex.test(name), name);
  for (const name of OTHERS) assert.ok(!regex.test(name), name);
});

test('no menu entry recognises a workflow by the bare .ec extension alone', () => {
  for (const [menu, entries] of Object.entries(manifest.contributes.menus)) {
    for (const entry of entries) assert.doesNotMatch(entry.when || '', /resourceExtname == \.ec(\s|$|&)/, `${menu}: ${entry.command}`);
  }
});

test('the graph editor and the YAML schema cover the same workflow file names', () => {
  const graph = manifest.contributes.customEditors.find(e => e.viewType === 'eventconductor.graphEditor');
  const editorGlobs = graph.selector.map(s => glob(s.filenamePattern));
  const schema = manifest.contributes.yamlValidation.find(v => v.url === './schema/ec.schema.json');
  const schemaGlobs = schema.fileMatch.map(glob);
  for (const name of WORKFLOWS) {
    assert.ok(editorGlobs.some(g => g.test(name)), `graph editor: ${name}`);
    assert.ok(schemaGlobs.some(g => g.test(name)), `schema: ${name}`);
  }
});

test('fileKinds: new .yaml suffixes and old bare extensions, never mistaken for workflows', () => {
  const { declaredKind, isWorkflowFile, preferredName } = require('../out/fileKinds.js');
  for (const name of WORKFLOWS) assert.equal(declaredKind(name), 'workflow', name);
  assert.equal(declaredKind('charge.ectask.yaml'), 'task');
  assert.equal(declaredKind('charge.ectask'), 'task');
  assert.equal(declaredKind('checkout.ecform.yml'), 'form');
  assert.equal(declaredKind('slack.ecconnector.yaml'), 'connector');
  assert.equal(declaredKind('pricing.ecrule.yaml'), 'rule');
  assert.equal(declaredKind('order.yaml'), undefined);
  for (const name of ['charge.ectask.yaml', 'checkout.ecform.yaml', 'slack.ecconnector.yaml']) assert.ok(!isWorkflowFile(name), name);
  assert.equal(preferredName('charge', 'task'), 'charge.ectask.yaml');
});

test('task commands are offered for .ectask.yaml and the older .ectask', () => {
  for (const menu of ['explorer/context', 'editor/context']) {
    for (const entry of manifest.contributes.menus[menu].filter(m => /Task(Module|Service|Dependency)$/.test(m.command))) {
      const regex = filenameRegex(entry.when);
      for (const name of ['charge.ectask.yaml', 'charge.ectask.yml', 'charge.ectask']) assert.ok(regex.test(name), name);
      for (const name of ['charge.yaml', 'order.ec.yaml']) assert.ok(!regex.test(name), name);
    }
  }
});

test('the form editor and the schemas follow the .yaml suffixes too', () => {
  const form = manifest.contributes.customEditors.find(e => e.viewType === 'eventconductor.formEditor');
  const patterns = form.selector.map(s => s.filenamePattern);
  for (const p of ['*.ecform', '*.ecform.yaml', '*.ecform.yml']) assert.ok(patterns.includes(p), p);
  const matches = manifest.contributes.yamlValidation.flatMap(v => [].concat(v.fileMatch));
  for (const p of ['*.ectask.yaml', '*.ecform.yaml', '*.ecrule.yaml']) assert.ok(matches.includes(p), p);
});
