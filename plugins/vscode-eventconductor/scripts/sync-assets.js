// Copies the shared graph + form-editor bundles and the workflow-definition + form JSON schemas
// into the extension, so it ships self-contained copies. Run automatically by `npm run compile`.
const fs = require("fs");
const path = require("path");

const root = path.resolve(__dirname, "..");
const repo = path.resolve(root, "..", "..");

const assets = [
  {
    from: path.join(repo, "modules/workflow-engine/src/main/resources/META-INF/resources/eventconductor/workflow-graph.js"),
    to: path.join(root, "media/workflow-graph.js"),
  },
  {
    from: path.join(repo, "modules/forms-engine/src/main/resources/META-INF/resources/eventconductor/form-editor.js"),
    to: path.join(root, "media/form-editor.js"),
  },
  {
    from: path.join(repo, "modules/workflow-engine/src/main/resources/workflow-definition-schema.json"),
    to: path.join(root, "schema/ec.schema.json"),
  },
  {
    from: path.join(repo, "modules/workflow-engine/src/main/resources/cron-schema.json"),
    to: path.join(root, "schema/cron.schema.json"),
  },
  {
    from: path.join(repo, "modules/workflow-engine/src/main/resources/events-schema.json"),
    to: path.join(root, "schema/events.schema.json"),
  },
  {
    from: path.join(repo, "modules/rule-engine/src/main/resources/rule-schema.json"),
    to: path.join(root, "schema/rule.schema.json"),
  },
  {
    from: path.join(repo, "modules/forms-engine/src/main/resources/form-schema.json"),
    to: path.join(root, "schema/form-schema.json"),
  },
  {
    from: path.join(repo, "modules/shared/src/main/resources/task-contract-schema.json"),
    to: path.join(root, "schema/task.schema.json"),
  },
];

let ok = true;
for (const { from, to } of assets) {
  if (!fs.existsSync(from)) {
    console.error(`[sync-assets] MISSING source: ${from}`);
    ok = false;
    continue;
  }
  fs.mkdirSync(path.dirname(to), { recursive: true });
  fs.copyFileSync(from, to);
  const kb = (fs.statSync(to).size / 1024).toFixed(0);
  console.log(`[sync-assets] ${path.relative(root, to)} (${kb} kB)`);
}
// The connector pack, for the graph editor's data mapping (operations, inputs, outputs).
const packFrom = path.join(repo, "modules/connectors/src/main/resources/connectors");
const packTo = path.join(root, "connectors");
if (fs.existsSync(packFrom)) {
  fs.rmSync(packTo, { recursive: true, force: true });
  fs.mkdirSync(packTo, { recursive: true });
  const files = fs.readdirSync(packFrom).filter(f => /\.ecconnector(\.ya?ml)?$/.test(f));
  for (const f of files) fs.copyFileSync(path.join(packFrom, f), path.join(packTo, f));
  console.log(`[sync-assets] connectors/ (${files.length} connectors)`);
} else {
  console.error(`[sync-assets] MISSING source: ${packFrom}`);
  ok = false;
}
// The worker archetype's templates and descriptor, for "New EventConductor Worker" (src/workerArchetype.ts renders them).
const archetypeFrom = path.join(repo, "modules/worker-archetype/src/main/resources");
const archetypeTo = path.join(root, "worker-archetype");
if (fs.existsSync(path.join(archetypeFrom, "archetype-resources"))) {
  fs.rmSync(archetypeTo, { recursive: true, force: true });
  fs.cpSync(path.join(archetypeFrom, "archetype-resources"), path.join(archetypeTo, "archetype-resources"), { recursive: true });
  fs.copyFileSync(path.join(archetypeFrom, "META-INF/maven/archetype-metadata.xml"), path.join(archetypeTo, "archetype-metadata.xml"));
  console.log("[sync-assets] worker-archetype/");
} else {
  console.error(`[sync-assets] MISSING source: ${archetypeFrom}/archetype-resources`);
  ok = false;
}
if (!ok) process.exit(1);
