const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

// The palette's relations and their link mode, without a browser: the component is transpiled and
// driven with plain mouse-event stand-ins, the way its pointer handlers see them.
const source = path.resolve(__dirname, '../../../modules/workflow-engine/frontend/src/eventconductor-workflow-graph.ts');
const { outputText } = ts.transpileModule(fs.readFileSync(source, 'utf8'), {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS, experimentalDecorators: true },
});
const template = (strings, ...values) => ({ strings, values });
const listeners = {};
const window = {
  addEventListener: (type, fn) => { (listeners[type] ??= new Set()).add(fn); },
  removeEventListener: (type, fn) => { listeners[type]?.delete(fn); },
};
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
const plain = value => JSON.parse(JSON.stringify(value));
/** The ids a step's sequence links come from, whichever spelling the definition uses. */
const preconditions = step => [
  ...(step.preconditions ?? []).map(l => l.stepId),
  ...(step.preconditionStepIds ?? []),
  ...(step.preconditionStepId ? [step.preconditionStepId] : []),
];

// Nodes on a row, 100px apart, each a 60×40 box centred on its position.
const definition = () => ({
  name: 'Booking',
  steps: [
    { id: 'start', type: 'START' },
    { id: 'reserve', type: 'ACTION', preconditionStepId: 'start' },
    { id: 'release', type: 'ACTION' },
    { id: 'choice', type: 'CHOICE', preconditionStepId: 'reserve' },
    { id: 'end', type: 'END', preconditionStepId: 'choice' },
  ],
});
const xOf = { start: 0, reserve: 100, release: 200, choice: 300, end: 400 };

function editor(def = definition()) {
  const emitted = [];
  const el = new Graph();
  const svgEl = { getBoundingClientRect: () => ({ left: 0, top: 0 }) };
  const root = { focused: false, focus() { this.focused = true; } };
  Object.assign(el, {
    wf: plain(def), positions: {}, elkPositioned: new Set(), readOnly: false, bodyFrames: [],
    zoomK: 1, panX: 0, panY: 0,
    renderRoot: { querySelector: () => root },
    boxForId: id => (id in xOf ? { x: xOf[id], y: 0, w: 60, h: 40 } : null),
    runElkLayout: async () => {},
    dispatchEvent: e => { if (e.type === 'value-changed') emitted.push(JSON.parse(e.detail.value)); return true; },
  });
  const ev = (id, extra = {}) => ({
    button: 0, shiftKey: false, altKey: false, ctrlKey: false, metaKey: false,
    clientX: id in xOf ? xOf[id] : 1000, clientY: id in xOf ? 0 : 1000,
    currentTarget: { closest: () => svgEl },
    preventDefault() {}, stopPropagation() { this.stopped = true; },
    composedPath: () => [{ tagName: 'DIV' }],
    ...extra,
  });
  const fire = (type, e) => { for (const fn of [...(listeners[type] ?? [])]) fn(e); };
  return {
    el, emitted, root, last: () => emitted[emitted.length - 1], ev,
    pick: kind => el.togglePaletteLink(ev(null), kind),
    press: id => { const e = ev(id); el.onNodeMouseDown(e, id); return e; },
    move: id => fire('mousemove', ev(id)),
    release: id => fire('mouseup', ev(id)),
    click: id => el.onNodeClick(ev(id), id),
  };
}

test.afterEach(() => { for (const set of Object.values(listeners)) set.clear(); });

test('picking a relation enters its link mode and hands the editor focus; picking it again leaves', () => {
  const { el, pick, root } = editor();
  pick('compensation');
  assert.equal(el.paletteLink, 'compensation');
  assert.equal(root.focused, true, 'Escape has to reach the editor');
  pick('compensation');
  assert.equal(el.paletteLink, null);
  pick('precondition');
  pick('timeout');
  assert.equal(el.paletteLink, 'timeout', 'another relation switches the mode');
});

test('sequence: click the source, then click the target — the same precondition a shift-drag makes', () => {
  const { el, pick, press, move, release, click, last } = editor();
  pick('precondition');
  press('reserve'); release('reserve'); click('reserve');
  assert.equal(el.linkingFrom, 'reserve', 'the line stays on the cursor after the click on the source');
  assert.equal(el.selectedId ?? null, null, 'the click that picks the source does not select it');
  move('release'); press('release'); release('release'); click('release');
  assert.deepEqual(preconditions(last().steps.find(s => s.id === 'release')), ['reserve']);
  assert.equal(el.paletteLink, null, 'one relation per pick');
  assert.equal(el.linkingFrom, null);
  assert.equal(el.selectedId ?? null, null, 'nor does the click on the target');
});

