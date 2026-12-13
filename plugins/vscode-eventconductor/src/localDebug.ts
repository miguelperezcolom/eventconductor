import * as vscode from "vscode";
import { ChildProcess } from "child_process";
import * as fs from "fs";
import * as path from "path";
import {
  cachedRunner, httpsDownloader, LocalRunConfiguration, resolveJava, resolveRunnerJar, runnerCommand, runnerVersion, startRunner,
} from "./localRun";
import { DebugTracker, definitionIdOf, graphDebugState, nodeBreakpoints, stepBlocks, toggleNodeBreakpoint } from "./nodeBreakpoints";

/**
 * Run / Debug a workflow locally, like a Java `main`: the `eventconductor` debugger type starts the
 * workflow-runner (`java -jar eventconductor-runner-<v>.jar <file> … --debug 0`) and talks DAP to it — the runner
 * is the debug adapter (modules/workflow-runner/DEBUG-PROTOCOL.md). Run Without Debugging is the same launch with
 * `noDebug`. The runner's console comes into the Debug Console as `output` events, and an answer it waits for is
 * typed there (a REPL evaluate is the answer).
 *
 * The graph editor shows node breakpoints (function breakpoints named with the step id, plus the YAML line
 * breakpoints inside a step) and lights the step a session is stopped at.
 */
export const DEBUG_TYPE = "eventconductor";
const WORKFLOW = /\.(ec|workflow\.ya?ml|ec\.ya?ml)$/i;

interface SessionState { tracker: DebugTracker; process?: ChildProcess; }

/** A graph editor the debugger keeps up to date. */
export interface DebugGraph {
  /** A message from the webview; true when it was the debugger's. */
  message(msg: any): Promise<boolean>;
  dispose(): void;
}

