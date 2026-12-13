/**
 * Breakpoints on the graph, and where a debug session is — the pure half (no `vscode` import). A node breakpoint is
 * a function breakpoint named with the step id (the runner's DAP contract, DEBUG-PROTOCOL.md); a YAML line
 * breakpoint inside a step's item is the same step's breakpoint, as the runner maps it. The editor half is in
 * localDebug.ts.
 */
import { isMap, isScalar, isSeq, LineCounter, parseDocument, type Node as YamlNode } from "yaml";

/** A step's item in the definition text, 0-based lines: its `id` line and the lines the item spans. */
export interface StepBlock { id: string; idLine: number; startLine: number; endLine: number; depth: number; }

/** Every step of a definition (inline PROCESS bodies included), in document order. None when it does not parse. */
export function stepBlocks(text: string): StepBlock[] {
  const lineCounter = new LineCounter();
  const document = parseDocument(text, { lineCounter });
  if (document.errors.length) return [];
  const line = (offset: number) => lineCounter.linePos(offset).line - 1;
  const found: StepBlock[] = [];
  const visit = (steps: unknown, depth: number) => {
    if (!isSeq(steps)) return;
    for (const item of steps.items) {
      if (!isMap(item)) continue;
      const idNode = item.get("id", true) as YamlNode | undefined;
      if (isScalar(idNode) && idNode.value !== null && idNode.value !== undefined) {
        const [start, valueEnd] = item.range ?? idNode.range ?? [0, 0];
        // The item's range ends where the next one starts (trailing newline included): back off it.
        let end = valueEnd;
        while (end > start && /\s/.test(text[end - 1] ?? "")) end--;
        found.push({ id: String(idNode.value), idLine: line(idNode.range?.[0] ?? start), startLine: line(start),
          endLine: line(Math.max(start, end - 1)), depth });
      }
      visit(item.get("steps", true), depth + 1);
    }
  };
  if (isMap(document.contents)) visit(document.contents.get("steps", true), 0);
  return found.sort((a, b) => a.idLine - b.idLine);
}

/**
 * The step a line belongs to: the innermost step item that contains it (a line of an inline body is the body
 * step's, not the PROCESS's). A `- id:` item starts on its dash line, so that line counts too.
 */
export function stepAtLine(blocks: StepBlock[], line: number): string | undefined {
  let best: StepBlock | undefined;
  for (const block of blocks) {
    if (line >= block.startLine && line <= block.endLine && (!best || block.depth >= best.depth)) best = block;
  }
  return best?.id;
}

export interface FunctionBreakpointLike { name: string; enabled: boolean; }
export interface LineBreakpointLike { line: number; enabled: boolean; }

/**
 * The step ids the graph shows a breakpoint on: an enabled function breakpoint named with one of the definition's
 * step ids, or an enabled line breakpoint (in this file) inside a step's item.
 */
export function nodeBreakpoints(blocks: StepBlock[], functions: FunctionBreakpointLike[], lines: LineBreakpointLike[]): string[] {
  const ids = new Set(blocks.map(block => block.id));
  const on = new Set<string>();
  for (const breakpoint of functions) if (breakpoint.enabled && ids.has(breakpoint.name.trim())) on.add(breakpoint.name.trim());
  for (const breakpoint of lines) {
    if (!breakpoint.enabled) continue;
    const id = stepAtLine(blocks, breakpoint.line);
    if (id) on.add(id);
  }
  return [...on].sort();
}

/** What a click on a node's breakpoint dot does to the IDE's breakpoints. */
export interface BreakpointToggle {
  /** Indexes into the function breakpoints to remove. */
  removeFunctions: number[];
  /** Indexes into the line breakpoints to remove. */
  removeLines: number[];
  /** A function breakpoint to add, named with the step id. */
  addFunction?: string;
}

/**
 * Toggling a node: when it shows a breakpoint, every breakpoint that makes it show one goes (its function
 * breakpoints, and the line breakpoints inside its item — disabled ones too, so the node is really clear);
 * otherwise a function breakpoint named with the step id is added.
 */
export function toggleNodeBreakpoint(stepId: string, blocks: StepBlock[], functions: FunctionBreakpointLike[],
                                     lines: LineBreakpointLike[]): BreakpointToggle {
  const shown = nodeBreakpoints(blocks, functions, lines).includes(stepId);
  if (!shown) {
    // A disabled one with the same name is re-enabled by replacing it, not doubled.
    return { removeFunctions: indexes(functions, b => b.name.trim() === stepId), removeLines: [], addFunction: stepId };
  }
  return {
    removeFunctions: indexes(functions, b => b.name.trim() === stepId),
    removeLines: indexes(lines, b => stepAtLine(blocks, b.line) === stepId),
  };
}

