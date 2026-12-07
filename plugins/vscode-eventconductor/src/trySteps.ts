/**
 * "Try a step" — the pure half (no `vscode` import, so the test suite runs it under plain Node): where the
 * tryable steps of a definition are, the samples sidecar `<name>.ec.samples.yaml`, chaining a step's output
 * into the next try, and how a result reads. The editor half (CodeLens, pickers, the result document) is in
 * extension.ts; the transport is `EngineClient.tryStep`.
 *
 * A trigger with `poll:` is tried the same way (`POST /workflow/api/try/poll`): it is listed as a "step" of
 * kind `poll` and type `POLL`, a sample gives it a `cursor` instead of variables, and an executed poll's next
 * cursor can be carried into the next try of the same trigger.
 */
import { isMap, isScalar, isSeq, LineCounter, parseDocument, stringify, type Node as YamlNode } from "yaml";

/** Step types the engine can render; the first four it can also execute. */
export const EXECUTABLE_TYPES = ["HTTP_CALL", "LLM_CALL", "TRANSFORM", "RULE"];
export const TRYABLE_TYPES = [...EXECUTABLE_TYPES, "PUBLISH_EVENT"];

/** The type a polling trigger has among the tryable things, as the engine's answer names it. */
export const POLL_TYPE = "POLL";

export interface TryableStep { id: string; type: string; name?: string; line: number; executable: boolean; kind: "step" | "poll"; }
export interface Sample { name: string; description?: string; variables: Record<string, unknown>; cursor?: string; }
export type TryMode = "render" | "execute";
export interface TryStepRequest { definition: string; stepId: string; variables: Record<string, unknown>; mode: TryMode; }
export interface TryPollRequest { definition: string; triggerId: string; cursor: string | null; mode: TryMode; }
export interface TryStepResult {
  stepId: string; stepType: string; mode: string; outcome: "RENDERED" | "COMPLETED" | "FAILED";
  rendered?: Record<string, unknown> | null; variables?: Record<string, unknown> | null; removed?: string[] | null;
  request?: Record<string, unknown> | null; response?: Record<string, unknown> | null;
  error?: string | null; durationMs?: number | null;
}

/**
 * The steps a ▶ can sit on: every step (inline PROCESS bodies included) whose type can be tried, and every
 * trigger with `poll:` (kind `poll`, type `POLL`, always executable), with the 0-based line of its `id`, in
 * document order. A document that does not parse has none.
 */
export function tryableSteps(text: string): TryableStep[] {
  const lineCounter = new LineCounter();
  const document = parseDocument(text, { lineCounter });
  if (document.errors.length) return [];
  const found: TryableStep[] = [];
  const visit = (steps: unknown) => {
    if (!isSeq(steps)) return;
    for (const item of steps.items) {
      if (!isMap(item)) continue;
      const idNode = item.get("id", true) as YamlNode | undefined;
      const id = isScalar(idNode) ? String(idNode.value) : undefined;
      const type = String(item.get("type") ?? "");
      if (id && TRYABLE_TYPES.includes(type)) {
        const offset = idNode?.range?.[0] ?? item.range?.[0] ?? 0;
        const name = item.get("name");
        found.push({ id, type, name: typeof name === "string" ? name : undefined,
          line: lineCounter.linePos(offset).line - 1, executable: EXECUTABLE_TYPES.includes(type), kind: "step" });
      }
      visit(item.get("steps", true));
    }
  };
  const triggers = isMap(document.contents) ? document.contents.get("triggers", true) : undefined;
  if (isSeq(triggers)) {
    for (const item of triggers.items) {
      if (!isMap(item) || !item.has("poll")) continue;
      const idNode = item.get("id", true) as YamlNode | undefined;
      if (!isScalar(idNode)) continue;
      const offset = idNode.range?.[0] ?? item.range?.[0] ?? 0;
      const name = item.get("name");
      found.push({ id: String(idNode.value), type: POLL_TYPE, name: typeof name === "string" ? name : undefined,
        line: lineCounter.linePos(offset).line - 1, executable: true, kind: "poll" });
    }
  }
  if (isMap(document.contents)) visit(document.contents.get("steps", true));
  return found.sort((a, b) => a.line - b.line);
}

/** The body of a try: `try/step` for a step, `try/poll` (a cursor instead of variables) for a polling trigger. */
export function tryRequest(definition: string, step: TryableStep, sample: { variables: Record<string, unknown>; cursor?: string | null },
  mode: TryMode): TryStepRequest | TryPollRequest {
  return step.kind === "poll"
    ? { definition, triggerId: step.id, cursor: sample.cursor ?? null, mode }
    : { definition, stepId: step.id, variables: sample.variables, mode };
}

/** The cursor an executed poll left for the next one, or undefined (rendered, failed, or none). */
export function nextCursor(result: TryStepResult): string | undefined {
  if (result.outcome !== "COMPLETED" || result.stepType !== POLL_TYPE) return undefined;
  const found = (result.variables as { __pollResult?: { cursor?: unknown } } | null | undefined)?.__pollResult;
  return typeof found?.cursor === "string" && found.cursor !== "" ? found.cursor : undefined;
}

/** Whether a file name is a samples sidecar (never a definition itself). */
export function isSamplesFile(path: string): boolean {
  return /\.ec\.samples\.ya?ml$/i.test(path);
}

