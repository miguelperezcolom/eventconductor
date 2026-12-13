const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

// The graph component's "code behind an ACTION" (implementations), without a browser: the component is transpiled and its
// templates read as the {strings, values} pairs the stubbed `html` / `svg` tags return (as paletteLinks.test does).
const source = path.resolve(__dirname, '../../../modules/workflow-engine/frontend/src/eventconductor-workflow-graph.ts');
const { outputText } = ts.transpileModule(fs.readFileSync(source, 'utf8'), {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS, experimentalDecorators: true },
});
const template = (strings, ...values) => ({ strings, values });
const window = { addEventListener() {}, removeEventListener() {}, localStorage: { getItem: () => null } };
const exportsObject = {};
vm.runInNewContext(outputText, {
  exports: exportsObject,
  window,
  CustomEvent: class { constructor(type, options) { this.type = type; Object.assign(this, options); } },
  require: name => {
    if (name === 'lit') return { LitElement: class {}, css: () => '', html: template, svg: template, nothing: null };
    if (name === 'lit/decorators.js') return { customElement: () => value => value, property: () => () => {}, state: () => () => {} };
    if (name === './neutralChrome') return {};
    const shared = require('./support/componentDeps.cjs')(name);
    if (shared) return shared;
    throw new Error(`Unexpected component dependency: ${name}`);
  },
});
const Graph = exportsObject.MateuWorkflowElk;

function editor() {
  const events = [];
  const el = new Graph();
  Object.assign(el, {
    wf: { name: 'Hola', steps: [
      { id: 'start', type: 'START', name: 'Start' },
      { id: 'enviar', type: 'ACTION', name: 'Enviar' },
      { id: 'apuntar', type: 'ACTION', name: 'Apuntar', task: 'apuntar@2' },
      { id: 'borrar', type: 'ACTION', name: 'Borrar' },
    ] },
    positions: { start: { x: 0, y: 0 }, enviar: { x: 200, y: 0 }, apuntar: { x: 400, y: 0 }, borrar: { x: 600, y: 0 } },
    overlayData: {}, readOnly: false, bodyFrames: [], zoomK: 1, panX: 0, panY: 0, breakpoints: null, debugStoppedStepId: '',
    implementations: null, selectedId: null, selectedEdge: null,
    agentCatalogue: [], connectorCatalogue: [], httpFieldProblems: {},
    dispatchEvent: e => { events.push(e); return true; },
  });
  const of = type => events.filter(e => e.type === type).map(e => JSON.parse(JSON.stringify(e.detail)));
  return { el, events, of };
}

function* templates(node) {
  if (!node || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const item of node) yield* templates(item); return; }
  if (Array.isArray(node.strings)) {
    yield node;
    for (const value of node.values) yield* templates(value);
  }
}
const find = (rendered, marker) => [...templates(rendered)].find(t => t.strings.join('').includes(marker));
const findAll = (rendered, marker) => [...templates(rendered)].filter(t => t.strings.join('').includes(marker));
const bound = (t, name) => t.values[t.strings.findIndex(s => s.endsWith(`${name}="`))];
const step = (el, id) => el.wf.steps.find(s => s.id === id);
const event = extra => ({ stopPropagation() { this.stopped = true; }, preventDefault() { this.prevented = true; }, ...extra });
/** A template's text with its values written in place, as lit would render it. */
const texts = t => {
  if (t === null || t === undefined || typeof t === 'function') return '';
  if (Array.isArray(t)) return t.map(texts).join('');
  if (typeof t !== 'object') return String(t);
  if (!Array.isArray(t.strings)) return '';
  return t.strings.map((s, i) => s + (i < t.values.length ? texts(t.values[i]) : '')).join('');
};

const FOUND = {
  enviar: [{ label: 'EnviarSaludo', kind: 'TaskHandler · Tareas.java:14', ref: '/p/EnviarSaludo.java:11' }],
  apuntar: [
    { label: 'Registro.apuntar', kind: 'TaskHandler · Tareas.java:19', ref: '/p/Registro.java:19' },
    { label: 'Tareas.java:44', kind: 'case "apuntar"', ref: '/w/Tareas.java:44', weak: true },
  ],
};

test('no host, no implementations: no badge and no Implementation field (the console is unaffected)', () => {
  const { el, of } = editor();
  assert.equal(find(el.renderNode(step(el, 'enviar')), 'impl-badge'), undefined);
  el.selectedId = 'enviar';
  assert.equal(find(el.renderPanel(), 'impl-list'), undefined);
  el.createImplementation('enviar');
  el.openImplementation('enviar', '/p/x:1');
  assert.deepEqual(of('ec-create-implementation'), []);
  assert.deepEqual(of('ec-open-implementation'), []);
});

