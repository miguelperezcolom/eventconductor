const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

// The graph component's node breakpoints and debug stop, without a browser: the component is transpiled and its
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
    wf: { name: 'Booking', steps: [{ id: 'start', type: 'START', name: 'Start' }, { id: 'charge', type: 'ACTION', name: 'Charge' }] },
    positions: { start: { x: 0, y: 0 }, charge: { x: 200, y: 0 } }, overlayData: {}, readOnly: false, bodyFrames: [],
    zoomK: 1, panX: 0, panY: 0, breakpoints: null, debugStoppedStepId: '',
    dispatchEvent: e => { events.push(e); return true; },
  });
  return { el, events, toggles: () => events.filter(e => e.type === 'ec-breakpoint-toggle').map(e => e.detail.stepId) };
}

/** Every template in a rendered tree, depth first. */
function* templates(node) {
  if (!node || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const item of node) yield* templates(item); return; }
  if (Array.isArray(node.strings)) {
    yield node;
    for (const value of node.values) yield* templates(value);
  }
}
const find = (rendered, marker) => [...templates(rendered)].find(t => t.strings.join('').includes(marker));
/** The value bound right after the attribute `name="` in a template. */
const bound = (t, name) => t.values[t.strings.findIndex(s => s.endsWith(`${name}="`))];
const nodeClasses = rendered => {
  const node = find(rendered, 'class="node ');
  const i = node.strings.findIndex(s => s.includes('class="node '));
  return node.values.slice(i, i + 12).filter(v => typeof v === 'string').join(' ');
};
const step = (el, id) => el.wf.steps.find(s => s.id === id);
const event = extra => ({ stopPropagation() { this.stopped = true; }, preventDefault() { this.prevented = true; }, ...extra });

test('no host, no breakpoints: no gutter, and F9 does nothing (the console is unaffected)', () => {
  const { el, toggles } = editor();
  assert.equal(find(el.renderNode(step(el, 'charge')), 'bp-gutter'), undefined);
  el.selectedId = 'charge';
  el.onKeyDown(event({ key: 'F9', composedPath: () => [{ tagName: 'DIV' }] }));
  el.toggleBreakpoint('charge');
  assert.deepEqual(toggles(), []);
});

test('a host that sets breakpoints gets a gutter on every node, red where the id is listed', () => {
  const { el } = editor();
  el.breakpoints = ['charge'];
  const on = find(el.renderNode(step(el, 'charge')), 'bp-gutter');
  const off = find(el.renderNode(step(el, 'start')), 'bp-gutter');
  assert.ok(on && off, 'empty or not, an array turns the gutter on');
  assert.ok(on.values.includes('bp-on'));
  assert.ok(!off.values.includes('bp-on'));
  assert.match(nodeClasses(el.renderNode(step(el, 'charge'))), /has-breakpoint/);
});

test('clicking the gutter asks the host to toggle, and neither drags nor selects the node', () => {
  const { el, toggles } = editor();
  el.breakpoints = [];
  const gutter = find(el.renderNode(step(el, 'charge')), 'bp-gutter');
  const press = event();
  bound(gutter, '@mousedown')(press);
  assert.equal(press.stopped, true);
  const click = event();
  bound(gutter, '@click')(click);
  assert.equal(click.stopped, true);
  assert.deepEqual(toggles(), ['charge']);
  assert.deepEqual(el.breakpoints, [], 'the host owns the list: the component only asks');
  assert.equal(el.selectedId ?? null, null);
});

test('F9 toggles the selected node, read-only views included', () => {
  const { el, toggles } = editor();
  el.breakpoints = [];
  el.readOnly = true;
  el.selectedId = 'start';
  const key = event({ key: 'F9', composedPath: () => [{ tagName: 'DIV' }] });
  el.onKeyDown(key);
  assert.equal(key.prevented, true);
  assert.deepEqual(toggles(), ['start']);
  el.onKeyDown(event({ key: 'F9', composedPath: () => [{ tagName: 'INPUT' }] }));
  assert.deepEqual(toggles(), ['start'], 'not while typing in a field');
});

test('the stopped step gets the debug highlight and the execution arrow, apart from the overlay', () => {
  const { el } = editor();
  el.debugStoppedStepId = 'charge';
  const stopped = el.renderNode(step(el, 'charge'));
  assert.match(nodeClasses(stopped), /debug-stopped/);
  assert.ok(find(stopped, 'debug-pointer'));
  const other = el.renderNode(step(el, 'start'));
  assert.doesNotMatch(nodeClasses(other), /debug-stopped/);
  assert.equal(find(other, 'debug-pointer'), undefined);
  // A state overlay dims the steps that have not run; never the one the debugger is stopped at.
  el.overlayData = { start: { state: 'COMPLETED' } };
  assert.doesNotMatch(nodeClasses(el.renderNode(step(el, 'charge'))), /mon-dim/);
});

test('Run / Debug locally fire ec-run-local only for a host that asked for them, never read-only', () => {
  const { el, events } = editor();
  el.requestLocalRun(true);
  assert.equal(events.length, 0);
  el.hostLocalRun = true;
  el.requestLocalRun(true);
  el.requestLocalRun(false);
  assert.deepEqual(events.map(e => [e.type, e.detail.debug]), [['ec-run-local', true], ['ec-run-local', false]]);
  el.readOnly = true;
  el.requestLocalRun(false);
  assert.equal(events.length, 2);
});
