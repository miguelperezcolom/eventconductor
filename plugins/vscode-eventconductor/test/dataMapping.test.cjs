const assert = require('node:assert/strict');
const test = require('node:test');
// The graph editor's data-mapping logic (modules/workflow-engine/frontend/src/dataMapping.ts).
const {
  findOperation, inputRows, insertVariable, knownVariables, latestConnectors, missingRequired, outputRows,
  parseConnectorCatalogue, parseInputValue, parseOperationRef, withInput, withOutput, withSetEntry,
} = require('./support/componentDeps.cjs')('./dataMapping');

const SLACK_FILE = {
    id: "slack", version: 1, title: "Slack", auth: {types: ["bearer"]},
    operations: {
        "chat.postMessage": {
            title: "Post a message", method: "POST", path: "/chat.postMessage",
            input: {channel: {type: "string", required: true}, text: {type: "string", required: true},
                blocks: {type: "array"}, unfurl_links: {type: "boolean", default: false}},
            output: {ts: {type: "string", from: "body.ts"}, channel: {type: "string"}},
        },
    },
};
const SLACK_V2_PROJECTION = {
    id: "slack", version: 2, title: "Slack", authTypes: ["bearer"],
    operations: [{name: "chat.postMessage", title: "Post", input: {channel: {required: true}}, output: {}}],
};

test("the catalogue reads connector files and the engine's projection, dropping what is malformed", () => {
    const catalogue = parseConnectorCatalogue([SLACK_FILE, SLACK_V2_PROJECTION, {nope: 1}, null, "x"]);
    assert.equal(catalogue.length, 2);
    assert.deepEqual(catalogue[0].authTypes, ["bearer"]);
    assert.equal(catalogue[0].operations[0].input.channel.required, true);
    assert.deepEqual(parseConnectorCatalogue({not: "a list"}), []);
    assert.deepEqual(latestConnectors(catalogue).map(c => c.version), [2]);
});

test("an operation is found by ref, at its version or the latest", () => {
    const catalogue = parseConnectorCatalogue([SLACK_FILE, SLACK_V2_PROJECTION]);
    assert.deepEqual(parseOperationRef("slack@1/chat.postMessage"), {connector: "slack", version: 1, operation: "chat.postMessage"});
    assert.equal(parseOperationRef("not a ref"), null);
    assert.equal(findOperation(catalogue, "slack/chat.postMessage").connector.version, 2);
    assert.equal(findOperation(catalogue, "slack@1/chat.postMessage").connector.version, 1);
    assert.equal(findOperation(catalogue, "slack/nope"), null);
    assert.equal(findOperation(catalogue, undefined), null);
});

test("input rows follow the operation, then flag what it does not declare", () => {
    const op = findOperation(parseConnectorCatalogue([SLACK_FILE]), "slack/chat.postMessage").operation;
    const rows = inputRows(op, {channel: "#frontdesk", blocks: [{type: "section"}], typo: "x"});
    assert.deepEqual(rows.map(r => [r.name, r.value, r.declared]), [
        ["channel", "#frontdesk", true], ["text", "", true], ["blocks", '[{"type":"section"}]', true],
        ["unfurl_links", "", true], ["typo", "x", false]]);
    assert.deepEqual(missingRequired(op, {channel: "#x"}), ["text"]);
    assert.deepEqual(inputRows(null, {a: 1}).map(r => r.declared), [true]);
});

test("typed values: JSON for non-strings unless it is a template; empty removes", () => {
    assert.equal(parseInputValue("true", "boolean"), true);
    assert.deepEqual(parseInputValue('["a"]', "array"), ["a"]);
    assert.equal(parseInputValue("${flag}", "boolean"), "${flag}");
    assert.equal(parseInputValue("42", "string"), "42");
    assert.equal(parseInputValue("   ", "string"), undefined);
    assert.deepEqual(withInput({a: "1"}, "b", "${x}"), {a: "1", b: "${x}"});
    assert.equal(withInput({a: "1"}, "a", ""), undefined);
});

