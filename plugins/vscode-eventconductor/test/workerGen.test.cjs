const test = require("node:test");
const assert = require("node:assert/strict");
const { actionSteps, contractFromStep, contractYaml, withTaskReference, taskReference, generateWorkerCommand, WORKER_TARGETS } = require("../out/workerGen");

const workflow = [
  "id: book-a-room",
  "steps:",
  "  - id: start",
  "    type: START",
  "  # hold the room",
  "  - id: hold-room",
  "    name: Hold a room",
  "    type: ACTION",
  "    topic: reservas",
  "    input:",
  "      roomType: \"${roomType}\"",
  "      checkIn: \"2027-05-01\"",
  "      guests: 2",
  "      paid: \"${amount > 0}\"",
  "      extras: [\"breakfast\"]",
  "    output:",
  "      bookingReference: reference",
  "      amountDue: \"result.total\"",
  "  - id: done",
  "    type: END",
  "",
].join("\n");

test("finds ACTION steps with the line of their id", () => {
  assert.deepEqual(actionSteps(workflow).map(s => [s.id, s.line]), [["hold-room", 5]]);
  assert.deepEqual(actionSteps("steps: [unclosed"), []);
});

test("drafts the contract as ContractFromStep does", () => {
  const contract = contractFromStep(actionSteps(workflow)[0].step);
  assert.equal(contract.id, "hold-room");
  assert.equal(contract.version, 1);
  assert.equal(contract.topic, "reservas");
  assert.equal(contract.description, "Hold a room");
  assert.deepEqual(contract.input.roomType, { type: "string", required: true });
  assert.deepEqual(contract.input.checkIn, { type: "date", required: true });
  assert.deepEqual(contract.input.guests, { type: "integer", required: true });
  assert.deepEqual(contract.input.paid, { type: "boolean", required: true });
  assert.deepEqual(contract.input.extras, { type: "array", items: { type: "string" }, required: true });
  assert.deepEqual(Object.keys(contract.output), ["reference", "total"]);
  assert.deepEqual(taskReference({ id: "x", task: "charge@3" }), ["charge", 3]);
  const yaml = contractYaml(contract);
  assert.match(yaml, /^id: hold-room\nversion: 1\ngroup: hold-room\ntopic: reservas\ndescription: Hold a room\ninput:\n  roomType:\n    type: string\n    required: true\n/);
  assert.match(yaml, /  extras:\n    type: array\n    required: true\n    items:\n      type: string\n/);
});

test("inserts task: under the step's id and changes nothing else", () => {
  const edited = withTaskReference(workflow, "hold-room", "hold-room@1");
  assert.equal(edited, workflow.replace("  - id: hold-room\n", "  - id: hold-room\n    task: hold-room@1\n"));
  assert.equal(withTaskReference(edited, "hold-room", "hold-room@1"), edited);
  assert.equal(withTaskReference(workflow, "missing", "x@1"), undefined);
  assert.equal(withTaskReference("{\"steps\":[]}", "a", "a@1"), undefined);
  const nested = "steps:\n  - type: ACTION\n    id: charge\n    input: {}\n";
  assert.equal(withTaskReference(nested, "charge", "charge@1"), "steps:\n  - type: ACTION\n    id: charge\n    task: charge@1\n    input: {}\n");
});

test("runs the generate-worker goal with every target id", () => {
  assert.equal(WORKER_TARGETS.length, 9);
  const command = generateWorkerCommand({ pluginVersion: "2.49.0", contract: "/w/a b.ectask.yaml", target: "python", outputDirectory: "/w/out", workflow: "/w/f.ec.yaml" });
  assert.equal(command, "mvn -q io.mateu.workflow:workflow-maven-plugin:2.49.0:generate-worker -Deventconductor.worker.contract='/w/a b.ectask.yaml' -Deventconductor.worker.target=python -Deventconductor.worker.outputDirectory='/w/out' -Deventconductor.worker.workflow='/w/f.ec.yaml'");
});