export function registerLocalDebug(context: vscode.ExtensionContext, activeUri: () => vscode.Uri | undefined):
  { attachGraph(document: vscode.TextDocument, webview: vscode.Webview): DebugGraph } {
  const output = vscode.window.createOutputChannel("EventConductor Runner");
  const sessions = new Map<string, SessionState>();
  const graphs = new Set<{ document: vscode.TextDocument; push: () => void }>();
  const refreshGraphs = () => { for (const graph of graphs) graph.push(); };

  const descriptorFactory: vscode.DebugAdapterDescriptorFactory = {
    async createDebugAdapterDescriptor(session) {
      const configuration = session.configuration as vscode.DebugConfiguration & LocalRunConfiguration;
      try {
        const jar = await runnerJar(context);
        const settings = vscode.workspace.getConfiguration("eventconductor");
        const java = resolveJava({ configured: configuration.java, setting: settings.get<string>("localRunner.java"), javaHome: process.env.JAVA_HOME });
        const { command, args } = runnerCommand(configuration, java, jar);
        const cwd = configuration.cwd || session.workspaceFolder?.uri.fsPath || path.dirname(configuration.program);
        output.appendLine(`> ${[command, ...args].map(quote).join(" ")}`);
        const { process: child, port } = await startRunner(command, args, cwd, output);
        const state = sessions.get(session.id) ?? { tracker: new DebugTracker() };
        state.process = child;
        sessions.set(session.id, state);
        return new vscode.DebugAdapterServer(port, "127.0.0.1");
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        void vscode.window.showErrorMessage(message, "Show Runner Output", "Open Settings").then(choice => {
          if (choice === "Show Runner Output") output.show(true);
          if (choice === "Open Settings") void vscode.commands.executeCommand("workbench.action.openSettings", "eventconductor.localRunner");
        });
        throw new Error(message);
      }
    },
  };

  context.subscriptions.push(
    output,
    vscode.debug.registerDebugConfigurationProvider(DEBUG_TYPE, new LocalRunConfigurationProvider(activeUri)),
    vscode.debug.registerDebugConfigurationProvider(DEBUG_TYPE, {
      provideDebugConfigurations: () => [initialConfiguration()],
    }, vscode.DebugConfigurationProviderTriggerKind.Dynamic),
    vscode.debug.registerDebugAdapterDescriptorFactory(DEBUG_TYPE, descriptorFactory),
    vscode.debug.registerDebugAdapterTrackerFactory(DEBUG_TYPE, {
      createDebugAdapterTracker(session) {
        const state = sessions.get(session.id) ?? { tracker: new DebugTracker() };
        sessions.set(session.id, state);
        return {
          onWillReceiveMessage: message => { if (state.tracker.fromClient(message)) refreshGraphs(); },
          onDidSendMessage: message => { if (state.tracker.fromAdapter(message)) refreshGraphs(); },
        };
      },
    }),
    vscode.debug.onDidTerminateDebugSession(session => {
      const state = sessions.get(session.id);
      sessions.delete(session.id);
      if (state?.process) stopProcess(state.process);
      if (state) refreshGraphs();
    }),
    vscode.debug.onDidChangeBreakpoints(() => refreshGraphs()),
    vscode.commands.registerCommand("eventconductor.runLocally", (uri?: vscode.Uri) => startLocal(uri ?? activeUri(), true)),
    vscode.commands.registerCommand("eventconductor.debugLocally", (uri?: vscode.Uri) => startLocal(uri ?? activeUri(), false)),
    vscode.commands.registerCommand("eventconductor.answerRunningWorkflow", () => answerRunningWorkflow()),
    vscode.commands.registerCommand("eventconductor.configureLocalRunner", () =>
      vscode.commands.executeCommand("workbench.action.openSettings", "eventconductor.localRunner")),
    vscode.languages.registerCodeLensProvider([{ language: "yaml" }, { language: "json" }], {
      provideCodeLenses(document) {
        if (!vscode.workspace.isTrusted || !WORKFLOW.test(document.uri.path) || /\.samples\.ya?ml$/i.test(document.uri.path)) return [];
        const top = new vscode.Range(0, 0, 0, 0);
        return [
          new vscode.CodeLens(top, { title: "▷ Run locally", tooltip: "Run this workflow on this machine with the EventConductor runner, like a main",
            command: "eventconductor.runLocally", arguments: [document.uri] }),
          new vscode.CodeLens(top, { title: "Debug locally", tooltip: "Debug this workflow on this machine: breakpoints on steps, step through, variables",
            command: "eventconductor.debugLocally", arguments: [document.uri] }),
        ];
      },
    }),
  );

  return {
    attachGraph(document, webview) {
      const blocksOf = () => stepBlocks(document.getText());
      const graph = {
        document,
        push: () => {
          const blocks = blocksOf();
          const { functions, lines } = ideBreakpoints(document.uri);
          const definitionId = definitionIdOf(document.getText(), document.uri.fsPath);
          let state = graphDebugState(undefined, definitionId, document.uri.fsPath, blocks);
          // The session in front first, then the others, newest first: the first one that has something to show.
          const active = vscode.debug.activeDebugSession;
          const ordered = [...sessions.entries()].reverse().sort(([a], [b]) => Number(b === active?.id) - Number(a === active?.id));
          for (const [, session] of ordered) {
            const candidate = graphDebugState(session.tracker.view, definitionId, document.uri.fsPath, blocks);
            if (candidate.stoppedStepId || candidate.overlay) { state = candidate; break; }
          }
          void webview.postMessage({
            type: "debugState",
            breakpoints: nodeBreakpoints(blocks, functions.map(b => ({ name: b.functionName, enabled: b.enabled })),
              lines.map(b => ({ line: b.location.range.start.line, enabled: b.enabled }))),
            stoppedStepId: state.stoppedStepId,
            overlay: state.overlay ? JSON.stringify(state.overlay) : "",
          });
        },
      };
      graphs.add(graph);
      const changes = vscode.workspace.onDidChangeTextDocument(e => { if (e.document === document) graph.push(); });
      return {
        async message(msg) {
          if (msg?.type === "ready") { graph.push(); return false; }
          if (msg?.type === "toggleBreakpoint" && typeof msg.stepId === "string") {
            const blocks = blocksOf();
            const { functions, lines } = ideBreakpoints(document.uri);
            const toggle = toggleNodeBreakpoint(msg.stepId, blocks,
              functions.map(b => ({ name: b.functionName, enabled: b.enabled })),
              lines.map(b => ({ line: b.location.range.start.line, enabled: b.enabled })));
            const remove = [...toggle.removeFunctions.map(i => functions[i]), ...toggle.removeLines.map(i => lines[i])];
            if (remove.length) vscode.debug.removeBreakpoints(remove);
            if (toggle.addFunction) vscode.debug.addBreakpoints([new vscode.FunctionBreakpoint(toggle.addFunction)]);
            return true;
          }
          if (msg?.type === "runLocal") {
            await startLocal(document.uri, !msg.debug);
            return true;
          }
          return false;
        },
        dispose() { graphs.delete(graph); changes.dispose(); },
      };
    },
  };
}