test("outputs map process variable to output; empty means its own name", () => {
    const op = findOperation(parseConnectorCatalogue([SLACK_FILE]), "slack/chat.postMessage").operation;
    assert.deepEqual(outputRows(op, {slackTs: "ts"}).map(r => [r.name, r.variable]), [["ts", "slackTs"], ["channel", ""]]);
    assert.deepEqual(withOutput({slackTs: "ts"}, "ts", "postTs"), {postTs: "ts"});
    assert.deepEqual(withOutput({slackTs: "ts"}, "channel", "postedTo"), {slackTs: "ts", postedTo: "channel"});
    assert.equal(withOutput({slackTs: "ts"}, "ts", " "), undefined);
    // An imported step stores the expansion: the output's `from`.
    const imported = parseConnectorCatalogue([{id: "s", operations: {p: {output: {ts: {from: "body.ts"}}}}}])[0].operations[0];
    assert.deepEqual(outputRows(imported, {announcementTs: "body.ts"}).map(r => r.variable), ["announcementTs"]);
    assert.deepEqual(withOutput({announcementTs: "body.ts", other: "x"}, "ts", "postTs", "body.ts"), {other: "x", postTs: "ts"});
});

test("known variables come from what steps write and what templates read, functions left out", () => {
    const vars = knownVariables({
        triggers: [{variables: {bookingId: "${data.id}"}}],
        steps: [
            {id: "t", set: {total: "${sum(items, 'price')}", names: "${map(guests, g -> g.name)}"}},
            {id: "h", http: {operation: "slack/chat.postMessage", output: {slackTs: "ts"}}, input: {text: "${guestName} ${ total }"}},
            {id: "a", agent: {outputVariable: "assessment"}},
            {id: "p", outputVariables: ["invoiceId"], forEach: {as: "room"}},
        ],
    });
    assert.deepEqual(vars, ["assessment", "data", "guestName", "guests", "invoiceId", "items", "names", "room", "slackTs", "total"]);
    assert.deepEqual(knownVariables(null), []);
});

test("variables are inserted at the caret and TRANSFORM entries keep their order", () => {
    assert.equal(insertVariable("Hi !", "name", 3), "Hi ${name}!");
    assert.equal(insertVariable("Hi", "name"), "Hi${name}");
    const set = {a: "1", b: "2", c: "3"};
    assert.deepEqual(Object.keys(withSetEntry(set, "b", "bb", "x")), ["a", "bb", "c"]);
    assert.deepEqual(withSetEntry(set, null, "d", "${a}").d, "${a}");
    assert.deepEqual(Object.keys(withSetEntry(set, "b", "", "")), ["a", "c"]);
    assert.equal(withSetEntry({a: 1}, "a", "", ""), undefined);
});

test("a plain HTTP call's body: JSON becomes the structured body, text the body template, empty neither", () => {
  const { httpBodyText, parseHttpBody, parseStatuses } = require('./support/componentDeps.cjs')('./dataMapping');
  assert.equal(httpBodyText({body: {guest: "${name}"}}), '{\n  "guest": "${name}"\n}');
  assert.equal(httpBodyText({bodyTemplate: "id=${id}"}), "id=${id}");
  assert.equal(httpBodyText({}), "");
  assert.deepEqual(parseHttpBody(' {"saludo": "hola ${businessKey}"} '), {body: {saludo: "hola ${businessKey}"}, bodyTemplate: undefined});
  assert.deepEqual(parseHttpBody("[1, 2]"), {body: [1, 2], bodyTemplate: undefined});
  assert.deepEqual(parseHttpBody("id=${id}"), {body: undefined, bodyTemplate: "id=${id}"});
  assert.deepEqual(parseHttpBody("  "), {body: undefined, bodyTemplate: undefined});
  assert.deepEqual(parseHttpBody('{"amount": ${total}}'), {body: {amount: "${total}"}, bodyTemplate: undefined},
    "a bare ${…} value is quoted: it keeps its type when rendered, quoted or not");
  assert.ok("error" in parseHttpBody('{"amount": }'), "anything else must still be JSON");
  assert.deepEqual(parseStatuses("200, 201"), {statuses: [200, 201]});
  assert.deepEqual(parseStatuses(" "), {statuses: undefined});
  assert.ok("error" in parseStatuses("2xx"));
  assert.ok("error" in parseStatuses("99"));
});
