const assert = require('node:assert/strict');
const test = require('node:test');
const yaml = require('js-yaml');
const manifest = require('../package.json');
const { isFormFile, drawingName, firstDrawing } = require('../out/formDrawing.js');

const FORMS = ['a.form.yaml', 'a.form.yml', 'A.Form.YAML', 'a.ecform'];
const OTHERS = ['a.ui.yaml', 'a.yaml', 'form.yaml', 'a.ec.yaml'];
// every pattern is `*` and a suffix
const glob = (pattern) => {
  assert.match(pattern, /^\*\.[a-z.]+$/);
  return { test: (name) => name.toLowerCase().endsWith(pattern.slice(1)) };
};

test('the editor, the schema, the menu and the code agree on what a form is called', () => {
  const editor = manifest.contributes.customEditors.find((e) => e.viewType === 'eventconductor.formEditor').selector.map((s) => glob(s.filenamePattern));
  const schema = manifest.contributes.yamlValidation.find((v) => v.url === './schema/form-schema.json').fileMatch.map(glob);
  const when = manifest.contributes.menus['explorer/context'].find((m) => m.command === 'eventconductor.form.draw').when;
  const menu = new RegExp(/\/(.+)\/i$/.exec(when)[1], 'i');
  for (const [names, expected] of [[FORMS, true], [OTHERS, false]]) {
    for (const name of names) {
      assert.equal(isFormFile(name), expected, name);
      assert.equal(editor.some((g) => g.test(name)), expected, `editor ${name}`);
      assert.equal(schema.some((g) => g.test(name)), expected, `schema ${name}`);
      assert.equal(menu.test(name), expected, `menu ${name}`);
    }
  }
});

test('a drawing has the name of its form and starts with every entry of it', () => {
  assert.equal(drawingName('/w/a.form.yaml'), '/w/a.ui.yaml');
  assert.equal(drawingName('/w/a.v2.ecform'), '/w/a.v2.ui.yaml');
  const page = yaml.load(firstDrawing({ fields: [{ id: 'a', label: 'A', dataType: 'bool' }, { id: 'h', element: 'header', text: 'Hi' }] }));
  assert.deepEqual(page.layout.content, [
    { type: 'FormField', id: 'a', label: 'A', dataType: 'bool' },
    { type: 'FormField', id: 'h', label: 'Hi', dataType: 'string' },
  ]);
  assert.deepEqual(yaml.load(firstDrawing(null)).layout.content, []);
});