function indexes<T>(items: T[], test: (item: T) => boolean): number[] {
  return items.flatMap((item, index) => (test(item) ? [index] : []));
}

/**
 * The id a definition runs under: its `id`, else its file name without the workflow suffix (`booking.ec.yaml` →
 * `booking`), as the engine's imports derive it. What the runner's `eventconductor.step` event names as
 * `definitionId`.
 */
export function definitionIdOf(text: string, filePath: string): string {
  try {
    const document = parseDocument(text);
    const id: unknown = isMap(document.contents) ? document.contents.get("id") : undefined;
    if (typeof id === "string" && id.trim()) return id.trim();
  } catch {
    /* fall back to the file name */
  }
  const name = filePath.split(/[\\/]/).pop() ?? "";
  return name.replace(/\.(ec\.ya?ml|workflow\.ya?ml|ec|ya?ml|json)$/i, "");
}

/** Where a debug session is, for the graph: the step statuses per definition, and the step it is stopped at. */
export interface DebugView {
  /** definitionId → stepId → the step execution's status (RUNNING, COMPLETED, ERROR …). */
  states: Record<string, Record<string, string>>;
  stopped?: { definitionId?: string; stepId?: string; path?: string; line?: number };
}

interface DapMessage { type?: string; event?: string; command?: string; body?: any; success?: boolean; }

/**
 * Follows a session's DAP traffic (a DebugAdapterTracker sees both directions): the runner's custom
 * `eventconductor.step` event lights the current node and colours the passed ones; a `stopped` without one falls
 * back to the top frame of the stack trace VS Code asks for next (`source.path` + `line` of the step's id).
 * Returns whether the view changed.
 */
export class DebugTracker {
  readonly view: DebugView = { states: {} };

  /** A message from the adapter (event or response). */
  fromAdapter(message: DapMessage): boolean {
    if (message.type === "event") {
      switch (message.event) {
        case "eventconductor.step": {
          const body = message.body ?? {};
          if (typeof body.stepId !== "string") return false;
          const definitionId = typeof body.definitionId === "string" ? body.definitionId : "";
          if (typeof body.status === "string") (this.view.states[definitionId] ??= {})[body.stepId] = body.status;
          if (body.stopped === true) this.view.stopped = { definitionId, stepId: body.stepId };
          else if (this.view.stopped?.stepId === body.stepId && this.view.stopped?.definitionId === definitionId) this.view.stopped = undefined;
          return true;
        }
        case "stopped":
          // The step comes with eventconductor.step (sent before) or with the stack trace (asked after).
          if (!this.view.stopped) this.view.stopped = {};
          return false;
        case "continued":
        case "exited":
        case "terminated":
          return this.clearStopped();
        default:
          return false;
      }
    }
    if (message.type === "response" && message.command === "stackTrace" && message.success && this.view.stopped && !this.view.stopped.stepId) {
      const top = message.body?.stackFrames?.[0];
      const path = top?.source?.path;
      if (typeof path === "string" && typeof top.line === "number" && top.line > 0) {
        this.view.stopped = { path, line: top.line };
        return true;
      }
    }
    return false;
  }

  /** A request from VS Code: running on clears the stop at once, before the adapter says so. */
  fromClient(message: DapMessage): boolean {
    if (message.type === "request" && ["continue", "next", "stepIn", "stepOut", "terminate", "disconnect"].includes(message.command ?? "")) {
      return this.clearStopped();
    }
    return false;
  }

  private clearStopped(): boolean {
    if (!this.view.stopped) return false;
    this.view.stopped = undefined;
    return true;
  }
}

/**
 * The graph's debug state for one definition: the step to light (by `definitionId`, or by the top frame's line in
 * this file) and the statuses as the component's `overlay` reads them (`{stepId: {state}}`).
 */
export function graphDebugState(view: DebugView | undefined, definitionId: string, filePath: string, blocks: StepBlock[]):
  { stoppedStepId: string; overlay: Record<string, { state: string }> | undefined } {
  if (!view) return { stoppedStepId: "", overlay: undefined };
  let stoppedStepId = "";
  const stopped = view.stopped;
  if (stopped?.stepId && (!stopped.definitionId || stopped.definitionId === definitionId)) stoppedStepId = stopped.stepId;
  else if (stopped?.path && samePath(stopped.path, filePath) && stopped.line) stoppedStepId = stepAtLine(blocks, stopped.line - 1) ?? "";
  const states = view.states[definitionId];
  const overlay = states ? Object.fromEntries(Object.entries(states).map(([id, state]) => [id, { state }])) : undefined;
  return { stoppedStepId, overlay };
}

function samePath(a: string, b: string): boolean {
  const norm = (p: string) => p.replace(/\\/g, "/").replace(/^([a-z]):/i, (_m, d: string) => d.toLowerCase() + ":");
  return norm(a) === norm(b);
}