/** Function breakpoints (any file: a step id names the node) and this file's line breakpoints. */
function ideBreakpoints(uri: vscode.Uri) {
  const functions: vscode.FunctionBreakpoint[] = [];
  const lines: vscode.SourceBreakpoint[] = [];
  for (const breakpoint of vscode.debug.breakpoints) {
    if (breakpoint instanceof vscode.FunctionBreakpoint) functions.push(breakpoint);
    else if (breakpoint instanceof vscode.SourceBreakpoint && breakpoint.location.uri.toString() === uri.toString()) lines.push(breakpoint);
  }
  return { functions, lines };
}

function initialConfiguration(): vscode.DebugConfiguration {
  return {
    type: DEBUG_TYPE,
    request: "launch",
    name: "Run workflow (EventConductor)",
    program: "${file}",
    variables: {},
    config: "${workspaceFolder}/eventconductor-dev.properties",
  };
}

/** Fills a launch from what is open (F5 with no launch.json) and checks it before any process starts. */
class LocalRunConfigurationProvider implements vscode.DebugConfigurationProvider {
  constructor(private readonly activeUri: () => vscode.Uri | undefined) {}

  provideDebugConfigurations(): vscode.DebugConfiguration[] {
    return [initialConfiguration()];
  }

  resolveDebugConfiguration(folder: vscode.WorkspaceFolder | undefined, configuration: vscode.DebugConfiguration):
    vscode.DebugConfiguration | undefined {
    if (!vscode.workspace.isTrusted) {
      void vscode.window.showErrorMessage("Trust this workspace before running workflows locally.");
      return undefined;
    }
    if (!configuration.type && !configuration.request && !configuration.name) {
      const uri = this.activeUri();
      if (!uri || !WORKFLOW.test(uri.path)) {
        void vscode.window.showErrorMessage("Open a workflow definition (*.ec.yaml) to run it, or add an EventConductor configuration to launch.json.");
        return undefined;
      }
      configuration = { ...initialConfiguration(), name: `Run ${path.basename(uri.fsPath)}`, program: uri.fsPath };
    }
    configuration.type = DEBUG_TYPE;
    configuration.request = configuration.request || "launch";
    configuration.program = configuration.program || "${file}";
    const base = folder ?? (configuration.program.includes("${") ? undefined
      : vscode.workspace.getWorkspaceFolder(vscode.Uri.file(configuration.program)));
    if (configuration.config === undefined) {
      configuration.config = base ? path.join(base.uri.fsPath, "eventconductor-dev.properties")
        : (configuration.program.includes("${") ? undefined : path.join(path.dirname(configuration.program), "eventconductor-dev.properties"));
    }
    return configuration;
  }