/** The sidecar of a definition: `booking.ec.yaml`, `booking.ec`, `booking.workflow.yaml` → `booking.ec.samples.yaml`. */
export function samplesPath(definitionPath: string): string {
  const base = definitionPath.replace(/(\.ec\.ya?ml|\.workflow\.ya?ml|\.ec|\.json|\.ya?ml)$/i, "");
  return base + ".ec.samples.yaml";
}

/**
 * The samples a sidecar holds:
 * ```yaml
 * samples:
 *   - name: vip guest
 *     description: A returning guest in a suite
 *     variables: { bookingId: B-42, guest: Ana }
 * ```
 */
export function parseSamples(text: string): Sample[] {
  const document = parseDocument(text);
  if (document.errors.length) throw new Error("The samples file is not valid YAML: " + document.errors[0].message);
  const root = document.toJS() as unknown;
  if (root === null || root === undefined) return [];
  const list = (root as { samples?: unknown }).samples;
  if (typeof root !== "object" || !Array.isArray(list)) throw new Error("The samples file needs a `samples:` list.");
  return list.map((entry, index) => {
    if (!entry || typeof entry !== "object") throw new Error(`Sample ${index + 1} is not a mapping.`);
    const { name, description, variables, cursor } = entry as Record<string, unknown>;
    if (typeof name !== "string" || !name.trim()) throw new Error(`Sample ${index + 1} has no name.`);
    if (variables !== undefined && (variables === null || typeof variables !== "object" || Array.isArray(variables))) {
      throw new Error(`Sample '${name}': variables must be a mapping.`);
    }
    if (cursor !== undefined && cursor !== null && typeof cursor === "object") throw new Error(`Sample '${name}': cursor must be text.`);
    return { name, description: typeof description === "string" ? description : undefined,
      variables: (variables ?? {}) as Record<string, unknown>,
      ...(cursor === undefined || cursor === null ? {} : { cursor: String(cursor) }) };
  });
}

/**
 * A new sidecar with one sample whose variables are the names the step's templates read, blank — or, for a
 * polling trigger, one sample with a blank `cursor`.
 */
export function newSamplesFile(definitionText: string, stepId: string): string {
  const header = "# Sample variables for trying this definition's steps, and cursors for its poll triggers (EventConductor: Try Step).\n";
  const definition = parseDocument(definitionText).toJS() as { triggers?: unknown } | null;
  const triggers = Array.isArray(definition?.triggers) ? definition!.triggers as Array<Record<string, unknown>> : [];
  if (triggers.some(trigger => trigger && trigger.id === stepId && trigger.poll !== undefined)) {
    return header + stringify({ samples: [{ name: "example", description: `A cursor for poll trigger '${stepId}'`, cursor: "" }] });
  }
  const names = new Set<string>();
  const step = findStep(definition, stepId);
  const scan = (value: unknown) => {
    if (typeof value === "string") {
      for (const match of value.matchAll(/\$\{\s*([A-Za-z_][A-Za-z0-9_]*)/g)) {
        if (!["secret", "process", "step", "now", "businessKey"].includes(match[1])) names.add(match[1]);
      }
    } else if (Array.isArray(value)) value.forEach(scan);
    else if (value && typeof value === "object") Object.values(value).forEach(scan);
  };
  scan(step);
  const variables: Record<string, string> = {};
  for (const name of names) variables[name] = "";
  return header
    + stringify({ samples: [{ name: "example", description: `Variables step '${stepId}' reads`, variables }] });
}

function findStep(definition: unknown, stepId: string): unknown {
  const steps = (definition as { steps?: unknown[] } | null)?.steps;
  if (!Array.isArray(steps)) return undefined;
  for (const step of steps) {
    if (step && typeof step === "object" && (step as { id?: unknown }).id === stepId) return step;
    const inner = findStep(step, stepId);
    if (inner) return inner;
  }
  return undefined;
}

/**
 * Chain mode: the variables of the next try are the previous try's variables with what that step wrote laid
 * over them, and what it removed taken out — as the process would hold them after it.
 */
export function chainVariables(previous: Record<string, unknown>, result: TryStepResult): Record<string, unknown> {
  const next: Record<string, unknown> = { ...previous };
  for (const name of result.removed ?? []) delete next[name];
  if (result.outcome !== "FAILED") Object.assign(next, result.variables ?? {});
  return next;
}

/** The result as a YAML document: what was sent on top, what came back below. */
export function formatResult(result: TryStepResult, sample: string): string {
  const sent = result.request ?? result.rendered ?? null;
  const header = [
    result.stepType === POLL_TYPE
      ? `# ${result.mode === "execute" ? "Executed" : "Rendered"} poll trigger '${result.stepId}' with ${sample}`
      : `# ${result.mode === "execute" ? "Executed" : "Rendered"} step '${result.stepId}' (${result.stepType}) with sample '${sample}'`,
    `# Outcome: ${result.outcome}` + (result.durationMs != null ? ` in ${result.durationMs} ms` : ""),
  ];
  const body: Record<string, unknown> = {};
  if (result.error) body.error = result.error;
  body.request = sent;
  if (result.mode === "execute" && result.rendered && result.request) body.rendered = result.rendered;
  if (result.response) body.response = result.response;
  if (result.variables && Object.keys(result.variables).length) body.variables = result.variables;
  if (result.removed && result.removed.length) body.removed = result.removed;
  return header.join("\n") + "\n" + stringify(body, { lineWidth: 0 });
}
