const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

// The palette's themed sections and its search box, without a browser: the component is transpiled
// and driven through the handlers its template binds, the way paletteLinks.test.cjs drives the relations.
const repo = path.resolve(__dirname, '../../..');
const source = path.join(repo, 'modules/workflow-engine/frontend/src/eventconductor-workflow-graph.ts');
const { outputText } = ts.transpileModule(fs.readFileSync(source, 'utf8'), {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS, experimentalDecorators: true },
});
const template = (strings, ...values) => ({ strings, values });
const listeners = {};
const storage = new Map();
const window = {
  addEventListener: (type, fn) => { (listeners[type] ??= new Set()).add(fn); },
  removeEventListener: (type, fn) => { listeners[type]?.delete(fn); },
  localStorage: { getItem: k => (storage.has(k) ? storage.get(k) : null), setItem: (k, v) => storage.set(k, String(v)) },
};
const component = {};
vm.runInNewContext(outputText, {
  exports: component,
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
const Graph = component.MateuWorkflowElk;
const plain = value => JSON.parse(JSON.stringify(value));

/** Every literal string and value a lit template renders, flattened: enough to look for a text. */
function texts(t, out = []) {
  if (t == null) return out;
  if (Array.isArray(t)) { t.forEach(v => texts(v, out)); return out; }
  if (typeof t === 'object' && Array.isArray(t.strings)) { out.push(...t.strings); texts(t.values, out); return out; }
  if (typeof t !== 'function') out.push(String(t));
  return out;
}

const xOf = { start: 0, reserve: 100, release: 200, end: 300 };
function editor() {
  const emitted = [];
  const el = new Graph();
  const svgEl = { getBoundingClientRect: () => ({ left: 0, top: 0, right: 2000, bottom: 2000 }) };
  const root = { focused: false, focus() { this.focused = true; } };
  const input = { focused: false, selected: false, focus() { this.focused = true; }, select() { this.selected = true; } };
  Object.assign(el, {
    wf: plain({ name: 'Booking', steps: [
      { id: 'start', type: 'START' },
      { id: 'reserve', type: 'ACTION', preconditionStepId: 'start' },
      { id: 'release', type: 'ACTION' },
      { id: 'end', type: 'END', preconditionStepId: 'reserve' },
    ] }),
    positions: {}, elkPositioned: new Set(), readOnly: false, bodyFrames: [], zoomK: 1, panX: 0, panY: 0,
    renderRoot: { querySelector: sel => (sel.includes('input') ? input : sel.includes('svg') ? svgEl : root) },
    boxForId: id => (id in xOf ? { x: xOf[id], y: 0, w: 60, h: 40 } : null),
    runElkLayout: async () => {},
    dispatchEvent: e => { if (e.type === 'value-changed') emitted.push(JSON.parse(e.detail.value)); return true; },
  });
  const ev = (id, extra = {}) => ({
    button: 0, shiftKey: false, altKey: false, ctrlKey: false, metaKey: false,
    clientX: id in xOf ? xOf[id] : 1000, clientY: id in xOf ? 0 : 1000,
    currentTarget: { closest: () => svgEl },
    preventDefault() { this.prevented = true; }, stopPropagation() { this.stopped = true; },
    composedPath: () => [{ tagName: 'DIV' }],
    ...extra,
  });
  const fire = (type, e) => { for (const fn of [...(listeners[type] ?? [])]) fn(e); };
  return {
    el, emitted, root, input, ev, last: () => emitted[emitted.length - 1],
    type: q => el.onPaletteSearchInput({ target: { value: q } }),
    key: (k, extra) => { const e = ev(null, { key: k, ...extra }); el.onPaletteSearchKeyDown(e); return e; },
    shown: () => plain(el.visiblePaletteSections()),
    items: () => plain(el.visiblePaletteSections()).flatMap(s => s.items.map(i => i.type ?? i.link)),
    press: id => el.onNodeMouseDown(ev(id), id),
    move: id => fire('mousemove', ev(id)),
    release: id => fire('mouseup', ev(id)),
    fire,
  };
}

test.afterEach(() => { for (const set of Object.values(listeners)) set.clear(); storage.clear(); });

test('the sections hold every step type of the engine\'s schema exactly once, then the relations', () => {
  const schema = JSON.parse(fs.readFileSync(path.join(repo, 'modules/workflow-engine/src/main/resources/workflow-definition-schema.json'), 'utf8'));
  const engineTypes = schema.$defs.Step.properties.type.enum;
  const grouped = plain(component.PALETTE_SECTIONS).flatMap(s => s.types);
  assert.equal(new Set(grouped).size, grouped.length, 'no type in two sections');
  assert.deepEqual([...grouped].sort(), [...engineTypes].sort());
  assert.deepEqual([...plain(component.STEP_TYPES)].sort(), [...engineTypes].sort());

  const { shown } = editor();
  const sections = shown();
  assert.deepEqual(sections.map(s => s.label), [
    'Flow', 'Work', 'People & AI', 'Decisions & branches', 'Waiting & time',
    'Integrations & messages', 'Composition', 'Concurrency', 'Relations',
  ]);
  assert.deepEqual(sections.at(-1).items.map(i => i.link), ['precondition', 'compensation', 'timeout', 'loop']);
  assert.equal(sections.every(s => !s.collapsed), true);
});

test('search finds items by label, type id, keyword, Spanish word, in any case and with or without accents', () => {
  const { type, items } = editor();
  const find = q => { type(q); return items(); };
  assert.deepEqual(find('http'), ['HTTP_CALL']);
  assert.deepEqual(find('wait_for'), ['WAIT_FOR_MESSAGE']);
  assert.deepEqual(find('for message'), ['WAIT_FOR_MESSAGE']);
  assert.deepEqual(find('TiMeR'), ['TIMER']);
  assert.deepEqual(find('delay'), ['TIMER']);
  assert.deepEqual(find('approve'), ['USER_TASK']);
  assert.deepEqual(find('parallel'), ['FORK']);
  assert.deepEqual(find('if'), ['CHOICE'], 'a prefix of a word, not any substring: "notify" is not found');
  assert.ok(find('decision').includes('CHOICE'));
  assert.ok(find('rest').includes('HTTP_CALL'));
  assert.ok(find('api').includes('HTTP_CALL'));
  assert.ok(find('email').includes('HTTP_CALL'));
  assert.ok(find('wait').includes('TIMER') && items().includes('WAIT_FOR_MESSAGE'));
  assert.ok(find('esperar').includes('TIMER') && items().includes('WAIT_FOR_MESSAGE'));
  assert.deepEqual(find('decidir'), ['CHOICE']);
  assert.deepEqual(find('Decisión'), ['CHOICE'], 'the accent typed is ignored');
  assert.deepEqual(find('aprobación'), ['USER_TASK']);
  assert.deepEqual(find('APROBAR'), ['USER_TASK']);
  assert.deepEqual(find('persona'), ['USER_TASK']);
  assert.ok(find('llamada').includes('HTTP_CALL') && items().includes('LLM_CALL'));
  assert.deepEqual(find('fin'), ['END']);
  assert.deepEqual(find('inicio'), ['START']);
  assert.deepEqual(find('dinamico'), ['DYNAMIC']);
  assert.deepEqual(find('dinámico'), ['DYNAMIC']);
  assert.deepEqual(find('undo'), ['compensation'], 'relations are searched too');
  assert.deepEqual(find('bucle'), ['loop']);
  assert.equal(find('  ').length, 26, 'blank: everything (22 step types and 4 relations)');
});

test('while filtering, sections without a match are hidden; with none at all, "No matches"', () => {
  const { el, type, shown } = editor();
  type('lock');
  assert.deepEqual(shown().map(s => s.id), ['concurrency']);
  assert.deepEqual(shown()[0].items.map(i => i.type), ['LOCK', 'UNLOCK']);
  assert.equal(texts(el.renderPalette()).some(t => t.includes('No matches')), false);
  type('kafka');
  assert.deepEqual(shown().map(s => s.id), ['integrations']);
  type('zzzz');
  assert.deepEqual(shown(), []);
  assert.equal(texts(el.renderPalette()).some(t => t.includes('No matches')), true);
  type('');
  assert.equal(shown().length, 9);
  assert.equal(texts(el.renderPalette()).some(t => t.includes('No matches')), false);
});

test('a folded section stays folded (and remembered), but opens while a search matches in it', () => {
  const { el, type, shown } = editor();
  el.togglePaletteSection('waiting');
  assert.equal(shown().find(s => s.id === 'waiting').collapsed, true);
  assert.deepEqual(JSON.parse(storage.get('ec-graph-palette-collapsed')), ['waiting']);
  assert.equal(editor().shown().find(s => s.id === 'waiting').collapsed, true, 'a new editor reads it back');
  type('timer');
  assert.deepEqual(shown(), [{ id: 'waiting', label: 'Waiting & time', collapsed: false, items: [{ kind: 'step', type: 'TIMER' }] }]);
  type('');
  el.togglePaletteSection('waiting');
  assert.equal(shown().find(s => s.id === 'waiting').collapsed, false);
  assert.deepEqual(JSON.parse(storage.get('ec-graph-palette-collapsed')), []);
});

test('Escape clears the search; on an empty box it hands focus back to the graph', () => {
  const { el, type, key, root, items } = editor();
  type('timer');
  const e = key('Escape');
  assert.equal(el.paletteQuery, '');
  assert.equal(e.stopped, true, 'not also read by the graph (leave an inline body, unpin, ...)');
  assert.equal(items().length, 26);
  assert.equal(root.focused, false);
  key('Escape');
  assert.equal(root.focused, true);
});

test('Enter picks a relation found first; a step type is still added by dragging it', () => {
  const { el, type, key, emitted, root } = editor();
  type('timer');
  key('Enter');
  assert.equal(el.paletteLink, null);
  assert.equal(emitted.length, 0, 'no step added by a key');
  type('undo');
  key('Enter');
  assert.equal(el.paletteLink, 'compensation');
  assert.equal(root.focused, true, 'so Escape leaves the link mode');
  key('Enter');
  assert.equal(el.paletteLink, 'compensation', 'a second Enter does not toggle it off');
});

test('relations keep working from a filtered palette: Enter or a click, then source and target', () => {
  const { el, type, key, press, move, release, last, ev } = editor();
  type('compensar');
  key('Enter');
  press('reserve'); move('release'); release('release');
  const reserve = last().steps.find(s => s.id === 'reserve');
  assert.equal(reserve.compensationStepId, 'release');
  assert.equal(el.paletteLink, null);

  type('loop');
  el.togglePaletteLink(ev(null), 'loop');
  assert.equal(el.paletteLink, 'loop');
  el.onKeyDown(ev(null, { key: 'Escape' }));
  assert.equal(el.paletteLink, null);
});

test('dragging a step from a filtered palette still adds it where it is dropped', () => {
  const { el, type, ev, fire, last } = editor();
  type('timer');
  el.startPaletteDrag(ev(null), 'TIMER');
  assert.equal(el.palettePlacing, 'TIMER');
  el.toSvgPoint = () => ({ x: 500, y: 500 });
  fire('mousemove', ev(null, { clientX: 500, clientY: 500 }));
  fire('mouseup', ev(null, { clientX: 500, clientY: 500 }));
  assert.equal(last().steps.at(-1).type, 'TIMER');
});

test('"/" in the graph puts the caret in the search box — not while typing in a field, not read-only', () => {
  const { el, input, ev } = editor();
  const e = ev(null, { key: '/' });
  el.onKeyDown(e);
  assert.equal(input.focused, true);
  assert.equal(input.selected, true);
  assert.equal(e.prevented, true);

  const typing = editor();
  typing.el.onKeyDown(typing.ev(null, { key: '/', composedPath: () => [{ tagName: 'INPUT' }] }));
  assert.equal(typing.input.focused, false);

  const ro = editor();
  ro.el.readOnly = true;
  ro.el.onKeyDown(ro.ev(null, { key: '/' }));
  assert.equal(ro.input.focused, false);
});