test('a host that sets implementations: a solid badge where code was found, a muted one elsewhere, none on non-ACTIONs', () => {
  const { el } = editor();
  el.implementations = FOUND;
  const found = find(el.renderNode(step(el, 'enviar')), 'impl-badge');
  const none = find(el.renderNode(step(el, 'borrar')), 'impl-badge');
  assert.ok(found.values.includes('impl-found'));
  assert.ok(none.values.includes('impl-none'));
  assert.equal(find(el.renderNode(step(el, 'start')), 'impl-badge'), undefined);
});

test('the Implementation field lists each entry with Go to (weak ones muted) and offers Create implementation…', () => {
  const { el, of } = editor();
  el.implementations = FOUND;
  el.selectedId = 'apuntar';
  const panel = el.renderPanel();
  const list = find(panel, 'impl-list');
  assert.ok(list, 'the field is there');
  const rows = findAll(panel, 'class="impl-row ');
  assert.equal(rows.length, 2);
  assert.match(texts(rows[0]), /Registro\.apuntar<\/span>\s*<span class="impl-kind">TaskHandler · Tareas\.java:19/);
  assert.ok(rows[1].values.includes('impl-weak'));
  assert.match(texts(rows[1]), /case "apuntar"/);
  bound(find(rows[1], 'impl-go'), '@click')();
  assert.deepEqual(of('ec-open-implementation'), [{ stepId: 'apuntar', ref: '/w/Tareas.java:44' }]);
  bound(find(panel, 'impl-create'), '@click')();
  const [create] = of('ec-create-implementation');
  assert.equal(create.stepId, 'apuntar');
  assert.equal(create.taskRef, 'apuntar@2');
  assert.equal(JSON.parse(create.stepJson).name, 'Apuntar');
});

test('a step with nothing found says so', () => {
  const { el } = editor();
  el.implementations = {};
  el.selectedId = 'borrar';
  assert.match(texts(find(el.renderPanel(), 'impl-list')), /None found for 'borrar'/);
});

test('events bubble and cross the shadow root', () => {
  const { el, events } = editor();
  el.implementations = FOUND;
  el.openImplementation('enviar', '/p/EnviarSaludo.java:11');
  el.createImplementation('borrar');
  for (const e of events) { assert.equal(e.bubbles, true); assert.equal(e.composed, true); }
});

test('the badge: one implementation opens it, several select the step (the panel lists them), none asks to create', () => {
  const { el, of } = editor();
  el.implementations = FOUND;
  const click = id => {
    const badge = find(el.renderNode(step(el, id)), 'impl-badge');
    const press = event();
    bound(badge, '@mousedown')(press);
    assert.equal(press.stopped, true, 'the badge never starts a drag');
    const e = event();
    bound(badge, '@click')(e);
    assert.equal(e.stopped, true);
  };
  click('enviar');
  assert.deepEqual(of('ec-open-implementation'), [{ stepId: 'enviar', ref: '/p/EnviarSaludo.java:11' }]);
  click('apuntar');
  assert.equal(el.selectedId, 'apuntar');
  assert.equal(of('ec-open-implementation').length, 1);
  click('borrar');
  assert.deepEqual(of('ec-create-implementation').map(d => d.stepId), ['borrar']);
});

test('double-clicking an ACTION with code opens it; without code the gesture does what it did (nothing)', () => {
  const { el, of } = editor();
  el.implementations = FOUND;
  const e = event();
  el.onNodeDblClick(e, 'enviar');
  assert.equal(e.stopped, true);
  assert.deepEqual(of('ec-open-implementation').map(d => d.stepId), ['enviar']);
  el.onNodeDblClick(event(), 'borrar');
  assert.deepEqual(of('ec-create-implementation'), [], 'a double click never creates files');
});

test('read-only views (an execution, a snapshot) have no badge, no field and fire nothing', () => {
  const { el, of } = editor();
  el.implementations = FOUND;
  el.readOnly = true;
  assert.equal(find(el.renderNode(step(el, 'enviar')), 'impl-badge'), undefined);
  el.selectedId = 'enviar';
  assert.equal(find(el.renderPanel(), 'impl-list'), undefined);
  el.openImplementation('enviar', '/p/EnviarSaludo.java:11');
  el.createImplementation('enviar');
  el.onNodeDblClick(event(), 'enviar');
  assert.deepEqual([...of('ec-open-implementation'), ...of('ec-create-implementation')], []);
});
