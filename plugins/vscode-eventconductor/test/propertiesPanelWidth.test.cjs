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
const { clampPropertiesWidth, PROPERTIES_DEFAULT_WIDTH, PROPERTIES_MIN_WIDTH, PROPERTIES_MAX_WIDTH,
  propertiesPlacement, paletteWidthFor, CANVAS_MIN_WIDTH } = exportsObject;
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

test('both panels — a step and a connection — are placed (docked or over the canvas), carry the handle and can fold', () => {
  const panels = text.match(/\$\{this\.propertiesFolded\("[^"]+"\) \?\? html`<div class="properties \$\{this\.propertiesPlace\(\)\.mode\}" style="width: \$\{this\.propertiesPlace\(\)\.width\}px">\s*\$\{this\.renderPropertiesResizer\(\)\}/g) ?? [];
  assert.equal(panels.length, 2);
  assert.equal((text.match(/\$\{this\.renderPropertiesFold\(\)\}/g) ?? []).length, 2, 'both headers have the fold button');
  assert.ok(!/class="properties">/.test(text), 'no panel left at a fixed width');
});

// The canvas used to be squeezed to nothing: an IntelliJ split of ~570px holds the 252px palette and a 360px panel,
// and after a palette drop (which selects the new step) the panel took the room and the canvas disappeared.
test('a docked panel always leaves the canvas a usable width; a pane too narrow floats the panel over the canvas', () => {
  const wide = propertiesPlacement(1400, 252, 360);  // an object of the component's realm: compared field by field
  assert.equal(wide.mode, 'docked', 'a wide pane: docked');
  assert.equal(wide.width, 360, 'as wide as asked');
  const tight = propertiesPlacement(1000, 252, 720);
  assert.equal(tight.mode, 'docked');
  assert.equal(1000 - 252 - tight.width, CANVAS_MIN_WIDTH, 'narrower than asked, so the canvas keeps its minimum');
  const split = propertiesPlacement(570, paletteWidthFor(570), 360);
  assert.equal(split.mode, 'overlay', 'the IntelliJ split of the bug');
  assert.ok(split.width <= 570 - 252, 'the overlay never covers the palette');
  assert.equal(propertiesPlacement(0, 252, 360).mode, 'docked', 'not measured yet: as before');
  assert.equal(paletteWidthFor(500), 132, 'the palette CSS narrows at 560px');
  assert.equal(paletteWidthFor(900), 252);
});

test('over the canvas the panel starts folded to a tab, unfolds from it, and folds back', () => {
  const component = Object.assign(Object.create(prototype), { workspaceWidth: 570, propertiesWidth: 360, overlayPropertiesOpen: false });
  const tab = prototype.propertiesFolded.call(component, 'Step properties');
  assert.ok(tab, 'folded: a tab instead of the panel, the canvas keeps its whole width');
  assert.ok(tab.strings.join('').includes('class="prop-tab"'));
  handler(tab, '@click')();
  assert.equal(component.overlayPropertiesOpen, true);
  assert.equal(prototype.propertiesFolded.call(component, 'Step properties'), null, 'unfolded: the panel is drawn');
  const fold = prototype.renderPropertiesFold.call(component);
  handler(fold, '@click')();
  assert.equal(component.overlayPropertiesOpen, false);

  const wide = Object.assign(Object.create(prototype), { workspaceWidth: 1400, propertiesWidth: 360, overlayPropertiesOpen: false });
  assert.equal(prototype.propertiesFolded.call(wide, 'Step properties'), null, 'docked: never folded');
  assert.equal(prototype.renderPropertiesFold.call(wide), null, 'and no fold button');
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
