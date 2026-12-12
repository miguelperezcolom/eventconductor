// The IntelliJ graph editor's execution controller: the same dock (media/execution.js), session and
// cancellation as VS Code's GraphExecutionController, running in the JCEF page instead of an extension
// host. The page never touches the network: every engine call is a named operation the Kotlin host
// carries out (`window.__ecHostCall`), with the URL, method, credentials and the processes it may cancel
// decided there. Bundled into intellij-eventconductor/src/main/resources/webview/ec-execution.js by
// `npm run bundle-intellij`.
import { ChildrenPage, EngineError, GraphView, LogEntry, ProcessView, TestRunRequest, processId } from "./engineClient";
import { ExecutionSession } from "./executionSession";
import { ExecutionCancellation } from "./executionCancellation";
import { parseRunWorkflow, workflowInputTemplate } from "./inputTemplate";
import { executionMarkup } from "./executionMarkup";

// eslint-disable-next-line @typescript-eslint/no-explicit-any
declare const window: any;

/** One request to the host and its eventual reply: `{ ok, value }` or `{ ok: false, message, status }`. */
export type HostCall = (op: string, args?: Record<string, unknown>) => Promise<unknown>;

/** The engine operations the dock needs, carried by the host. */
export class HostEngineClient {
  constructor(private readonly call: HostCall) {}
  async start(request: TestRunRequest): Promise<ProcessView> {
    const result = await this.call("start", { ...request }) as ProcessView;
    if (processId(result?.id) !== request.runId) throw new EngineError("The engine returned another execution identifier.");
    return result;
  }
  async cancel(id: string): Promise<void> { await this.call("cancel", { id: processId(id) }); }
  async graph(id: string): Promise<GraphView> {
    const graph = await this.call("graph", { id: processId(id) }) as GraphView;
    if (graph?.process?.id !== id || !Array.isArray(graph?.definition?.steps) || !Array.isArray(graph?.steps)) {
      throw new EngineError("The engine returned an invalid execution graph.");
    }
    return graph;
  }
  async children(id: string, page: number, stepId?: string): Promise<ChildrenPage> {
    if (!Number.isInteger(page) || page < 0) throw new Error("Invalid child page.");
    const result = await this.call("children", { id: processId(id), page, stepId: stepId ?? null }) as ChildrenPage;
    if (!Array.isArray(result?.content) || !Number.isInteger(result.totalPages)) throw new EngineError("The engine returned an invalid child-process page.");
    return result;
  }
  async logs(id: string): Promise<LogEntry[]> {
    const result = await this.call("logs", { id: processId(id) });
    if (!Array.isArray(result)) throw new EngineError("The engine returned invalid execution logs.");
    return result as LogEntry[];
  }
}

export function parseRunVariables(text: string): Record<string, unknown> {
  let variables: unknown;
  try { variables = JSON.parse(text); } catch { throw new Error("Input variables must be valid JSON."); }
  if (!variables || typeof variables !== "object" || Array.isArray(variables)) throw new Error("Input variables must be a JSON object.");
  return variables as Record<string, unknown>;
}

const uuid = (): string => window.crypto?.randomUUID ? window.crypto.randomUUID()
  : "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, c => {
    const r = Math.random() * 16 | 0; return (c === "x" ? r : (r & 0x3 | 0x8)).toString(16);
  });

/**
 * The controller: what GraphExecutionController does in VS Code, with `post` delivering to the dock
 * (a window message, which is what media/execution.js listens for) and `documentText` reading the
 * file as the graph last wrote it, unsaved edits included.
 */
export class IntellijExecutionController {
  private client?: HostEngineClient;
  private opened = false;
  private session?: ExecutionSession;
  private submitting = false;
  private pending?: TestRunRequest;
  private cancellation?: ExecutionCancellation;
  private stopRequest?: AbortController;
  private stopping = false;
  private visible = true;

  constructor(private readonly call: HostCall, private readonly documentText: () => string,
              private readonly post: (message: unknown) => void) {}

  setVisible(visible: boolean): void { this.visible = visible; if (!this.stopping) this.session?.setVisible(visible); }
  dispose(): void { this.session?.dispose(); this.stopRequest?.abort(); }

