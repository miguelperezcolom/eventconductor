import * as vscode from "vscode";
import * as fs from "fs";
import * as path from "path";
import { DEFAULT_RUNNER_VERSION } from "./localRun";
import {
  archetypeDefaults, Framework, FRAMEWORK_LABELS, FRAMEWORKS, isArtifactId, isGroupId, isTopic, isVersion, NewFile,
  StepHandler, stepWorkerFiles, withModule, WorkerOptions, workerFiles,
} from "./workerArchetype";

/**
 * "New EventConductor Worker": a worker service (Spring Boot, plain Java, Micronaut or Quarkus) from the worker
 * archetype's templates bundled in the extension (worker-archetype/, see scripts/sync-assets.js), written into a folder
 * of its own and added to the reactor pom.xml when there is one. From the explorer or the command palette, or from an
 * ACTION step ("Create implementation" → in a new worker service), where it serves that step.
 */

/** The bundled templates (path under archetype-resources/ → text) and the archetype's defaults. */
export function bundledArchetype(extensionPath: string): { templates: Record<string, string>; defaults: Record<string, string> } {
  const root = path.join(extensionPath, "worker-archetype");
  const resources = path.join(root, "archetype-resources");
  if (!fs.existsSync(resources)) throw new Error("The worker archetype is not bundled with the extension (worker-archetype/)");
  const templates: Record<string, string> = {};
  const walk = (dir: string) => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else templates[path.relative(resources, full).split(path.sep).join("/")] = fs.readFileSync(full, "utf8");
    }
  };
  walk(resources);
  return { templates, defaults: archetypeDefaults(fs.readFileSync(path.join(root, "archetype-metadata.xml"), "utf8")) };
}

/** The EventConductor version of a new worker: the archetype's when it is a release, else the extension's runner. */
export function defaultEventConductorVersion(defaults: Record<string, string>): string {
  const v = defaults.eventconductorVersion;
  return v && isVersion(v) && !v.endsWith("-SNAPSHOT") ? v : DEFAULT_RUNNER_VERSION;
}

/** Asks for the worker's names, framework, topic and version, starting from [initial]; undefined if cancelled. */
async function ask(parent: string, initial: WorkerOptions, step: StepHandler | undefined, defaults: Record<string, string>): Promise<WorkerOptions | undefined> {
  const title = step ? `A new worker for '${initial.stepId}'` : "New EventConductor Worker";
  const input = (prompt: string, value: string, validate: (v: string) => string | undefined) =>
    vscode.window.showInputBox({ title, prompt, value, ignoreFocusOut: true, validateInput: v => validate(v.trim()) })
      .then(v => v?.trim());

  const artifactId = await input(`Artifact id: the folder in ${vscode.workspace.asRelativePath(parent)}`, initial.artifactId, v =>
    !isArtifactId(v) ? "Lowercase letters, digits, '.', '-' and '_'"
      : fs.existsSync(path.join(parent, v)) && fs.readdirSync(path.join(parent, v)).length ? `${v} already exists` : undefined);
  if (!artifactId) return undefined;
  const framework = await vscode.window.showQuickPick(FRAMEWORKS.map(f => ({
    label: FRAMEWORK_LABELS[f], framework: f,
    description: f === "spring-boot" ? "worker-remote's autoconfiguration" : f === "java" ? "a main and RemoteWorkers, no Spring" : "RemoteWorkers, no Spring",
  })), { title, placeHolder: "Framework", ignoreFocusOut: true });
  if (!framework) return undefined;
  const groupId = await input("Group id", initial.groupId, v => isGroupId(v) ? undefined : "Not a group id");
  if (!groupId) return undefined;
  const packageName = await input("Package", initial.packageName, v => /^[A-Za-z_]\w*(\.[A-Za-z_]\w*)*$/.test(v) ? undefined : "Not a Java package name");
  if (!packageName) return undefined;
  const topic = await input(step ? `Topic: the step's, which the worker asks the engine for` : "Topic: the topic: of the ACTION steps it serves",
    initial.topic, v => isTopic(v) ? undefined : "Not a topic name");
  if (!topic) return undefined;
  const eventconductorVersion = await input("EventConductor version (worker-remote's). Plain Java, Micronaut and Quarkus need the one with RemoteWorkers.",
    initial.eventconductorVersion ?? defaultEventConductorVersion(defaults), v => isVersion(v) ? undefined : "A version, like 2.51.0");
  if (!eventconductorVersion) return undefined;
  return { ...initial, artifactId, framework: framework.framework as Framework, groupId, packageName, topic, eventconductorVersion };
}

/** The whole flow: ask, write, add to the reactor, open the handler. */
export async function newWorker(extensionPath: string, parent: string, initial: WorkerOptions, step?: StepHandler): Promise<void> {
  let archetype: ReturnType<typeof bundledArchetype>;
  try { archetype = bundledArchetype(extensionPath); } catch (e) { void vscode.window.showErrorMessage(String(e)); return; }
  const options = await ask(parent, initial, step, archetype.defaults);
  if (!options) return;
  let files: NewFile[];
  try {
    files = step ? stepWorkerFiles(options, step, archetype.templates, archetype.defaults) : workerFiles(options, archetype.templates, archetype.defaults);
  } catch (e) {
    void vscode.window.showErrorMessage("Could not generate the worker: " + String(e));
    return;
  }
  const root = path.join(parent, options.artifactId);
  for (const file of files) await vscode.workspace.fs.writeFile(vscode.Uri.file(path.join(root, file.path)), Buffer.from(file.content, "utf8"));
  const pom = path.join(parent, "pom.xml");
  if (fs.existsSync(pom)) {
    const updated = withModule(fs.readFileSync(pom, "utf8"), options.artifactId);
    if (updated) await vscode.workspace.fs.writeFile(vscode.Uri.file(pom), Buffer.from(updated, "utf8"));
  }
  const handler = files.find(f => f.path.endsWith(`/${options.handler ?? "SayHello"}.java`) && f.path.startsWith("src/main/java/"));
  if (handler) await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(vscode.Uri.file(path.join(root, handler.path))));
  const topicNote = step && step.topic !== options.topic ? ` Give the step topic: ${options.topic}, so its tasks come to this worker.` : "";
  void vscode.window.showInformationMessage(`Worker ${options.artifactId} created (${FRAMEWORK_LABELS[options.framework]}): it serves `
    + `${options.stepId ?? "say-hello"}@${options.stepVersion ?? 1} on topic ${options.topic}. Set EVENTCONDUCTOR_URL and `
    + `EVENTCONDUCTOR_WORKER_KEY and run it; see its README.${topicNote}`);
}

export function registerNewWorker(context: vscode.ExtensionContext) {
  context.subscriptions.push(vscode.commands.registerCommand("eventconductor.newWorker", async (uri?: vscode.Uri) => {
    let parent = uri?.fsPath ?? vscode.workspace.workspaceFolders?.[0]?.uri.fsPath;
    if (parent && fs.existsSync(parent) && !fs.statSync(parent).isDirectory()) parent = path.dirname(parent);
    if (!parent) { void vscode.window.showErrorMessage("Open a folder first: the worker is created in it."); return; }
    await newWorker(context.extensionPath, parent, {
      groupId: "com.example", artifactId: "my-worker", packageName: "com.example.worker", framework: "spring-boot", topic: "my-worker",
    });
  }));
}
