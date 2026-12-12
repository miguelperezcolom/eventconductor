const assert = require('node:assert/strict');
const test = require('node:test');
const Module = require('node:module');
// specFiles: which documents a definition refers to, and that a reference never leaves the workflow's folder.
const vscode = {
  Uri: { joinPath: (base, ...parts) => ({ path: [base.path, ...parts].join('/').replace(/\/[^/]+\/\.\.(?=\/|$)/g, '') }) },
  workspace: { fs: {} },
};
const original = Module._load;
Module._load = function (request, ...rest) { return request === 'vscode' ? vscode : original.call(this, request, ...rest); };
const { specReferences, specUri } = require('../out/specFiles');
Module._load = original;

test("relative openapi/asyncapi references anywhere in the definition, URLs left to the engine", () => {
  const refs = specReferences({ steps: [
    { http: { openapi: "specs/a.yaml", operationId: "x" } },
    { event: { asyncapi: "specs/events.yaml" } },
    { http: { openapi: "https://example.com/api.yaml" } },
    { steps: [{ http: { openapi: "specs/a.yaml" } }] },
  ], triggers: [{ asyncapi: "../shared/events.yaml" }] });
  assert.deepEqual(refs.sort(), ["../shared/events.yaml", "specs/a.yaml", "specs/events.yaml"]);
});

test("a reference resolves under the folder and never climbs out of it", () => {
  const base = { path: '/ws/flows' };
  assert.equal(specUri(base, "specs/a.yaml").path, '/ws/flows/specs/a.yaml');
  assert.equal(specUri(base, "specs/../b.yaml").path, '/ws/flows/b.yaml');
  assert.equal(specUri(base, "../b.yaml"), null);
  assert.equal(specUri(base, "/etc/passwd"), null);
  assert.equal(specUri(base, "C:/x.yaml"), null);
});
