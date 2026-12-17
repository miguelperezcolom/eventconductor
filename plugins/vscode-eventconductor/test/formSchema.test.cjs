const assert = require('node:assert/strict');
const test = require('node:test');
const fs = require('node:fs');
const path = require('node:path');

// The extension ships copies of the engine's form schema and of the visual form editor (scripts/sync-assets.js,
// run by `npm run compile`, which `npm test` runs first). These pin what a .ecform file may use, so a plugins
// release that ships the copies also ships the engine's display elements, rows and answering components.
const root = path.resolve(__dirname, '..');
const schema = JSON.parse(fs.readFileSync(path.join(root, 'schema/form-schema.json'), 'utf8'));
const editor = fs.readFileSync(path.join(root, 'media/form-editor.js'), 'utf8');
const field = schema.$defs.Field.properties;

test('the bundled form schema knows every display element, rows and answering components', () => {
  for (const kind of ['header', 'paragraph', 'markdown', 'quote', 'notice', 'badge', 'card', 'divider', 'image', 'component']) {
    assert.ok(field.element.enum.includes(kind), kind);
  }
  assert.ok(field.row, 'row');
  assert.ok(field.answer, 'answer');
});

test('the bundled form schema is the engine\'s own', () => {
  const engine = path.resolve(root, '..', '..', 'modules/forms-engine/src/main/resources/form-schema.json');
  assert.deepEqual(schema, JSON.parse(fs.readFileSync(engine, 'utf8')));
});

test('the bundled visual editor offers the new elements and the row', () => {
  for (const label of ['"Badge"', '"Card"', 'Answers (its value is submitted', 'Row']) {
    assert.ok(editor.includes(label), label);
  }
});