  async resolveDebugConfigurationWithSubstitutedVariables(_folder: vscode.WorkspaceFolder | undefined,
                                                          configuration: vscode.DebugConfiguration): Promise<vscode.DebugConfiguration | undefined> {
    const program = configuration.program as string;
    if (!program || !WORKFLOW.test(program)) {
      void vscode.window.showErrorMessage(`'${program || "(none)"}' is not a workflow definition (*.ec.yaml, *.ec, *.workflow.yaml).`);
      return undefined;
    }
    if (!fs.existsSync(program)) {
      void vscode.window.showErrorMessage(`The workflow definition does not exist: ${program}`);
      return undefined;
    }
    // The runner reads the file: what the graph or the text editor holds unsaved has to be on disk first.
    const open = vscode.workspace.textDocuments.find(d => d.uri.scheme === "file" && path.resolve(d.uri.fsPath) === path.resolve(program));
    if (open?.isDirty && !await open.save()) {
      void vscode.window.showErrorMessage("Save the workflow definition before running it.");
      return undefined;
    }
    if (configuration.variablesFile && !path.isAbsolute(configuration.variablesFile)) configuration.variablesFile = path.resolve(path.dirname(program), configuration.variablesFile);
    return configuration;
  }
}

async function startLocal(uri: vscode.Uri | undefined, noDebug: boolean) {
  if (!vscode.workspace.isTrusted) {
    void vscode.window.showErrorMessage("Trust this workspace before running workflows locally.");
    return;
  }
  if (!uri || uri.scheme !== "file" || !WORKFLOW.test(uri.path)) {
    void vscode.window.showErrorMessage("Open a workflow definition (*.ec.yaml) saved on disk to run it locally.");
    return;
  }
  const folder = vscode.workspace.getWorkspaceFolder(uri);
  const name = path.basename(uri.fsPath);
  await vscode.debug.startDebugging(folder, {
    type: DEBUG_TYPE,
    request: "launch",
    name: `${noDebug ? "Run" : "Debug"} ${name}`,
    program: uri.fsPath,
  }, { noDebug });
}

/**
 * The answer to what a run waits for, from an input box — the same thing as typing it in the Debug Console (an
 * `evaluate` in the `repl` context is the answer while the runner waits).
 */
async function answerRunningWorkflow() {
  const session = vscode.debug.activeDebugSession?.type === DEBUG_TYPE ? vscode.debug.activeDebugSession
    : undefined;
  if (!session) {
    void vscode.window.showErrorMessage("No EventConductor run is active.");
    return;
  }
  const answer = await vscode.window.showInputBox({
    title: "Answer the running workflow",
    prompt: "As at the runner's console: key=value pairs, JSON, :fail CODE, :wait or :abort",
    ignoreFocusOut: true,
  });
  if (answer === undefined) return;
  try {
    const result = await session.customRequest("evaluate", { expression: answer, context: "repl" });
    if (result?.result) void vscode.window.showInformationMessage(String(result.result));
  } catch (error) {
    void vscode.window.showErrorMessage(error instanceof Error ? error.message : String(error));
  }
}

/** The runner jar from the settings, downloading the release's one (with a progress notification) when needed. */
async function runnerJar(context: vscode.ExtensionContext): Promise<string> {
  const settings = vscode.workspace.getConfiguration("eventconductor");
  const override = settings.get<string>("localRunner.jar") ?? "";
  const version = runnerVersion(settings.get<string>("localRunner.version"));
  const cacheRoot = path.join(context.globalStorageUri.fsPath, "runners");
  const request = { override, version, cacheRoot, downloader: httpsDownloader() };
  if (override.trim() || fs.existsSync(cachedRunner(cacheRoot, version))) return resolveRunnerJar(request);
  return vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title: `Downloading the EventConductor ${version} runner…` },
    () => resolveRunnerJar(request));
}

/** The runner ends itself when the client disconnects; a process still there shortly after is killed. */
function stopProcess(child: ChildProcess) {
  if (child.exitCode !== null || child.signalCode !== null) return;
  const timer = setTimeout(() => {
    if (child.exitCode === null && child.signalCode === null) child.kill();
  }, 3000);
  child.once("exit", () => clearTimeout(timer));
}

function quote(arg: string): string {
  return /^[\w@%+=:,./-]+$/.test(arg) ? arg : `'${arg.replace(/'/g, "'\\''")}'`;
}
