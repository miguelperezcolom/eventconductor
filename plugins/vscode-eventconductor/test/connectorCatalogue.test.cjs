const assert = require('node:assert/strict');
const test = require('node:test');
const { readConnectors } = require('../out/connectorCatalogue.js');

test('the workspace connector replaces the pack one with the same id and version; broken files are named', () => {
  const { entries, problems } = readConnectors(
    [{ name: 'slack.ecconnector', text: 'id: slack\nversion: 1\ntitle: Pack Slack\noperations: {}\n' },
     { name: 'jira.ecconnector', text: 'id: jira\noperations: {}\n' }],
    [{ name: 'local/slack.ecconnector', text: 'id: slack\nversion: 1\ntitle: Our Slack\noperations: {}\n' },
     { name: 'local/slack2.ecconnector', text: 'id: slack\nversion: 2\noperations: {}\n' },
     { name: 'broken.ecconnector', text: 'id: [unclosed\n' },
     { name: 'notes.ecconnector', text: '- just a list\n' }]);
  assert.deepEqual(entries.map(e => [e.id, e.version ?? 1, e.title]),
    [['slack', 1, 'Our Slack'], ['jira', 1, undefined], ['slack', 2, undefined]]);
  assert.equal(problems.length, 2);
  assert.match(problems[0], /^broken\.ecconnector: /);
  assert.equal(problems[1], 'notes.ecconnector: not a connector (no id)');
});

test('js-yaml tags that would build objects are refused, not run', () => {
  const { entries, problems } = readConnectors([], [{ name: 'x.ecconnector', text: 'id: !!js/function "() => 1"\n' }]);
  assert.equal(entries.length, 0);
  assert.equal(problems.length, 1);
});
