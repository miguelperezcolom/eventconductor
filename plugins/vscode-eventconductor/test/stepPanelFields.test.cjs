const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

// The properties panel's USER_TASK and sensitive-output fields, without a browser: `html` keeps its
// interpolated values, so a test can read what a field shows and fire its change handler.
const source = path.resolve(__dirname, '../../../modules/workflow-engine/frontend/src/eventconductor-workflow-graph.ts');
const { outputText } = ts.transpileModule(fs.readFileSync(source, 'utf8'), {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS, experimentalDecorators: true },
});
const template = (strings, ...values) => ({ strings, values });
const exportsObject = {};
vm.runInNewContext(outputText, {
  exports: exportsObject,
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
const prototype = exportsObject.MateuWorkflowElk.prototype;
const plain = value => JSON.parse(JSON.stringify(value));

/** Every field the renderer produced, by label: the template it wraps. */
function fieldsOf(render) {
  const fields = {};
  const field = (label, body) => { fields[label] = body; return { label }; };
  render(field);
  return fields;
}

/** The value a field's input shows and its change handler, from the template's interpolations. */
function input(body) {
  const at = name => body.strings.findIndex(part => part.trimEnd().endsWith(name));
  const valueAt = at('.value="');
  const changeAt = at('@change="');
  const checkedAt = at('?checked="');
  return {
    value: valueAt >= 0 ? body.values[valueAt] : undefined,
    checked: checkedAt >= 0 ? body.values[checkedAt] : undefined,
    change: (value, checked) => body.values[changeAt]({ target: { value, checked } }),
  };
}

function panel(step) {
  const changes = [];
  const component = { readOnly: false, updateStep: (id, patch) => changes.push([id, plain(patch)]) };
  return { changes, component };
}

test('a USER_TASK shows its assignment, field by field, and its escalation read-only', () => {
  const step = {
    id: 'approve', type: 'USER_TASK', formId: 'approval',
    assignment: { assignee: '${owner}', candidateGroups: ['approvers', 'leads'], candidateUsers: '${reviewers}', priority: 80, dueDate: 'P3D' },
    escalation: [
      { after: 'PT48H', to: { candidateGroups: ['ops'] } },
      { after: 'P2D', action: 'notify' },
      { after: 'P3D', escalateTo: 'manual-review' },
    ],
  };
  const { component } = panel(step);
  const fields = fieldsOf(field => prototype.renderAssignmentFields.call(component, step, false, field));

  assert.deepEqual(Object.keys(fields), ['Assignee', 'Candidate users', 'Candidate groups', 'Task priority', 'Due', 'Follow up', 'Escalation']);
  assert.equal(input(fields['Assignee']).value, '${owner}');
  assert.equal(input(fields['Candidate groups']).value, 'approvers, leads');
  assert.equal(input(fields['Candidate users']).value, '${reviewers}', 'one template giving the list stays as typed');
  assert.equal(input(fields['Task priority']).value, '80');
  assert.equal(input(fields['Due']).value, 'P3D');
  assert.equal(input(fields['Follow up']).value, '');
  assert.equal(input(fields['Escalation']).value, 'PT48H reassign → ops · P2D notify · P3D escalate → manual-review');
});

test('editing the assignment keeps the rest of it, types lists, numbers and templates, and drops it when empty', () => {
  const step = { id: 'approve', type: 'USER_TASK', assignment: { assignee: 'alice', priority: 50 } };
  const { changes, component } = panel(step);
  const fields = fieldsOf(field => prototype.renderAssignmentFields.call(component, step, false, field));

  input(fields['Candidate groups']).change(' approvers , leads ');
  input(fields['Candidate users']).change('${reviewers}');
  input(fields['Task priority']).change('90');
  input(fields['Task priority']).change('${urgency}');
  input(fields['Assignee']).change('  ');
  assert.deepEqual(changes, [
    ['approve', { assignment: { assignee: 'alice', priority: 50, candidateGroups: ['approvers', 'leads'] } }],
    ['approve', { assignment: { assignee: 'alice', priority: 50, candidateUsers: '${reviewers}' } }],
    ['approve', { assignment: { assignee: 'alice', priority: 90 } }],
    ['approve', { assignment: { assignee: 'alice', priority: '${urgency}' } }],
    ['approve', { assignment: { priority: 50 } }],
  ]);

  const bare = { id: 'review', type: 'USER_TASK', assignment: { assignee: 'bob' } };
  const second = panel(bare);
  const bareFields = fieldsOf(field => prototype.renderAssignmentFields.call(second.component, bare, false, field));
  assert.equal(bareFields['Escalation'], undefined, 'no escalation, no field');
  input(bareFields['Assignee']).change('');
  assert.deepEqual(second.changes, [['review', { }]], 'an assignment with nothing left is dropped from the step');
});

test('any step can mark its output variables sensitive in the advanced section', () => {
  const step = { id: 'tokenize', type: 'ACTION', outputVariables: ['pan', 'cvv'], sensitiveOutputs: true };
  const { changes, component } = panel(step);
  const fields = fieldsOf(field => prototype.renderAdvancedFields.call(component, step, false, field));

  assert.equal(input(fields['Output variables']).value, 'pan, cvv');
  assert.equal(input(fields['Sensitive outputs']).checked, true);
  input(fields['Sensitive outputs']).change(undefined, false);
  input(fields['Output variables']).change('pan');
  assert.deepEqual(changes, [['tokenize', { }], ['tokenize', { outputVariables: ['pan'] }]]);

  const child = { id: 'kyc', type: 'PROCESS', outputVariables: ['score'] };
  const childFields = fieldsOf(field => prototype.renderAdvancedFields.call(panel(child).component, child, false, field));
  assert.equal(childFields['Output variables'], undefined, 'a PROCESS shows them with the child workflow');
  assert.equal(input(childFields['Sensitive outputs']).checked, false);

  const join = { id: 'join', type: 'JOIN' };
  const joinFields = fieldsOf(field => prototype.renderAdvancedFields.call(panel(join).component, join, false, field));
  assert.equal(joinFields['Output variables'], undefined, 'a step that writes nothing has none to declare');
  assert.equal(joinFields['Sensitive outputs'], undefined);
});

test('a plain HTTP_CALL edits its method, target, body, output and statuses field by field', () => {
  const step = { id: 'call', type: 'HTTP_CALL', http: { url: 'https://httpbin.org/post', method: 'POST', output: { respuesta: 'body.json' } } };
  const { changes, component } = panel(step);
  component.wf = { steps: [step] };
  component.httpFieldProblems = {};
  component.variablesDatalist = () => null;
  component.variablePicker = () => null;
  const fields = fieldsOf(field => prototype.renderPlainHttpFields.call(component, step, false, field));

  assert.deepEqual(Object.keys(fields), ['Method', 'URL', 'Query', 'Headers', 'Body', 'Output → process variables',
    'Success statuses', 'Error when', 'Credential'], 'a URL call hides connection and path');
  const methodChange = fields['Method'].values[fields['Method'].strings.findIndex(p => p.trimEnd().endsWith('@change="'))];
  methodChange({ target: { value: 'GET' } });
  methodChange({ target: { value: 'PUT' } });
  input(fields['Body']).change('{"saludo": "hola ${businessKey}"}');
  input(fields['Body']).change('{"amount": ${total}}');
  input(fields['Body']).change('{"amount": }');
  input(fields['Success statuses']).change('200, 201');
  input(fields['Error when']).change('body.ok == false');
  input(fields['Credential']).change('httpbin');
  const base = { url: 'https://httpbin.org/post', output: { respuesta: 'body.json' } };
  assert.deepEqual(changes, [
    ['call', { http: base }],
    ['call', { http: { ...base, method: 'PUT' } }],
    ['call', { http: { ...base, method: 'POST', body: { saludo: 'hola ${businessKey}' } } }],
    ['call', { http: { ...base, method: 'POST', body: { amount: '${total}' } } }],
    ['call', { http: { ...base, method: 'POST', successStatus: [200, 201] } }],
    ['call', { http: { ...base, method: 'POST', errorWhen: 'body.ok == false' } }],
    ['call', { http: { ...base, method: 'POST', auth: { credential: 'httpbin' } } }],
  ], 'GET is the default and is not written; a bare ${…} value is quoted; invalid JSON writes nothing');
  assert.match(component.httpFieldProblems.call.body, /Not valid JSON/);

  const fresh = { id: 'new', type: 'HTTP_CALL' };
  const freshFields = fieldsOf(field => prototype.renderPlainHttpFields.call({ ...component, httpFieldProblems: {} }, fresh, false, field));
  assert.deepEqual(Object.keys(freshFields).slice(0, 4), ['Method', 'Connection', 'Path', 'URL'], 'a new call offers both ways');
  assert.equal(freshFields['Body'], undefined, 'a GET has no body field');
});

test('an ACTION maps its input and output: only these reach the worker, only these the process', () => {
  const step = { id: 'charge', type: 'ACTION', topic: 'work', input: { amount: '${booking.total}' }, output: { chargeId: 'id' } };
  const { changes, component } = panel(step);
  component.variablesDatalist = () => null;
  component.variablePicker = () => null;
  const fields = fieldsOf(field => prototype.renderIoMapping.call(component, step, false, field));
  assert.deepEqual(Object.keys(fields), ['Input', 'Output → process variables']);

  const rows = (body) => body.values.find(v => v && v.strings && v.strings.join('').includes('data-io='));
  const inputTable = rows(fields['Input']);
  const outputTable = rows(fields['Output → process variables']);
  assert.ok(inputTable && outputTable, 'both fields render a table');
  // The "new entry" input of each table: a new input defaults to its own variable, a new output to the same name.
  const newEntry = (table) => {
    const row = table.values.find(v => v && v.strings && v.strings.join('').includes('data-io-new='));
    return row.values[row.strings.findIndex(p => p.trimEnd().endsWith('@change="'))];
  };
  newEntry(inputTable)({ target: { value: 'currency' } });
  newEntry(outputTable)({ target: { value: 'total' } });
  assert.deepEqual(changes, [
    ['charge', { input: { amount: '${booking.total}', currency: '${currency}' } }],
    ['charge', { output: { chargeId: 'id', total: 'total' } }],
  ]);
});

test('mapping values: structure when it is JSON, text otherwise; outputs are expressions, not templates', () => {
  const { parseMappingValue, outputExpressionProblem, quoteBareTemplates, MAPPED_STEP_TYPES } =
    require('./support/componentDeps.cjs')('./dataMapping');
  assert.equal(parseMappingValue('EUR'), 'EUR');
  assert.equal(parseMappingValue('${booking.total}'), '${booking.total}');
  assert.deepEqual(parseMappingValue('{"id": ${bookingId}, "n": 2}'), { id: '${bookingId}', n: 2 });
  assert.equal(parseMappingValue('{not json'), '{not json');
  assert.equal(outputExpressionProblem('result.id'), '');
  assert.match(outputExpressionProblem('${id}'), /not a template: write id/);
  assert.match(outputExpressionProblem(' '), /an expression/);
  assert.equal(quoteBareTemplates('{"a": ${x}, "b": "${y}", "c": ${ {\'k\': 1}.k }}'),
    '{"a": "${x}", "b": "${y}", "c": "${ {\'k\': 1}.k }"}');
  assert.equal(quoteBareTemplates('{"a": "x}"}'), '{"a": "x}"}');
  assert.deepEqual(MAPPED_STEP_TYPES, ['ACTION', 'USER_TASK', 'RULE', 'PROCESS']);
});

test('timeout and retries show on the step types they apply to, and elsewhere only when set, said to do nothing', () => {
  const all = ['START', 'END', 'REPLY', 'CONTINUE_AS_NEW', 'ACTION', 'RULE', 'TRANSFORM', 'USER_TASK', 'LLM_CALL', 'AGENT',
    'CHOICE', 'FORK', 'JOIN', 'TIMER', 'WAIT_FOR_MESSAGE', 'HTTP_CALL', 'SEND_MESSAGE', 'PUBLISH_EVENT', 'PROCESS',
    'DYNAMIC', 'LOCK', 'UNLOCK'];
  const bound = ['ACTION', 'DYNAMIC', 'USER_TASK', 'RULE', 'WAIT_FOR_MESSAGE', 'PROCESS', 'HTTP_CALL', 'LLM_CALL',
    'PUBLISH_EVENT', 'AGENT'];
  for (const type of all) {
    const step = { id: 's', type };
    const fields = fieldsOf(field => prototype.renderTimeoutAndRetries.call(panel(step).component, step, false, field));
    if (bound.includes(type)) {
      assert.deepEqual(Object.keys(fields), ['Timeout (ms)', 'Retries'], `${type} can time out and be retried`);
    } else {
      assert.deepEqual(Object.keys(fields), [], `${type} shows neither`);
    }
  }

  const choice = { id: 'decide', type: 'CHOICE', retries: 2 };
  const { changes, component } = panel(choice);
  const shown = [];
  const result = prototype.renderTimeoutAndRetries.call(component, choice, false, (label, body) => { shown.push([label, body]); return label; });
  assert.deepEqual(shown.map(([label]) => label), ['Timeout (ms)', 'Retries'], 'a value written in the YAML is not hidden');
  assert.ok(JSON.stringify(result.values).includes('have no effect on a '), 'and is said to do nothing');
  input(shown[1][1]).change('0');
  assert.deepEqual(changes, [['decide', { retries: 0 }]], 'so it can be cleared');
  assert.equal(exportsObject.showsTimeoutAndRetries({ type: 'TIMER', timeout: 5000 }), true);
  assert.equal(exportsObject.showsTimeoutAndRetries({ type: 'TIMER' }), false);
});
