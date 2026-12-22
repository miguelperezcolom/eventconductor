/**
 * "Go to implementation" / "Create implementation" for ACTION steps — the pure half (no `vscode` import), so it is
 * unit-tested directly. The editor half (workspace search, quick picks, CodeLens, the graph's events) is in
 * implementationsHost.ts. The IntelliJ plugin's ActionImplementations.kt reads code the same way.
 *
 * How a step is bound to code (guides/workers.md, reference/task-contracts.md "How a worker finds the handler"): a
 * dispatched task resolves by its `task:` reference (`greet@2` exactly, `greet` the highest version) or, when the
 * step has no `task:`, by the step id. What serves it, strongest first:
 * 1. a class implementing the generated `<Id>V<n>Task` interface of a `.task.yaml` contract;
 * 2. a `TaskHandler` passed to `new TaskRegistration<>("<id>", <n>, …, handler)` (the handler resolved to its class,
 *    or to the method of a method reference such as `registro::apuntar`);
 *    Also a registration a method builds through a factory of its own: in a method declared to return
 *    `TaskRegistration` (a Spring `@Bean`, typically), a call whose first argument is the id —
 *    `task("encode-key", Key.class, (input, context) -> …)` — the handler being its last argument;
 * 3. weaker: the id as a string literal in a `case` label (`switch (paso) { case "enviar" -> … }`, Kotlin `when`) or
 *    in an `equals` / `==` comparison — a hand-written worker dispatching on `stepId()` / `taskId()`.
 */

/** One piece of code behind a step, as the graph component shows it (`implementations` in its class comment). */
export interface ImplementationEntry {
  label: string;
  kind: string;
  /** `<absolute path>:<1-based line>`. */
  ref: string;
  weak?: boolean;
}

export interface SourceFile { path: string; text: string; }

/** What a step dispatches as: the id a worker looks up, and the version when the reference pins one. */
export interface DispatchTarget { id: string; version?: number; }

/** `task: greet@2` → greet, 2; `task: greet` → greet; no task → the step id. */
export function dispatchTarget(stepId: string, task?: string | null): DispatchTarget {
  const ref = (task ?? "").trim();
  if (!ref) return { id: stepId };
  const at = ref.lastIndexOf("@");
  if (at > 0 && /^\d+$/.test(ref.slice(at + 1))) return { id: ref.slice(0, at), version: Number(ref.slice(at + 1)) };
  return { id: ref };
}

/** `confirm-booking` → `ConfirmBooking`; `SOLD_OUT` → `SoldOut`. Mirrors worker-codegen's Names.pascal. */
export function pascal(raw: string): string {
  const out = raw.split(/[^A-Za-z0-9]+/).filter(p => p.length > 0).map(p => {
    const allUpper = p === p.toUpperCase();
    return p.charAt(0).toUpperCase() + (allUpper ? p.slice(1).toLowerCase() : p.slice(1));
  }).join("");
  if (!out) return "Task";
  return /^[A-Za-z_$]/.test(out) ? out : "_" + out;
}

/** `place-order` → `placeOrder`. */
export function camel(raw: string): string {
  const p = pascal(raw);
  return p.charAt(0).toLowerCase() + p.slice(1);
}

/** A contract's group as a package suffix: `Booking Ops` → `booking.ops` (worker-codegen's Names.groupPackage). */
export function groupPackage(group: string): string {
  const reserved = new Set(["abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
    "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if",
    "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "package", "private",
    "protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this", "throw",
    "throws", "transient", "try", "void", "volatile", "while", "true", "false", "null", "var", "record", "yield"]);
  const parts = group.split(/[^A-Za-z0-9]+/).filter(p => p).map(p => {
    const lower = p.toLowerCase();
    return /^\d/.test(lower) || reserved.has(lower) ? "_" + lower : lower;
  });
  return parts.length ? parts.join(".") : "_";
}