test('dragging from the source to the target works too, and the rules are the modifier drags\' own', () => {
  const { el, pick, press, move, release, emitted } = editor();
  pick('precondition');
  press('reserve'); move('start'); release('start');
  assert.equal(emitted.length, 0, 'reserve → start would close a cycle: rejected as with shift+drag');
  assert.equal(el.paletteLink, null);
});

test('compensation and on-timeout start only from task steps; other steps are refused, the mode stays', () => {
  const { el, pick, press, move, release, last } = editor();
  pick('compensation');
  const e = press('choice');
  assert.equal(e.stopped, true, 'the press does not reach the canvas (which would leave the mode)');
  assert.equal(el.linkingFrom, null, 'a CHOICE cannot start a compensation');
  assert.equal(el.paletteLink, 'compensation');
  assert.match(el.linkHint(), /^Compensation: click the source step \(a task step\)/);
  el.hoverId = 'choice';
  assert.match(el.linkHint(), /A CHOICE step cannot start a compensation link/);
  press('reserve'); move('release'); release('release');
  const reserve = last().steps.find(s => s.id === 'reserve');
  assert.equal(reserve.compensable, true);
  assert.equal(reserve.compensationStepId, 'release');

  pick('timeout');
  press('reserve'); release('reserve'); move('end'); press('end'); release('end');
  const timedOut = last().steps.find(s => s.id === 'reserve');
  assert.equal(timedOut.onTimeoutStepId, 'end');
  assert.equal(timedOut.timeout, 30000, 'a step with no timeout gets the default, as with shift+alt+drag');
});

test('on timeout keeps a step\'s deadline as it is: no default timeout on top of it', () => {
  const def = definition();
  def.steps[1].deadline = { date: '${answerBy}' };
  const { pick, press, move, release, last } = editor(def);
  pick('timeout');
  press('reserve'); move('release'); release('release');
  const reserve = last().steps.find(s => s.id === 'reserve');
  assert.equal(reserve.onTimeoutStepId, 'release');
  assert.equal(reserve.timeout, undefined);
});

test('a loop drawn on a step with none gets a maximum, which the definition requires', () => {
  const { pick, press, move, release, last } = editor();
  pick('loop');
  press('choice'); move('reserve'); release('reserve');
  assert.deepEqual(last().steps.find(s => s.id === 'choice').loopBack, { maxIterations: 3, to: 'reserve' });
});

test('loop back sets what the panel\'s "Loop back to" sets, keeping the rest of the block', () => {
  const def = definition();
  def.steps[3].loopBack = { while: 'retry', maxIterations: 3 };
  const { el, pick, press, move, release, last } = editor(def);
  pick('loop');
  press('end');
  assert.equal(el.linkingFrom, null, 'an END cannot loop back');
  press('choice'); move('reserve'); release('reserve');
  assert.deepEqual(last().steps.find(s => s.id === 'choice').loopBack, { while: 'retry', maxIterations: 3, to: 'reserve' });
});

test('Escape, or a press on the empty canvas, leaves the mode — even with a source already picked', () => {
  const { el, pick, press, release, ev, emitted } = editor();
  pick('precondition');
  press('reserve'); release('reserve');
  el.onKeyDown(ev(null, { key: 'Escape' }));
  assert.equal(el.paletteLink, null);
  assert.equal(el.linkingFrom, null);
  assert.equal(el.linkCursor, null);
  assert.equal(Object.values(listeners).every(s => s.size === 0), true, 'nothing left following the pointer');

  pick('precondition');
  el.onCanvasMouseDown(ev(null));
  assert.equal(el.paletteLink, null);

  pick('precondition');
  press('reserve'); release('reserve');
  release(null);                       // the next click lands on nothing
  assert.equal(el.paletteLink, null);
  assert.equal(emitted.length, 0);
});

test('a read-only graph never enters link mode', () => {
  const { el, pick, press } = editor();
  el.readOnly = true;
  pick('precondition');
  assert.equal(el.paletteLink, null);
  el.paletteLink = 'precondition';
  press('reserve');
  assert.equal(el.linkingFrom, null);
});

test('shift+drag still draws a sequence line without the palette', () => {
  const { el, ev, move, release, last } = editor();
  el.onNodeMouseDown(ev('reserve', { shiftKey: true }), 'reserve');
  move('release'); release('release');
  assert.deepEqual(preconditions(last().steps.find(s => s.id === 'release')), ['reserve']);
});
