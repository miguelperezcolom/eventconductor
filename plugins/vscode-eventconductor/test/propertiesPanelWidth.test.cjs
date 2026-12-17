const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

// The properties panel's width: wider by default than it was (an Input/Output row was cut off at 280px), dragged by
// its left edge, kept within bounds, remembered, and back to the default on a double-click. No browser: `html` keeps
// its interpolated values, so the test reads the handle's handlers and fires them.
const source = path.resolve(__dirname, '../../../modules/workflow-engine/frontend/src/eventconductor-workflow-graph.ts');
const text = fs.readFileSync(source, 'utf8');
const { outputText } = ts.transpileModule(text, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS, experimentalDecorators: true },
});
const template = (strings, ...values) => ({ strings, values });
const stored = new Map();
const window = { addEventListener() {}, removeEventListener() {}, localStorage: { getItem: k => stored.get(k) ?? null, setItem: (k, v) => stored.set(k, String(v)) } };
const exportsObject = {};
vm.runInNewContext(outputText, {
  exports: exportsObject, window,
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
const { clampPropertiesWidth, PROPERTIES_DEFAULT_WIDTH, PROPERTIES_MIN_WIDTH, PROPERTIES_MAX_WIDTH } = exportsObject;
const prototype = exportsObject.MateuWorkflowElk.prototype;

/** A handler of the handle's template, by the attribute it is bound to. */
function handler(tpl, attribute) {
  return tpl.values[tpl.strings.findIndex(part => part.trimEnd().endsWith(`${attribute}="`))];
}

test('the panel is wider by default, and a width is kept within what the workspace can hold', () => {
  assert.equal(PROPERTIES_DEFAULT_WIDTH, 360);
  assert.ok(PROPERTIES_DEFAULT_WIDTH > 280, 'at 280px an Input/Output row cut its name and value off');
  assert.equal(clampPropertiesWidth(100), PROPERTIES_MIN_WIDTH);
  assert.equal(clampPropertiesWidth(5000), PROPERTIES_MAX_WIDTH);
  assert.equal(clampPropertiesWidth(500, 600), 420, 'never more than 70% of the workspace');
  assert.equal(clampPropertiesWidth(500, 200), PROPERTIES_MIN_WIDTH, 'a tiny workspace still gets the minimum');
  assert.equal(clampPropertiesWidth(NaN), PROPERTIES_DEFAULT_WIDTH);
  assert.equal(clampPropertiesWidth(401.6), 402);
});

test('both panels — a step and a connection — carry the width and the handle', () => {
  const panels = text.match(/<div class="properties" style="width: \$\{this\.propertiesWidth\}px">\s*\$\{this\.renderPropertiesResizer\(\)\}/g) ?? [];
  assert.equal(panels.length, 2);
  assert.ok(!/class="properties">/.test(text), 'no panel left at a fixed width');
});

test('dragging the left edge resizes the panel, remembers the width, and a double-click goes back to the default', () => {
  const component = { propertiesWidth: PROPERTIES_DEFAULT_WIDTH, renderRoot: { querySelector: () => ({ clientWidth: 1400 }) } };
  const tpl = prototype.renderPropertiesResizer.call(component);
  const listeners = {};
  const classes = new Set();
  const handle = {
    setPointerCapture() {},
    classList: { add: c => classes.add(c), remove: c => classes.delete(c) },
    addEventListener: (type, fn) => { listeners[type] = fn; },
    removeEventListener: type => { delete listeners[type]; },
  };
  handler(tpl, '@pointerdown')({ button: 0, clientX: 1000, pointerId: 1, currentTarget: handle, preventDefault() {} });
  assert.ok(classes.has('dragging'));
  listeners.pointermove({ clientX: 900 });
  assert.equal(component.propertiesWidth, 460, 'dragged 100px to the left: 100px wider');
  assert.equal(stored.get('ec-graph-properties-width'), undefined, 'not stored while dragging');
  listeners.pointerup({ clientX: 850 });
  assert.equal(component.propertiesWidth, 510);
  assert.equal(stored.get('ec-graph-properties-width'), '510', 'remembered when let go');
  assert.equal(listeners.pointermove, undefined, 'and the drag ends');
  assert.ok(!classes.has('dragging'));

  handler(tpl, '@dblclick')();
  assert.equal(component.propertiesWidth, PROPERTIES_DEFAULT_WIDTH);
  assert.equal(stored.get('ec-graph-properties-width'), String(PROPERTIES_DEFAULT_WIDTH));
});
