import * as vscode from "vscode";
import { isKind } from "./fileKinds";
import * as fs from "fs";
import * as path from "path";
import { parse as parseYaml } from "yaml";
import { parseDefinition } from "./yamlEdit";
import { stepBlocks } from "./nodeBreakpoints";
import {
  actionIdLines, actionSteps, buildInfo, classIndex, contractPackage, CreateOptions, defaultClassName, defaultPackage,
  dispatchTarget, findAllImplementations, findImplementations, ImplementationEntry, ImplementationKind, implementationFiles,
  isJavaClassName, isJavaPackage, JAVA_TYPES, moduleRootOf, parseRef, pascal, SourceFile, stepFields,
} from "./implementations";
import { newWorker } from "./newWorker";

/**
 * The editor half of "go to / create the implementation of an ACTION step" (the pure half is implementations.ts):
 * the workspace's Java and Kotlin sources (every folder, every module: a separate worker service counts), the graph
 * editor's `implementations` and its two events, a CodeLens on each ACTION's `id` line, and the create flow.
 */
const SOURCES = "**/*.{java,kt}";
const EXCLUDED = "**/{node_modules,target,build,out,bin,.git,.gradle,.idea,generated,generated-sources}/**";
const WORKFLOW = /\.(ec|workflow\.ya?ml|ec\.ya?ml)$/i;

export interface ImplementationGraph { message(msg: any): Promise<boolean>; dispose(): void; }