  async open(id?: string): Promise<void> {
    try {
      if (this.stopping) throw new Error("Wait for cancellation verification before opening another run.");
      if (id && this.pending) throw new Error("Resolve the pending request before opening another execution.");
      const { endpoint } = await this.call("open") as { endpoint: string };
      if (!this.client || id || !this.session && !this.pending) this.client = new HostEngineClient(this.call);
      this.opened = true;
      this.post({ type: "executionOpen", endpoint });
      if (id) await this.monitor(id);
      else if (this.pending) this.post({ type: "submissionError", id: this.pending.runId, uncertain: true,
        message: "Resolve the pending request before starting another run." });
      else if (!this.submitting) this.resetInputTemplate();
    } catch (error) { this.notify(error); }
  }

  async message(message: any): Promise<void> {
    if (message?.type === "runWorkflow") { await this.open(); return; }
    if (!this.opened) return;
    try { await this.handle(message); }
    catch (error) { this.post({ type: "error", message: this.error(error) }); }
  }

  private async handle(message: any): Promise<void> {
    if (message?.type === "stopRun") { await this.stop(); return; }
    if (this.stopping && message?.type !== "copyId") return;
    if (message?.type === "resetVariables" && !this.submitting && !this.pending) {
      this.resetInputTemplate();
    } else if (message?.type === "loadVariables" && !this.submitting && !this.pending) {
      const text = await this.call("loadVariables") as string | null;
      if (typeof text !== "string") return;
      parseRunVariables(text);
      this.post({ type: "variables", value: text });
    } else if (message?.type === "startRun" && !this.submitting && !this.pending) {
      const variables = parseRunVariables(String(message.variables ?? ""));
      const parsed = parseRunWorkflow(this.documentText());
      this.pending = { runId: uuid(), definition: parsed, variables };
      this.post({ type: "executionSnapshot", id: this.pending.runId, definition: parsed });
      await this.submit();
    } else if (message?.type === "retrySubmission" && this.pending && !this.submitting) {
      await this.submit(); // Same runId and payload: never a second run on a retry.
    } else if (message?.type === "checkSubmission" && this.pending && !this.submitting) {
      const id = this.pending.runId;
      try {
        await this.client!.graph(id);
        this.pending = undefined; await this.monitor(id);
      } catch (error) {
        this.post({ type: "submissionError", id, uncertain: true, message: this.error(error) });
      }
    } else if (message?.type === "navigate" && this.session && typeof message.id === "string") {
      const state = this.session.state;
      const allowed = new Set([state.rootId, state.graph?.parentProcessId, state.graph?.process.continuedAs,
        state.graph?.process.continuedFrom, ...state.history.map(entry => entry.id), ...(state.children?.content.map(child => child.id) ?? [])]);
      if (allowed.has(message.id)) await this.session.navigate(message.id, message.follow === true);
    } else if (message?.type === "selectStep" && this.session) {
      await this.session.selectStep(typeof message.stepId === "string" ? message.stepId : undefined);
    } else if (message?.type === "childrenPage" && this.session) {
      await this.session.page(message.page);
    } else if (message?.type === "follow" && this.session) {
      await this.session.follow();
    } else if (message?.type === "refresh" && this.session) {
      await this.session.refresh();
    } else if (message?.type === "openExecution") {
      if (this.pending) throw new Error("Resolve the pending request before opening another execution.");
      const id = await this.call("askExecutionId") as string | null;
      if (typeof id === "string" && id) await this.open(processId(id));
    } else if (message?.type === "copyId" && this.session) {
      await this.call("copy", { text: this.session.state.currentId });
    }
  }

  private resetInputTemplate(): void {
    const definition = parseRunWorkflow(this.documentText());
    this.post({ type: "variables", value: JSON.stringify(workflowInputTemplate(definition), null, 2) });
  }

  private async submit(): Promise<void> {
    if (!this.pending) return;
    this.submitting = true;
    this.post({ type: "submitting", id: this.pending.runId });
    const request = this.pending;
    try {
      const process = await this.client!.start(request);
      this.pending = undefined; await this.monitor(process.id);
    } catch (error) {
      const uncertain = !(error instanceof EngineError) || !error.status || error.status >= 500;
      this.post({ type: "submissionError", id: request.runId, uncertain, message: this.error(error) });
      if (!uncertain) this.pending = undefined;
    } finally { this.submitting = false; }
  }

