// The graph component's own modules, for tests that load its source without a bundler.
const fs = require('node:fs');
const path = require('node:path');
const Module = require('node:module');
const ts = require('typescript');

const frontend = path.resolve(__dirname, '../../../../modules/workflow-engine/frontend/src');

function loadModule(file) {
  const { outputText } = ts.transpileModule(fs.readFileSync(path.join(frontend, file), 'utf8'), {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  });
  // This realm, not a vm context: its arrays and objects must compare deep-equal with the tests' own.
  const filename = path.join(frontend, file);
  const loaded = new Module(filename);
  loaded.filename = filename;
  loaded._compile(outputText, filename);
  return loaded.exports;
}

const dataMapping = loadModule('dataMapping.ts');
const specCatalogue = loadModule('specCatalogue.ts');

/** The component's extra dependencies, or undefined for a name the caller handles. */
module.exports = name => {
  if (name === 'lit/directives/ref.js') return { ref: () => '' };
  if (name === './dataMapping') return dataMapping;
  if (name === './specCatalogue') return specCatalogue;
  return undefined;
};