export function registerImplementations(context: vscode.ExtensionContext) {
  // The sources, read once and kept up to date by a watcher; null = read them again on the next request.
  let sources: Promise<SourceFile[]> | null = null;
  const changed = new vscode.EventEmitter<void>();
  const invalidate = () => { sources = null; changed.fire(); };
  const watcher = vscode.workspace.createFileSystemWatcher(SOURCES);
  watcher.onDidChange(invalidate); watcher.onDidCreate(invalidate); watcher.onDidDelete(invalidate);

  const readSources = (): Promise<SourceFile[]> => sources ??= (async () => {
    const decoder = new TextDecoder();
    const uris = await vscode.workspace.findFiles(SOURCES, EXCLUDED, 5000);
    const files: SourceFile[] = [];
    for (const uri of uris) {
      try {
        const bytes = await vscode.workspace.fs.readFile(uri);
        if (bytes.byteLength < 1_000_000) files.push({ path: uri.fsPath, text: decoder.decode(bytes) });
      } catch { /* gone meanwhile */ }
    }
    return files;
  })();

  const implementationsOf = async (document: vscode.TextDocument): Promise<Record<string, ImplementationEntry[]>> => {
    let definition: unknown;
    try { definition = parseDefinition(document.getText()); } catch { return {}; }
    return findAllImplementations(await readSources(), actionSteps(definition));
  };

  const openImplementation = async (ref: string) => {
    const { path: file, line } = parseRef(ref);
    const document = await vscode.workspace.openTextDocument(vscode.Uri.file(file));
    const position = new vscode.Position(Math.max(0, line - 1), 0);
    await vscode.window.showTextDocument(document, { selection: new vscode.Range(position, position), viewColumn: vscode.ViewColumn.Active });
  };

  const createImplementation = async (definitionUri: vscode.Uri, stepId: string) => {
    const document = await vscode.workspace.openTextDocument(definitionUri);
    let definition: any;
    try { definition = parseDefinition(document.getText()); } catch (e) {
      void vscode.window.showErrorMessage("Fix the definition first: " + String(e));
      return;
    }
    const action = actionSteps(definition).find(a => a.id === stepId);
    if (!action) { void vscode.window.showErrorMessage(`'${stepId}' is not an ACTION step of this definition.`); return; }
    const target = dispatchTarget(action.id, action.task);
    const all = await readSources();
    const moduleRoot = moduleRootOf(path.dirname(definitionUri.fsPath), p => fs.existsSync(p))
      ?? vscode.workspace.getWorkspaceFolder(definitionUri)?.uri.fsPath ?? path.dirname(definitionUri.fsPath);
    const moduleFiles = all.filter(f => f.path.startsWith(moduleRoot + path.sep));
    const build = ["pom.xml", "build.gradle", "build.gradle.kts"].map(f => path.join(moduleRoot, f)).find(f => fs.existsSync(f));
    const info = buildInfo(build ? fs.readFileSync(build, "utf8") : "");
    const existingContract = await findContract(target.id);

    const contractBase = `${pascal(target.id)}V${target.version ?? existingContract?.version ?? 1}Task`;
    const picked = await vscode.window.showQuickPick<vscode.QuickPickItem & { choice: ImplementationKind | "worker" }>([
      {
        choice: "contract", label: `$(file-code) Task contract + handler implementing ${contractBase}`,
        description: "recommended to share the task between embedded and remote workers",
        detail: (existingContract ? `Uses ${vscode.workspace.asRelativePath(existingContract.uri)}. ` : `Writes tasks/${target.id}.task.yaml. `)
          + (info.wired ? "This module generates the interface (generate-worker-sources is wired)."
            : "Needs the workflow-maven-plugin's generate-worker-sources goal (or the task-module-parent) to generate the interface."),
      },
      {
        choice: "handler", label: "$(symbol-class) TaskHandler + registration",
        description: "worker-api only: runs embedded or in a remote worker unchanged",
        detail: `A handler class and a separate @Configuration registering it as '${target.id}'${target.version ? "@" + target.version : ""}.`,
      },
      {
        choice: "worker", label: "$(server-process) In a new worker service",
        description: "Spring Boot, plain Java, Micronaut or Quarkus, from the worker archetype",
        detail: `A project of its own that asks the engine for this step's tasks over HTTP (worker-remote, topic `
          + (typeof action.step.topic === "string" && action.step.topic ? `'${action.step.topic}'` : "to choose: the step names none") + ").",
      },
    ], { title: `Create the implementation of '${stepId}'`, placeHolder: "How should the step be implemented?" });
    if (!picked) return;

    const packageName = await vscode.window.showInputBox({
      title: "Package", value: defaultPackage(moduleFiles), prompt: `Java package, in ${vscode.workspace.asRelativePath(moduleRoot)}/src/main/java`,
      validateInput: v => isJavaPackage(v.trim()) ? undefined : "Not a Java package name",
    });
    if (packageName === undefined) return;
    const className = await vscode.window.showInputBox({
      title: "Class name", value: defaultClassName(target.id),
      validateInput: v => isJavaClassName(v.trim()) ? undefined : "Not a Java class name",
    });
    if (className === undefined) return;

    if (picked.choice === "worker") {
      const workspaceRoot = vscode.workspace.getWorkspaceFolder(definitionUri)?.uri.fsPath ?? moduleRoot;
      const parent = fs.existsSync(path.join(path.dirname(moduleRoot), "pom.xml")) && path.dirname(moduleRoot).startsWith(workspaceRoot)
        ? path.dirname(moduleRoot) : workspaceRoot;
      const workflowId = typeof definition?.id === "string" ? definition.id : undefined;
      const base = (workflowId ?? target.id).toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "") || "tasks";
      let artifactId = `${base}-worker`;
      for (let n = 2; fs.existsSync(path.join(parent, artifactId)); n++) artifactId = `${base}-worker-${n}`;
      const fields = stepFields(definition, action.step);
      const topic = typeof action.step.topic === "string" && action.step.topic.trim() ? action.step.topic.trim() : undefined;
      await newWorker(context.extensionPath, parent, {
        groupId: info.group && info.group.includes(".") ? info.group : "com.example", artifactId,
        packageName: packageName.trim() || "com.example.worker", framework: "spring-boot", topic: topic ?? artifactId,
        stepId: target.id, stepVersion: target.version ?? existingContract?.version ?? 1, handler: className.trim(),
      }, {
        describe: "the ACTION step {@code " + stepId + "}" + (workflowId ? " of workflow {@code " + workflowId + "}" : ""),
        input: fields.input.map(f => ({ name: f.name, java: JAVA_TYPES[f.type] })),
        output: fields.output.map(f => ({ name: f.name, java: JAVA_TYPES[f.type] })),
        inputFrom: fields.inputFrom, outputFrom: fields.outputFrom, topic,
      });
      invalidate();
      return;
    }

    const options: CreateOptions = {
      kind: picked.choice as ImplementationKind, packageName: packageName.trim(), className: className.trim(), taskId: target.id,
      version: target.version ?? existingContract?.version ?? 1, stepId, workflowId: typeof definition?.id === "string" ? definition.id : undefined,
      stepName: typeof action.step.name === "string" ? action.step.name : undefined, fields: stepFields(definition, action.step),
      group: existingContract?.group ?? info.group ?? (typeof definition?.id === "string" ? definition.id : "tasks"),
      basePackage: info.basePackage,
    };
    const files = implementationFiles(options).filter(f => !(existingContract && isKind(f.path, "task")));
    const existing = files.filter(f => fs.existsSync(path.join(moduleRoot, f.path)));
    if (existing.length) {
      const overwrite = await vscode.window.showWarningMessage(`${existing.map(f => path.basename(f.path)).join(", ")} already exist.`,
        { modal: true }, "Overwrite");
      if (overwrite !== "Overwrite") return;
    }
    for (const file of files) {
      await vscode.workspace.fs.writeFile(vscode.Uri.file(path.join(moduleRoot, file.path)), Buffer.from(file.content, "utf8"));
    }
    const handler = files.find(f => f.path.endsWith(`/${options.className}.java`))!;
    await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(vscode.Uri.file(path.join(moduleRoot, handler.path))));
    invalidate();
    if (picked.choice === "contract" && !info.wired) {
      void vscode.window.showInformationMessage(`${contractBase} is generated at build time into ${contractPackage(options.basePackage, options.group)}: `
        + "add the workflow-maven-plugin's generate-worker-sources goal to this module (or inherit task-module-parent), then build.");
    }
  };

  /** The task contract of the workspace with this id (the highest version), if any. */
  const findContract = async (id: string): Promise<{ uri: vscode.Uri; version: number; group?: string } | undefined> => {
    let best: { uri: vscode.Uri; version: number; group?: string } | undefined;
    for (const uri of await vscode.workspace.findFiles("**/*.{task.yaml,task.yml,ectask}", EXCLUDED, 500)) {
      try {
        const contract = parseYaml(new TextDecoder().decode(await vscode.workspace.fs.readFile(uri)));
        if (contract?.id === id && (!best || Number(contract.version) > best.version))
          best = { uri, version: Number(contract.version) || 1, group: contract.group };
      } catch { /* not a contract */ }
    }
    return best;
  };

  context.subscriptions.push(
    watcher, changed,
    vscode.commands.registerCommand("eventconductor.openImplementation", (ref: string) => openImplementation(ref)),
    vscode.commands.registerCommand("eventconductor.createImplementation", async (uri?: vscode.Uri, stepId?: string) => {
      const target = uri ?? vscode.window.activeTextEditor?.document.uri;
      if (!target) return;
      let id = stepId;
      if (!id) {
        const document = await vscode.workspace.openTextDocument(target);
        let definition: unknown;
        try { definition = parseDefinition(document.getText()); } catch { return; }
        id = await vscode.window.showQuickPick(actionSteps(definition).map(a => a.id), { title: "Create the implementation of an ACTION step" });
      }
      if (id) await createImplementation(target, id);
    }),
    vscode.languages.registerCodeLensProvider([{ language: "yaml" }, { language: "json" }], {
      onDidChangeCodeLenses: changed.event,
      async provideCodeLenses(document) {
        if (!WORKFLOW.test(document.uri.fsPath)) return [];
        let definition: unknown;
        try { definition = parseDefinition(document.getText()); } catch { return []; }
        const actions = actionIdLines(stepBlocks(document.getText()), definition);
        if (!actions.length) return [];
        const files = await readSources();
        const index = classIndex(files);
        return actions.flatMap(action => {
          const range = new vscode.Range(action.idLine, 0, action.idLine, 0);
          const found = findImplementations(files, dispatchTarget(action.id, action.task), index);
          if (!found.length) {
            return [new vscode.CodeLens(range, { title: "Create implementation", tooltip: `No code found for '${action.task || action.id}': write a handler`,
              command: "eventconductor.createImplementation", arguments: [document.uri, action.id] })];
          }
          return found.slice(0, 4).map(entry => new vscode.CodeLens(range, {
            title: `→ ${entry.label}${entry.weak ? ` (${entry.kind})` : ""}`, tooltip: `${entry.label} · ${entry.kind}`,
            command: "eventconductor.openImplementation", arguments: [entry.ref],
          }));
        });
      },
    }),
  );

  return {
    /** Keeps a graph editor's `implementations` up to date and answers its two events. */
    attachGraph(document: vscode.TextDocument, webview: vscode.Webview): ImplementationGraph {
      let disposed = false;
      let timer: ReturnType<typeof setTimeout> | undefined;
      // The webview may only open what it was given: a ref outside the last list is ignored.
      let refs = new Set<string>();
      const push = () => {
        if (timer) clearTimeout(timer);
        timer = setTimeout(async () => {
          const value: Record<string, ImplementationEntry[]> = await implementationsOf(document).catch(() => ({}));
          refs = new Set(Object.values(value).flat().map(entry => entry.ref));
          if (!disposed) void webview.postMessage({ type: "implementations", value });
        }, 150);
      };
      const subscriptions = [
        changed.event(push),
        vscode.workspace.onDidChangeTextDocument(e => { if (e.document.uri.toString() === document.uri.toString()) push(); }),
      ];
      return {
        async message(msg: any) {
          if (msg?.type === "ready") { push(); return false; }
          if (msg?.type === "openImplementation" && typeof msg.ref === "string" && refs.has(msg.ref)) { await openImplementation(msg.ref); return true; }
          if (msg?.type === "createImplementation" && typeof msg.stepId === "string") { await createImplementation(document.uri, msg.stepId); return true; }
          return false;
        },
        dispose() { disposed = true; if (timer) clearTimeout(timer); subscriptions.forEach(s => s.dispose()); },
      };
    },
  };
}