  private async monitor(id: string): Promise<void> {
    this.session?.dispose();
    this.cancellation = new ExecutionCancellation(this.client as any, state => this.post({ type: "cancellation", state }));
    this.post({ type: "cancellation", state: this.cancellation.state });
    this.session = new ExecutionSession(this.client as any, id, state => this.post({ type: "execution", state }));
    this.session.setVisible(this.visible);
    await this.session.refresh();
  }

  private async stop(): Promise<void> {
    if (!this.session || !this.cancellation || this.stopping || this.submitting || this.pending) return;
    const session = this.session;
    const state = session.state;
    if (!state.following || !state.graph || state.graph.process.id !== state.currentId) return;
    if (!["PENDING", "RUNNING", "PAUSED"].includes(state.graph.process.status) && !state.graph.process.continuedAs) return;
    const targetId = state.currentId;
    this.stopping = true; this.stopRequest = new AbortController();
    try {
      await session.suspend();
      // The host cancels only processes it has seen this editor start or read.
      const id = await this.cancellation.stop(targetId, true, this.stopRequest.signal);
      if (id !== session.state.currentId) await session.navigate(id, true);
    } finally {
      this.stopping = false;
      session.setVisible(this.visible);
    }
  }

  private notify(error: unknown): void { void this.call("notify", { message: this.error(error) }).catch(() => undefined); }
  private error(error: unknown): string { return error instanceof Error ? error.message : "Execution request failed."; }
}

/**
 * Host transport over the JCEF bridge: `window.__ecHostQuery(json)` (a JBCefJSQuery the Kotlin side
 * installs) carries `{id, op, args}`; the host answers with `window.__ecHostReply(id, base64Json)`.
 */
export function jcefHostCall(): HostCall {
  let next = 0;
  const waiting = new Map<number, { resolve: (v: unknown) => void; reject: (e: unknown) => void }>();
  window.__ecHostReply = (id: number, b64: string) => {
    const entry = waiting.get(id);
    if (!entry) return;
    waiting.delete(id);
    let reply: any;
    try {
      const bin = window.atob(b64);
      const bytes = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
      reply = JSON.parse(new window.TextDecoder("utf-8").decode(bytes));
    } catch { entry.reject(new EngineError("The IDE returned an unreadable reply.")); return; }
    if (reply?.ok) entry.resolve(reply.value);
    else entry.reject(new EngineError(String(reply?.message ?? "Execution request failed."), typeof reply?.status === "number" ? reply.status : undefined));
  };
  return (op, args = {}) => new Promise((resolve, reject) => {
    if (typeof window.__ecHostQuery !== "function") { reject(new Error("The IDE bridge is not ready yet.")); return; }
    const id = ++next;
    waiting.set(id, { resolve, reject });
    window.__ecHostQuery(JSON.stringify({ id, op, args }));
  });
}

/**
 * Wires the dock into the IntelliJ page: inserts its markup, gives media/execution.js a `vscode`-like
 * `postMessage` that reaches the controller, and returns what ec-main.js needs.
 */
export function installExecution(options: { graph: any; projection: any; applyGraph: () => unknown; documentText: () => string;
                                            call?: HostCall }) {
  const holder = window.document.createElement("div");
  holder.innerHTML = executionMarkup();
  window.document.body.appendChild(holder.firstElementChild);
  const post = (message: unknown) => window.postMessage(message, "*");
  const controller = new IntellijExecutionController(options.call ?? jcefHostCall(), options.documentText, post);
  const host = { postMessage: (message: unknown) => { void controller.message(message); } };
  const bridge = window.ecExecutionBridge({ vscode: host, graph: options.graph, projection: options.projection, applyGraph: options.applyGraph });
  options.graph.addEventListener("ec-run-workflow", () => host.postMessage({ type: "runWorkflow" }));
  window.__ecRunWorkflow = () => host.postMessage({ type: "runWorkflow" });
  window.__ecSetVisible = (visible: boolean) => controller.setVisible(!!visible);
  return { updateNotice: bridge.updateNotice, controller };
}