function escapeRegex(s: string): string { return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"); }

function lineAt(text: string, index: number): number {
  let line = 1;
  for (let i = 0; i < index && i < text.length; i++) if (text.charCodeAt(i) === 10) line++;
  return line;
}

function baseName(path: string): string { return path.split(/[\\/]/).pop() ?? path; }

/** Where every class / record / object / interface of the sources is declared, by simple name. */
export interface ClassIndex { [simpleName: string]: { path: string; line: number }[]; }

const CLASS_DECLARATION = /\b(?:class|record|interface|object|enum)\s+([A-Z_$][\w$]*)/g;

export function classIndex(files: SourceFile[]): ClassIndex {
  const index: ClassIndex = {};
  for (const file of files) {
    for (const m of file.text.matchAll(CLASS_DECLARATION)) {
      (index[m[1]] ??= []).push({ path: file.path, line: lineAt(file.text, m.index!) });
    }
  }
  return index;
}

/** The arguments of the call whose `(` is at [open]: split at top-level commas, up to the matching `)`. */
export function callArguments(text: string, open: number): string[] {
  const args: string[] = [];
  let depth = 0;
  let start = open + 1;
  let quote = "";
  for (let i = open; i < text.length; i++) {
    const c = text[i];
    if (quote) {
      if (c === "\\") { i++; continue; }
      if (c === quote) quote = "";
      continue;
    }
    if (c === '"' || c === "'") { quote = c; continue; }
    if (c === "(" || c === "[" || c === "{" || c === "<" && /\w/.test(text[i - 1] ?? "")) depth++;
    else if (c === ")" || c === "]" || c === "}" || c === ">" && depth > 1 && text[i - 1] !== "-") {
      depth--;
      if (depth === 0) { args.push(text.slice(start, i).trim()); return args; }
    } else if (c === "," && depth === 1) { args.push(text.slice(start, i).trim()); start = i + 1; }
  }
  return args;
}

/** The type a variable is declared with in [text]: a Java parameter / field / local, or a Kotlin `name: Type`. */
function declaredType(text: string, variable: string): string | undefined {
  const v = escapeRegex(variable);
  const java = new RegExp(`\\b([A-Z][\\w$]*(?:\\.[A-Z][\\w$]*)*)(?:<[^<>()]*(?:<[^<>()]*>[^<>()]*)*>)?\\s+${v}\\s*[,)=;]`).exec(text);
  if (java) return java[1];
  const kotlin = new RegExp(`\\b${v}\\s*:\\s*([A-Z][\\w$]*(?:\\.[A-Z][\\w$]*)*)`).exec(text);
  return kotlin?.[1];
}

/** The class enclosing [index] in [text]: the last declaration before it. */
function enclosingClass(text: string, index: number): string | undefined {
  let found: string | undefined;
  for (const m of text.matchAll(CLASS_DECLARATION)) {
    if (m.index! > index) break;
    found = m[1];
  }
  return found;
}

/** The line a method is declared on in [file], after its class's declaration line. */
function methodLine(file: SourceFile, fromLine: number, method: string): number | undefined {
  const re = new RegExp(`^[ \\t]*(?:[\\w$<>\\[\\],.?@ \\t]+[ \\t]+)?(?:fun[ \\t]+)?${escapeRegex(method)}[ \\t]*\\(`, "gm");
  for (const m of file.text.matchAll(re)) {
    const line = lineAt(file.text, m.index!);
    if (line >= fromLine && !/^\s*(?:return|new)\b/.test(m[0])) return line;
  }
  return undefined;
}

interface Found extends ImplementationEntry { rank: number; }

/**
 * The code behind one dispatch target in the given sources (Java and Kotlin), strongest first. [index] resolves a
 * registration's handler to where its class is declared; pass the index of every source of the workspace.
 */
export function findImplementations(files: SourceFile[], target: DispatchTarget, index: ClassIndex = classIndex(files)): ImplementationEntry[] {
  const found: Found[] = [];
  const id = escapeRegex(target.id);
  const contract = pascal(target.id);
  const contractRe = new RegExp(`\\b(?:class|record|object)\\s+([A-Z_$][\\w$]*)[^{;]*?\\b(${escapeRegex(contract)}V(\\d+)Task)\\b`, "g");
  const registrationRe = new RegExp(`\\bTaskRegistration\\b[^("';{}]{0,300}?\\(\\s*"${id}"\\s*,\\s*(\\d+)\\s*,`, "g");
  const caseRe = new RegExp(`\\bcase\\s+(?:"[^"\\n]*"\\s*,\\s*)*"${id}"\\s*(?:,|:|->)`, "g");
  const whenRe = new RegExp(`^[ \\t]*(?:"[^"\\n]*"\\s*,\\s*)*"${id}"\\s*(?:,[^\\n]*?)?->`, "gm");
  const equalsRe = new RegExp(`"${id}"\\s*\\.\\s*equals(?:IgnoreCase)?\\s*\\(|\\.equals(?:IgnoreCase)?\\s*\\(\\s*"${id}"\\s*\\)|[=!]=\\s*"${id}"|"${id}"\\s*[=!]=`, "g");
  const at = (path: string, line: number) => `${path}:${line}`;

  for (const file of files) {
    const text = file.text;
    const name = baseName(file.path);
    const kotlin = /\.kts?$/.test(file.path);
    if (!text.includes(target.id) && !text.includes(contract + "V")) continue;

    for (const m of text.matchAll(contractRe)) {
      const version = Number(m[3]);
      if (target.version !== undefined && version !== target.version) continue;
      found.push({ label: m[1], kind: `implements ${m[2]}`, ref: at(file.path, lineAt(text, m.index!)), rank: 0 });
    }

    for (const m of text.matchAll(registrationRe)) {
      const version = Number(m[1]);
      if (target.version !== undefined && version !== target.version) continue;
      const line = lineAt(text, m.index!);
      const open = m.index! + m[0].search(/\(\s*"/);
      const args = callArguments(text, open);
      const handler = (args.length >= 6 ? args[5] : args[args.length - 1] ?? "").trim();
      const where = `${name}:${line}`;
      const resolved = resolveHandler(text, m.index!, handler, index, files);
      if (resolved) {
        found.push({ label: resolved.label, kind: `TaskHandler · ${where}`, ref: resolved.ref ?? at(file.path, line), rank: 1 });
      } else {
        found.push({ label: where, kind: handler.includes("->") ? "TaskRegistration (lambda)" : "TaskRegistration",
          ref: at(file.path, line), rank: 1 });
      }
    }

    for (const call of factoryRegistrations(text, target.id)) {
      const args = callArguments(text, call.open);
      const version = /^\d+$/.test(args[1] ?? "") ? Number(args[1]) : undefined;
      if (target.version !== undefined && version !== undefined && version !== target.version) continue;
      const handler = (args[args.length - 1] ?? "").trim();
      const line = lineAt(text, call.index);
      const where = `${name}:${line}`;
      const resolved = args.length > 1 ? resolveHandler(text, call.index, handler, index, files) : undefined;
      if (resolved) {
        found.push({ label: resolved.label, kind: `TaskHandler · ${where}`, ref: resolved.ref ?? at(file.path, line), rank: 1 });
      } else {
        found.push({ label: where, kind: `TaskRegistration via ${call.callee}()${handler.includes("->") ? " (lambda)" : ""}`,
          ref: at(file.path, line), rank: 1 });
      }
    }

    const literal = (re: RegExp, kind: (m: RegExpMatchArray) => string, rank: number) => {
      for (const m of text.matchAll(re)) {
        const line = lineAt(text, m.index!);
        found.push({ label: `${name}:${line}`, kind: kind(m), ref: at(file.path, line), weak: true, rank });
      }
    };
    literal(caseRe, () => `case "${target.id}"`, 2);
    if (kotlin) literal(whenRe, () => `"${target.id}" ->`, 2);
    literal(equalsRe, m => m[0].includes("equals") ? `"${target.id}".equals(…)` : `== "${target.id}"`, 3);
  }

  const seen = new Set<string>();
  return found
    .sort((a, b) => a.rank - b.rank)
    .filter(entry => { const key = entry.ref + "|" + entry.kind; if (seen.has(key)) return false; seen.add(key); return true; })
    // A registration and the class it registers are the same thing: keep one row per place.
    .filter((entry, i, all) => entry.rank !== 2 && entry.rank !== 3 || !all.some((o, j) => j < i && o.ref === entry.ref))
    .map(({ rank: _rank, ...entry }) => entry);
}

/**
 * The calls, inside a method declared to return `TaskRegistration` (Java `TaskRegistration<…> name(…) {`, Kotlin
 * `fun name(…): TaskRegistration<…>`), whose first argument is the string literal [id]: a registration built by a
 * factory of the code's own (`task("encode-key", …)`). `new TaskRegistration(…)` itself is left to the direct match.
 */
export function factoryRegistrations(text: string, id: string): { index: number; open: number; callee: string }[] {
  const out: { index: number; open: number; callee: string }[] = [];
  const bodies: [number, number][] = [];
  const java = /\bTaskRegistration\s*(?:<[^{};]*?>)?\s+[\w$]+\s*\([^)]*\)\s*(?:throws\s[^{;]*)?\{/g;
  for (const m of text.matchAll(java)) {
    const start = m.index! + m[0].length - 1;
    bodies.push([start, matchingBrace(text, start)]);
  }
  const kotlin = /\bfun\s+(?:<[^>]*>\s*)?[\w$.]+\s*\([^)]*\)\s*:\s*TaskRegistration\b[^{=\n]*(?:<[^{=]*>)?\s*([{=])/g;
  for (const m of text.matchAll(kotlin)) {
    const start = m.index! + m[0].length - 1;
    if (m[1] === "{") bodies.push([start, matchingBrace(text, start)]);
    else {
      const rest = text.slice(start + 1);
      const end = rest.search(/\n[ \t]*(?:@|fun\b|val\b|var\b|override\b|private\b|internal\b|public\b|\})/);
      bodies.push([start, end < 0 ? text.length : start + 1 + end]);
    }
  }
  const call = new RegExp(`(?<![\\w$.])((?:new\\s+)?[A-Za-z_$][\\w$.]*)\\s*(?:<[^<>()]*>)?\\s*\\(\\s*"${escapeRegex(id)}"\\s*[,)]`, "g");
  for (const [from, to] of bodies) {
    const body = text.slice(from, to);
    for (const m of body.matchAll(call)) {
      const callee = m[1].replace(/^new\s+/, "");
      if (/(?:^|\.)TaskRegistration$/.test(callee)) continue;
      const index = from + m.index!;
      out.push({ index, open: index + m[0].indexOf("("), callee: callee.split(".").pop()! });
    }
  }
  return out.sort((a, b) => a.index - b.index).filter((c, i, all) => i === 0 || all[i - 1].index !== c.index);
}

/** The index of the `}` closing the `{` at [open] (strings skipped), or the end of [text]. */
function matchingBrace(text: string, open: number): number {
  let depth = 0;
  let quote = "";
  for (let i = open; i < text.length; i++) {
    const c = text[i];
    if (quote) {
      if (c === "\\") { i++; continue; }
      if (c === quote) quote = "";
      continue;
    }
    if (c === '"' || c === "'") { quote = c; continue; }
    if (c === "{") depth++;
    else if (c === "}" && --depth === 0) return i;
  }
  return text.length;
}

/** What a registration's handler argument is: a class (and a method of it, for a method reference), located. */
function resolveHandler(text: string, at: number, handler: string, index: ClassIndex, files: SourceFile[]):
  { label: string; ref?: string } | undefined {
  let type: string | undefined;
  let method: string | undefined;
  const reference = /^([\w$.]+)\s*::\s*([\w$]+)$/.exec(handler);
  if (reference) {
    method = reference[2];
    const owner = reference[1];
    type = owner === "this" ? enclosingClass(text, at)
      : /^[A-Z]/.test(owner.split(".").pop()!) ? owner : declaredType(text, owner);
  } else if (/->/.test(handler) || /^\{/.test(handler)) {
    return undefined;
  } else {
    const created = /^(?:new\s+)?([A-Z][\w$]*(?:\.[A-Z][\w$]*)*)\s*(?:<[^>]*>)?\s*\(/.exec(handler);
    if (created) type = created[1];
    else if (/^[a-z_$][\w$]*$/.test(handler)) type = declaredType(text, handler);
  }
  if (!type) return undefined;
  const simple = type.split(".").pop()!;
  const declared = index[simple]?.[0];
  const label = method ? `${simple}.${method}` : simple;
  if (!declared) return { label };
  if (method) {
    const file = files.find(f => f.path === declared.path);
    const line = file ? methodLine(file, declared.line, method) : undefined;
    return { label, ref: `${declared.path}:${line ?? declared.line}` };
  }
  return { label, ref: `${declared.path}:${declared.line}` };
}

/** The implementations of every ACTION step given, keyed by step id (the graph's `implementations`). */
export function findAllImplementations(files: SourceFile[], steps: { id: string; task?: string | null }[]): Record<string, ImplementationEntry[]> {
  const index = classIndex(files);
  const result: Record<string, ImplementationEntry[]> = {};
  for (const step of steps) result[step.id] = findImplementations(files, dispatchTarget(step.id, step.task), index);
  return result;
}

/** A definition's ACTION steps, inline PROCESS bodies included. */
export function actionSteps(definition: unknown): { id: string; task?: string; step: Record<string, unknown> }[] {
  const out: { id: string; task?: string; step: Record<string, unknown> }[] = [];
  const visit = (steps: unknown) => {
    if (!Array.isArray(steps)) return;
    for (const step of steps) {
      if (!step || typeof step !== "object") continue;
      const s = step as Record<string, unknown>;
      if (s.type === "ACTION" && typeof s.id === "string") out.push({ id: s.id, task: typeof s.task === "string" ? s.task : undefined, step: s });
      visit(s.steps);
    }
  };
  if (definition && typeof definition === "object") visit((definition as Record<string, unknown>).steps);
  return out;
}

// ── What a new implementation receives and returns ─────────────────────────────────────────────────────────────

export type FieldType = "string" | "integer" | "number" | "boolean";
export interface Field { name: string; type: FieldType; }
export interface StepFields {
  input: Field[];
  output: Field[];
  /** Where the fields come from: the step's own mapping, the definition's variables (a guess), or nothing. */
  inputFrom: "mapping" | "definition" | "none";
  outputFrom: "mapping" | "none";
}

const CONTEXT_NAMES = new Set(["process", "step", "now", "businessKey", "result", "item", "index", "true", "false", "null",
  "empty", "size", "not", "and", "or", "eq", "ne", "lt", "le", "gt", "ge", "div", "mod", "new", "var", "if", "else",
  "for", "while", "return", "function", "in", "matches", "this"]);
const IDENTIFIER = /^[A-Za-z_][A-Za-z0-9_]*$/;

/** The variables an expression reads: bare names (not members, not functions, not strings), `result.x` as x. */
export function expressionVariables(expression: string): string[] {
  const names: string[] = [];
  const stripped = expression.replace(/'(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*"/g, " ");
  for (const m of stripped.matchAll(/(\.)?\b([A-Za-z_][A-Za-z0-9_]*)\b(\s*[(:])?/g)) {
    const [, dot, name, call] = m;
    if (dot) {
      // result.amount → amount (what the step returned); other members belong to their object.
      const before = stripped.slice(0, m.index).match(/([A-Za-z_][A-Za-z0-9_]*)\s*$/);
      if (before?.[1] === "result" && !names.includes(name)) names.push(name);
      continue;
    }
    if (call || CONTEXT_NAMES.has(name) || /^\d/.test(name)) continue;
    if (!names.includes(name)) names.push(name);
  }
  return names;
}

/** The `${…}` expressions of a template string. */
function templateExpressions(template: string): string[] {
  const out: string[] = [];
  for (const m of template.replace(/\$\$\{/g, "").matchAll(/\$\{([^}]*)\}/g)) out.push(m[1]);
  return out;
}

function constantType(value: unknown): FieldType {
  if (typeof value === "boolean") return "boolean";
  if (typeof value === "number") return Number.isInteger(value) ? "integer" : "number";
  return "string";
}

/** Every variable a definition reads or writes, in order of first appearance (a guess at what a step may need). */
export function definitionVariables(definition: unknown): string[] {
  const names: string[] = [];
  const add = (name: unknown) => {
    if (typeof name === "string" && IDENTIFIER.test(name) && !CONTEXT_NAMES.has(name) && !name.startsWith("__") && !names.includes(name)) names.push(name);
  };
  const expressionKeys = new Set(["expression", "preconditionExpression", "correlationExpression", "errorWhen", "while", "until", "lockKey", "replyExpression"]);
  const written = new Set(["set", "output"]);
  const visit = (node: unknown, key?: string) => {
    if (typeof node === "string") {
      templateExpressions(node).forEach(e => expressionVariables(e).forEach(add));
      if (key && expressionKeys.has(key)) expressionVariables(node).forEach(add);
      return;
    }
    if (Array.isArray(node)) {
      if (key && ["outputVariables", "messageVariables", "replyVariables"].includes(key)) node.forEach(add);
      node.forEach(n => visit(n));
      return;
    }
    if (!node || typeof node !== "object") return;
    for (const [k, v] of Object.entries(node as Record<string, unknown>)) {
      if (written.has(k) && v && typeof v === "object" && !Array.isArray(v)) Object.keys(v).forEach(add);
      if (k === "untilVariable") add(v);
      visit(v, k);
    }
  };
  visit((definition as Record<string, unknown> | undefined)?.steps);
  return names;
}

/**
 * The fields of a new implementation's input and output: the step's `input` / `output` mappings when it declares
 * them (2.48: input = name → template, output = process variable → expression over what the step returned); else
 * the definition's variables for the input (a guess, to trim) and nothing for the output.
 */
export function stepFields(definition: unknown, step: Record<string, unknown>): StepFields {
  const input = step.input && typeof step.input === "object" && !Array.isArray(step.input) ? step.input as Record<string, unknown> : undefined;
  const output = step.output && typeof step.output === "object" && !Array.isArray(step.output) ? step.output as Record<string, unknown> : undefined;
  let inputFields: Field[];
  let inputFrom: StepFields["inputFrom"];
  if (input && Object.keys(input).length) {
    inputFields = Object.entries(input).filter(([name]) => IDENTIFIER.test(name)).map(([name, value]) => ({ name, type: constantType(value) }));
    inputFrom = "mapping";
  } else {
    inputFields = definitionVariables(definition).map(name => ({ name, type: "string" as FieldType }));
    inputFrom = inputFields.length ? "definition" : "none";
  }
  const outputFields: Field[] = [];
  if (output) {
    for (const [name, expression] of Object.entries(output)) {
      // What the expression reads is what the step must return (`now`, `businessKey`… are the engine's).
      const read = typeof expression === "string" ? expressionVariables(expression) : [name];
      for (const field of read) {
        if (IDENTIFIER.test(field) && !outputFields.some(f => f.name === field)) outputFields.push({ name: field, type: "string" });
      }
    }
  }
  return { input: inputFields, output: outputFields, inputFrom, outputFrom: outputFields.length ? "mapping" : "none" };
}

// ── The files a new implementation is made of ──────────────────────────────────────────────────────────────────

export type ImplementationKind = "handler" | "contract";

export interface CreateOptions {
  kind: ImplementationKind;
  packageName: string;
  className: string;
  /** The id the registration / contract serves: the step's `task:` id, or the step id. */
  taskId: string;
  version: number;
  stepId: string;
  workflowId?: string;
  stepName?: string;
  fields: StepFields;
  /** Contract kind: the contract's group and the generator's base package (the generated interface's package). */
  group?: string;
  basePackage?: string;
}

export const JAVA_TYPES: Record<FieldType, string> = { string: "String", integer: "Long", number: "java.math.BigDecimal", boolean: "Boolean" };

function javaRecord(name: string, fields: Field[], indent: string): string {
  return `${indent}public record ${name}(${fields.map(f => `${JAVA_TYPES[f.type]} ${f.name}`).join(", ")}) {}`;
}

function fieldComment(fields: StepFields, side: "input" | "output"): string {
  if (side === "input") {
    return fields.inputFrom === "mapping" ? "the step's `input` mapping"
      : fields.inputFrom === "definition" ? "the definition's variables — a guess: keep the ones this step needs"
      : "TODO: the variables this step needs";
  }
  return fields.outputFrom === "mapping" ? "what the step's `output` mapping reads" : "TODO: the variables this step returns to the process";
}

function stepDescription(o: CreateOptions): string {
  return `the ACTION step \`${o.stepId}\`${o.workflowId ? ` of workflow \`${o.workflowId}\`` : ""}${o.stepName ? ` (${o.stepName})` : ""}`;
}

/** The registration's class name for a handler: `EnviarHandler` → `EnviarRegistration`. */
export function registrationClassName(className: string): string {
  return className.replace(/(Handler|Task)$/, "") + "Registration";
}

/** The default class name for a step: `enviar` → `EnviarHandler`. */
export function defaultClassName(id: string): string { return pascal(id) + "Handler"; }

/**
 * The handler of the "TaskHandler + registration" kind. It depends on worker-api alone (TaskHandler, TaskContext), so
 * the same class runs embedded (worker-embedded) or in a remote worker service (worker-kafka) unchanged; its
 * registration is a separate class.
 */
export function handlerSource(o: CreateOptions): string {
  const pkg = o.packageName ? `package ${o.packageName};\n\n` : "";
  return `${pkg}import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskHandler;
import org.springframework.stereotype.Component;

/**
 * Serves ${stepDescription(o)}.
 *
 * <p>Depends only on worker-api: the same class runs embedded in the engine (worker-embedded) or in a remote worker
 * service (worker-kafka) — move or copy it there as is, with {@link ${registrationClassName(o.className)}}.
 */
@Component
public class ${o.className} implements TaskHandler<${o.className}.Input, ${o.className}.Output> {

    /** What the step receives (${fieldComment(o.fields, "input")}). */
${javaRecord("Input", o.fields.input, "    ")}

    /** What the step returns to the process (${fieldComment(o.fields, "output")}). */
${javaRecord("Output", o.fields.output, "    ")}

    @Override
    public Output handle(Input input, TaskContext context) throws Exception {
        // TODO: the step's work. Throw a TaskFailure to fail it with a business code; any other exception is retried.
        throw new UnsupportedOperationException("TODO: implement step '${o.stepId}'");
    }
}
`;
}

/** The registration of the "TaskHandler + registration" kind: binds the handler to the id a worker looks up. */
export function registrationSource(o: CreateOptions): string {
  const pkg = o.packageName ? `package ${o.packageName};\n\n` : "";
  const reg = registrationClassName(o.className);
  return `${pkg}import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@link ${o.className}} to \`${o.taskId}\`${o.taskId === o.stepId ? " (the step id: the step has no `task:`)" : ` (the step's \`task:\`)`},
 * version ${o.version}. Whichever transport the service has (worker-embedded, worker-kafka) collects every
 * TaskRegistration bean, so this class moves with the handler to a remote worker unchanged.
 */
@Configuration
public class ${reg} {

    @Bean
    TaskRegistration<${o.className}.Input, ${o.className}.Output> ${camel(o.taskId)}V${o.version}Registration(${o.className} handler) {
        return new TaskRegistration<>("${o.taskId}", ${o.version}, null, ${o.className}.Input.class, ${o.className}.Output.class, handler);
    }
}
`;
}

/** The `.task.yaml` of the "task contract" kind, from the step's fields. */
export function contractYaml(o: CreateOptions): string {
  const attributes = (fields: Field[]) => fields.map(f => `  ${f.name}:\n    type: ${f.type}\n`).join("");
  const description = o.stepName ? `description: ${JSON.stringify(o.stepName)}\n` : "";
  return `# The task contract of ${stepDescription(o).replace(/`/g, "")}. The workflow-maven-plugin's
# generate-worker-sources goal turns it into ${pascal(o.taskId)}V${o.version}Task (and its Input/Output records) under
# target/generated-sources; the same contract serves embedded and remote (Kafka) workers alike.
id: ${o.taskId}
version: ${o.version}
group: ${o.group ?? "tasks"}
${description}${o.fields.input.length ? `input:  # ${fieldComment(o.fields, "input")}\n${attributes(o.fields.input)}` : "# input: TODO the variables this step needs\n"}${o.fields.output.length ? `output:\n${attributes(o.fields.output)}` : "# output: TODO the variables this step returns to the process\n"}`;
}

/** The generated interface's package: `<basePackage>.<group>`, as worker-codegen writes it. */
export function contractPackage(basePackage: string | undefined, group: string | undefined): string {
  return `${basePackage || DEFAULT_BASE_PACKAGE}.${groupPackage(group || "tasks")}`;
}

export const DEFAULT_BASE_PACKAGE = "io.mateu.workflow.tasks.generated";

/** The handler of the "task contract" kind: implements the interface the Maven goal generates from the `.task.yaml`. */
export function contractHandlerSource(o: CreateOptions): string {
  const base = `${pascal(o.taskId)}V${o.version}`;
  const generated = contractPackage(o.basePackage, o.group);
  const input = o.fields.input.length ? `${base}Input` : "Void";
  const output = o.fields.output.length ? `${base}Output` : "Void";
  const imports = [`${generated}.${base}Task`, ...(o.fields.input.length ? [`${generated}.${base}Input`] : []),
    ...(o.fields.output.length ? [`${generated}.${base}Output`] : []), "io.mateu.workflow.worker.api.TaskContext",
    "org.springframework.stereotype.Component"]
    .filter(i => !o.packageName || i.slice(0, i.lastIndexOf(".")) !== o.packageName)
    .map(i => `import ${i};`).join("\n");
  const pkg = o.packageName ? `package ${o.packageName};\n\n` : "";
  return `${pkg}${imports}

/**
 * Serves ${stepDescription(o)}: task contract \`${o.taskId}@${o.version}\` (tasks/${o.taskId}.task.yaml).
 *
 * <p>${base}Task is generated by the workflow-maven-plugin (generate-worker-sources) and registered by the generated
 * auto-configuration, so this class needs no registration of its own and runs unchanged embedded (worker-embedded) or
 * in a remote worker service (worker-kafka) that has the same contract.
 */
@Component
public class ${o.className} implements ${base}Task {

    @Override
    public ${output} handle(${input} input, TaskContext context) throws Exception {
        // TODO: the step's work. Throw one of ${base}Task's errors (or a TaskFailure) to fail it with a business code.
        throw new UnsupportedOperationException("TODO: implement step '${o.stepId}'");
    }
}
`;
}

/** What a create writes: paths relative to the module root, and their content. */
export function implementationFiles(o: CreateOptions, sourceRoot = "src/main/java", resourcesRoot = "src/main/resources"):
  { path: string; content: string }[] {
  const dir = sourceRoot + (o.packageName ? "/" + o.packageName.replace(/\./g, "/") : "");
  if (o.kind === "handler") {
    return [
      { path: `${dir}/${o.className}.java`, content: handlerSource(o) },
      { path: `${dir}/${registrationClassName(o.className)}.java`, content: registrationSource(o) },
    ];
  }
  return [
    { path: `${resourcesRoot}/tasks/${o.taskId}.task.yaml`, content: contractYaml(o) },
    { path: `${dir}/${o.className}.java`, content: contractHandlerSource(o) },
  ];
}

// ── Where it goes ──────────────────────────────────────────────────────────────────────────────────────────────

/** The nearest directory at or above [dir] with a pom.xml / build.gradle(.kts): the module the definition is in. */
export function moduleRootOf(dir: string, exists: (path: string) => boolean): string | undefined {
  let current = dir.replace(/[\\/]+$/, "");
  for (;;) {
    if (["pom.xml", "build.gradle", "build.gradle.kts"].some(f => exists(`${current}/${f}`))) return current;
    const parent = current.replace(/[\\/][^\\/]*$/, "");
    if (!parent || parent === current) return undefined;
    current = parent;
  }
}

/** What a module's pom says about task contracts: the generator's base package, the group, and whether it is wired. */
export function buildInfo(buildText: string): { basePackage?: string; group?: string; wired: boolean } {
  const tag = (name: string) => new RegExp(`<${escapeRegex(name)}>\\s*([^<\\s]+)\\s*</${escapeRegex(name)}>`).exec(buildText)?.[1];
  return {
    basePackage: tag("ec.basePackage") ?? tag("basePackage") ?? tag("eventconductor.generate.basePackage"),
    group: tag("ec.group"),
    wired: /task-(?:module|service)-parent|generate-worker-sources/.test(buildText),
  };
}

function packageOf(text: string): string | undefined {
  return /^\s*package\s+([\w.]+)\s*;?/m.exec(text)?.[1];
}

/**
 * The package a new handler goes in: where the module's existing handlers / registrations are, else the
 * application's main package (its @SpringBootApplication / @WorkflowEmbeddedApplication class), else the shortest
 * package of the module, else `com.example`.
 */
export function defaultPackage(moduleFiles: SourceFile[]): string {
  const withPackage = moduleFiles.map(f => ({ f, pkg: packageOf(f.text) })).filter(x => x.pkg) as { f: SourceFile; pkg: string }[];
  const handlers = withPackage.filter(x => /\bimplements\s+[^{]*\b(?:TaskHandler|\w+V\d+Task)\b|\bTaskRegistration\s*</.test(x.f.text));
  if (handlers.length) return handlers[0].pkg;
  const app = withPackage.find(x => /@(?:SpringBootApplication|WorkflowEmbeddedApplication|EnableAutoConfiguration)\b/.test(x.f.text));
  if (app) return app.pkg;
  const shortest = withPackage.map(x => x.pkg).sort((a, b) => a.split(".").length - b.split(".").length || a.localeCompare(b))[0];
  return shortest ?? "com.example";
}

/** A legal Java package / class name. */
export function isJavaPackage(name: string): boolean { return name === "" || /^[a-z_$][\w$]*(?:\.[a-z_$][\w$]*)*$/i.test(name); }
export function isJavaClassName(name: string): boolean { return /^[A-Z_$][\w$]*$/.test(name); }

/** The 0-based line of each ACTION step's `id` in the text (for a CodeLens), with its `task:`. */
export function actionIdLines(blocks: { id: string; idLine: number }[], definition: unknown): { id: string; task?: string; idLine: number; step: Record<string, unknown> }[] {
  const actions = actionSteps(definition);
  const used = new Set<number>();
  const out: { id: string; task?: string; idLine: number; step: Record<string, unknown> }[] = [];
  for (const action of actions) {
    const block = blocks.find((b, i) => b.id === action.id && !used.has(i));
    if (!block) continue;
    used.add(blocks.indexOf(block));
    out.push({ id: action.id, task: action.task, idLine: block.idLine, step: action.step });
  }
  return out;
}

/** `<path>:<line>` → path and 1-based line. */
export function parseRef(ref: string): { path: string; line: number } {
  const m = /^(.*):(\d+)$/.exec(ref);
  return m ? { path: m[1], line: Number(m[2]) } : { path: ref, line: 1 };
}
