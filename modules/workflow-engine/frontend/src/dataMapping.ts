/**
 * Data mapping for the step panel: what a connector operation takes and gives, the process variables a
 * value can be built from, and the edits that keep a step's `input:` / `output:` / `set:` maps clean.
 *
 * Pure functions, no DOM and no imports, so they are unit-tested on their own (test/dataMapping.test.ts).
 */

/** One declared input or output of a connector operation. */
export interface ConnectorField {
    type?: string;
    required?: boolean;
    description?: string;
    default?: unknown;
    /** Outputs: where the value is read from in the response (`body.ts`), as an imported step stores it. */
    from?: string;
}

export interface ConnectorOperationEntry {
    name: string;
    title?: string;
    description?: string;
    method?: string;
    path?: string;
    input: Record<string, ConnectorField>;
    output: Record<string, ConnectorField>;
}

/** A connector as the editor needs it: never a credential, never a base URL secret. */
export interface ConnectorCatalogueEntry {
    id: string;
    version: number;
    title?: string;
    description?: string;
    authTypes?: string[];
    operations: ConnectorOperationEntry[];
}

const IDENTIFIER = /^[A-Za-z_][A-Za-z0-9_]*$/;

function isRecord(value: unknown): value is Record<string, unknown> {
    return typeof value === "object" && value !== null && !Array.isArray(value);
}

function fields(value: unknown): Record<string, ConnectorField> {
    if (!isRecord(value)) return {};
    const out: Record<string, ConnectorField> = {};
    for (const [name, raw] of Object.entries(value)) {
        const f = isRecord(raw) ? raw : {};
        out[name] = {
            type: typeof f.type === "string" ? f.type : undefined,
            required: f.required === true,
            description: typeof f.description === "string" ? f.description : undefined,
            default: f.default,
            from: typeof f.from === "string" ? f.from : undefined,
        };
    }
    return out;
}

/**
 * The catalogue from whatever a host sends: the engine's projection (operations as a list) or connector
 * files as parsed (operations as a map keyed by name). Anything malformed is dropped, not thrown: the
 * panel then just offers less.
 */
export function parseConnectorCatalogue(json: unknown): ConnectorCatalogueEntry[] {
    if (!Array.isArray(json)) return [];
    const out: ConnectorCatalogueEntry[] = [];
    for (const raw of json) {
        if (!isRecord(raw) || typeof raw.id !== "string" || !raw.id) continue;
        const version = typeof raw.version === "number" && Number.isInteger(raw.version) ? raw.version : 1;
        const operations: ConnectorOperationEntry[] = [];
        const ops = raw.operations;
        const entries: [string, unknown][] = Array.isArray(ops)
            ? ops.filter(isRecord).map(op => [String(op.name ?? ""), op])
            : isRecord(ops) ? Object.entries(ops) : [];
        for (const [name, op] of entries) {
            if (!name || !isRecord(op)) continue;
            operations.push({
                name,
                title: typeof op.title === "string" ? op.title : undefined,
                description: typeof op.description === "string" ? op.description : undefined,
                method: typeof op.method === "string" ? op.method : undefined,
                path: typeof op.path === "string" ? op.path : undefined,
                input: fields(op.input),
                output: fields(op.output),
            });
        }
        const auth = isRecord(raw.auth) ? raw.auth : undefined;
        const authTypes = Array.isArray(raw.authTypes) ? raw.authTypes
            : auth && Array.isArray(auth.types) ? auth.types : undefined;
        out.push({
            id: raw.id,
            version,
            title: typeof raw.title === "string" ? raw.title : undefined,
            description: typeof raw.description === "string" ? raw.description : undefined,
            authTypes: authTypes?.filter((t): t is string => typeof t === "string"),
            operations,
        });
    }
    return out;
}

/** `slack/chat.postMessage` or `slack@2/chat.postMessage`. */
export function parseOperationRef(ref: string | undefined): {connector: string; version?: number; operation: string} | null {
    if (!ref) return null;
    const match = /^([a-z0-9][a-z0-9-]*)(?:@(\d+))?\/(.+)$/.exec(ref.trim());
    if (!match) return null;
    return {connector: match[1], version: match[2] ? Number(match[2]) : undefined, operation: match[3]};
}

/** The connector and operation a step names: that version, or the latest one loaded. */
export function findOperation(catalogue: ConnectorCatalogueEntry[], ref: string | undefined):
        {connector: ConnectorCatalogueEntry; operation: ConnectorOperationEntry} | null {
    const parsed = parseOperationRef(ref);
    if (!parsed) return null;
    const candidates = catalogue.filter(c => c.id === parsed.connector
        && (parsed.version === undefined || c.version === parsed.version));
    const connector = candidates.sort((a, b) => b.version - a.version)[0];
    const operation = connector?.operations.find(op => op.name === parsed.operation);
    return connector && operation ? {connector, operation} : null;
}

/** The latest version of each connector, by title, for a picker. */
export function latestConnectors(catalogue: ConnectorCatalogueEntry[]): ConnectorCatalogueEntry[] {
    const latest = new Map<string, ConnectorCatalogueEntry>();
    for (const c of catalogue) {
        const seen = latest.get(c.id);
        if (!seen || c.version > seen.version) latest.set(c.id, c);
    }
    return [...latest.values()].sort((a, b) => (a.title ?? a.id).localeCompare(b.title ?? b.id));
}

/** Minimal shape of a definition: just what the variable scan reads. */
interface StepLike {
    id: string;
    set?: Record<string, unknown>;
    unset?: string[];
    http?: {output?: Record<string, unknown>; operation?: string};
    agent?: {outputVariable?: string};
    outputVariables?: string[];
    messageVariables?: string[];
    replyVariables?: string[];
    forEach?: {as?: string; itemVariable?: string; resultVariable?: string; outputVariable?: string};
    [key: string]: unknown;
}

const TEMPLATE_EXPRESSION = /\$\{([^{}]*)\}/g;
const EXPRESSION_KEYWORDS = new Set(["true", "false", "null", "empty", "and", "or", "not", "eq", "ne", "lt", "le",
    "gt", "ge", "div", "mod", "size", "new", "var", "return", "if", "else", "for", "while"]);

/** The variables an expression reads: names not after a '.', not called, not lambda parameters, not in quotes. */
function expressionVariables(expression: string, into: Set<string>) {
    const code = expression.replace(/'(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*"/g, " ");
    const lambdaParameters = new Set([...code.matchAll(/([A-Za-z_]\w*)\s*->/g)].map(m => m[1]));
    for (const m of code.matchAll(/(?<![.\w])([A-Za-z_]\w*)(?![\w\s]*\()/g)) {
        if (!lambdaParameters.has(m[1]) && !EXPRESSION_KEYWORDS.has(m[1])) into.add(m[1]);
    }
}

function scanTemplates(value: unknown, into: Set<string>, depth = 0) {
    if (depth > 20) return;
    if (typeof value === "string") {
        for (const m of value.matchAll(TEMPLATE_EXPRESSION)) expressionVariables(m[1], into);
    } else if (Array.isArray(value)) {
        value.forEach(v => scanTemplates(v, into, depth + 1));
    } else if (isRecord(value)) {
        Object.values(value).forEach(v => scanTemplates(v, into, depth + 1));
    }
}

/** Template helpers that look like variables (`${map(...)}`) but are functions. */
const FUNCTION_NAMES = new Set(["map", "filter", "find", "count", "sum", "min", "max", "sortBy", "groupBy",
    "join", "split", "lower", "upper", "trim", "formatDate", "parseDate", "now", "urlEncode", "formEncode",
    "base64", "regexReplace", "json", "keys", "values", "first", "last", "size", "round", "default"]);

/**
 * The process variables a value can be built from: those some step writes (a TRANSFORM's `set`, an HTTP
 * call's or an agent's output, a child process's outputs, a message's variables, a forEach's item) and those
 * any template already reads — the ones a process is started with. Sorted, functions left out. A hint, not a
 * rule: a step may still read a variable nobody declares.
 */
export function knownVariables(definition: {steps?: StepLike[]; triggers?: unknown} | null | undefined): string[] {
    const names = new Set<string>();
    const steps = definition?.steps ?? [];
    const visit = (list: StepLike[]) => {
        for (const step of list) {
            Object.keys(step.set ?? {}).forEach(n => names.add(n));
            Object.keys(step.http?.output ?? {}).forEach(n => names.add(n));
            Object.keys((step as {output?: Record<string, unknown>}).output ?? {}).forEach(n => names.add(n));
            if (step.agent?.outputVariable) names.add(step.agent.outputVariable);
            (step.outputVariables ?? []).forEach(n => names.add(n));
            (step.messageVariables ?? []).forEach(n => names.add(n));
            (step.replyVariables ?? []).forEach(n => names.add(n));
            for (const key of ["as", "itemVariable", "resultVariable", "outputVariable"] as const) {
                const v = step.forEach?.[key];
                if (typeof v === "string") names.add(v);
            }
            scanTemplates(step, names);
            if (Array.isArray(step.steps)) visit(step.steps as StepLike[]);
        }
    };
    visit(steps);
    scanTemplates(definition?.triggers, names);
    return [...names].filter(n => IDENTIFIER.test(n) && !FUNCTION_NAMES.has(n)).sort((a, b) => a.localeCompare(b));
}

/** How a value is shown in a one-line field: strings as they are, anything else as JSON. */
export function displayValue(value: unknown): string {
    if (value === undefined || value === null) return "";
    return typeof value === "string" ? value : JSON.stringify(value);
}

/**
 * The value typed for an input: empty removes it; for a non-string input, JSON that parses is kept as its
 * value (`3`, `true`, `["a"]`); anything else — a template above all — stays text.
 */
export function parseInputValue(text: string, type: string | undefined): unknown {
    const trimmed = text.trim();
    if (trimmed === "") return undefined;
    if (type && type !== "string" && !trimmed.includes("${")) {
        try { return JSON.parse(trimmed); } catch { /* text */ }
    }
    return text;
}

export interface InputRow {
    name: string;
    field: ConnectorField;
    value: string;
    /** False for a key the step gives that the operation does not declare (a typo, or a removed input). */
    declared: boolean;
}

/** One row per declared input, in the operation's order, then any input the step gives that it does not declare. */
export function inputRows(operation: ConnectorOperationEntry | null, given: Record<string, unknown> | undefined): InputRow[] {
    const values = given ?? {};
    const rows: InputRow[] = [];
    const declared = operation?.input ?? {};
    for (const [name, field] of Object.entries(declared)) {
        rows.push({name, field, value: displayValue(values[name]), declared: true});
    }
    for (const [name, value] of Object.entries(values)) {
        if (!(name in declared)) rows.push({name, field: {}, value: displayValue(value), declared: !operation});
    }
    return rows;
}

/** The step's input map with one input changed; empty text removes it, and an empty map is no map. */
export function withInput(given: Record<string, unknown> | undefined, name: string, text: string,
                          type?: string): Record<string, unknown> | undefined {
    const next = {...(given ?? {})};
    const value = parseInputValue(text, type);
    if (value === undefined) delete next[name]; else next[name] = value;
    return Object.keys(next).length ? next : undefined;
}

/** The required inputs the step does not give and that have no default. */
export function missingRequired(operation: ConnectorOperationEntry | null, given: Record<string, unknown> | undefined): string[] {
    if (!operation) return [];
    return Object.entries(operation.input)
        .filter(([name, f]) => f.required && f.default === undefined && displayValue(given?.[name]) === "")
        .map(([name]) => name);
}

export interface OutputRow {
    /** The operation's output. */
    name: string;
    field: ConnectorField;
    /** The process variable it is written to; empty: under its own name (the engine's default). */
    variable: string;
}

/**
 * One row per declared output. A step's `output` maps process variable → output name; when the step maps
 * none, every output is written under its own name, which is what an empty variable means here.
 */
export function outputRows(operation: ConnectorOperationEntry | null, mapped: Record<string, unknown> | undefined): OutputRow[] {
    const byOutput = new Map<string, string>();
    for (const [variable, output] of Object.entries(mapped ?? {})) {
        if (typeof output === "string") byOutput.set(output, variable);
    }
    // An imported step keeps the expansion (`announcementTs: body.ts`): its `from` names the same output.
    return Object.entries(operation?.output ?? {}).map(([name, field]) =>
        ({name, field, variable: byOutput.get(name) ?? (field.from ? byOutput.get(field.from) : undefined) ?? ""}));
}

/** The step's output map with one output written to `variable` (empty: dropped from the map). */
export function withOutput(mapped: Record<string, unknown> | undefined, output: string,
                           variable: string, from?: string): Record<string, unknown> | undefined {
    const next: Record<string, unknown> = {};
    for (const [v, o] of Object.entries(mapped ?? {})) if (o !== output && (!from || o !== from)) next[v] = o;
    const name = variable.trim();
    if (name) next[name] = output;
    return Object.keys(next).length ? next : undefined;
}

/** `text` with `${variable}` added where the caret is (or at the end). */
export function insertVariable(text: string, variable: string, caret?: number | null): string {
    const at = caret === undefined || caret === null || caret < 0 || caret > text.length ? text.length : caret;
    return text.slice(0, at) + "${" + variable + "}" + text.slice(at);
}

/** A TRANSFORM's `set` with one entry renamed and/or re-valued; an empty name drops it. Order is kept. */
export function withSetEntry(set: Record<string, unknown> | undefined, oldName: string | null, newName: string,
                             text: string): Record<string, unknown> | undefined {
    const name = newName.trim();
    const value = text.trim() === "" ? "" : text;
    const next: Record<string, unknown> = {};
    let placed = false;
    for (const [k, v] of Object.entries(set ?? {})) {
        if (k === oldName) {
            if (name) next[name] = value;
            placed = true;
        } else if (k !== name) {
            next[k] = v;
        }
    }
    if (!placed && name) next[name] = value;
    return Object.keys(next).length ? next : undefined;
}

/** A plain HTTP call's body as the panel shows it: a structured `body` as JSON, a `bodyTemplate` as it is. */
export function httpBodyText(http: Record<string, unknown> | undefined): string {
    if (http?.body !== undefined && http.body !== null) return JSON.stringify(http.body, null, 2);
    return typeof http?.bodyTemplate === "string" ? http.bodyTemplate : "";
}

/**
 * The body typed for a plain HTTP call. Empty removes both; text starting with `{` or `[` must be JSON and
 * becomes the structured `body` (sent as JSON, its strings templates); anything else is a text `bodyTemplate`.
 * The two are exclusive, so the one not chosen is cleared (undefined).
 */
export function parseHttpBody(text: string): {body?: unknown; bodyTemplate?: string} | {error: string} {
    const trimmed = text.trim();
    if (trimmed === "") return {body: undefined, bodyTemplate: undefined};
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        try { return {body: JSON.parse(quoteBareTemplates(trimmed)), bodyTemplate: undefined}; } catch {
            return {error: "Not valid JSON. A value may be a bare ${expression} (it keeps its type); anything else"
                + " must be JSON — or start with text to send a text body."};
        }
    }
    return {body: undefined, bodyTemplate: text};
}

/**
 * JSON text with every `${…}` that stands where a value goes — outside any JSON string — wrapped in quotes,
 * so `{"amount": ${total}}` parses. Nothing changes in meaning: a string leaf that is exactly one expression
 * keeps the expression's type when the engine renders it, quoted or not. Braces and quotes inside the
 * expression are kept with it. An unterminated `${` is left for JSON.parse to refuse.
 */
export function quoteBareTemplates(text: string): string {
    let out = "";
    let inString = false;
    for (let i = 0; i < text.length; i++) {
        const c = text[i];
        if (inString) {
            out += c;
            if (c === "\\" && i + 1 < text.length) { out += text[++i]; continue; }
            if (c === '"') inString = false;
            continue;
        }
        if (c === '"') { inString = true; out += c; continue; }
        if (c === "$" && text[i + 1] === "{") {
            const end = closingBrace(text, i + 2);
            if (end < 0) { out += text.slice(i); break; }
            out += JSON.stringify(text.slice(i, end + 1));
            i = end;
            continue;
        }
        out += c;
    }
    return out;
}

/** The index of the `}` closing an expression that starts at `from`, braces nested and quotes skipped; -1 if none. */
function closingBrace(text: string, from: number): number {
    let depth = 0;
    let quote: string | null = null;
    for (let i = from; i < text.length; i++) {
        const c = text[i];
        if (quote) {
            if (c === "\\") { i++; continue; }
            if (c === quote) quote = null;
            continue;
        }
        if (c === "'" || c === '"') quote = c;
        else if (c === "{") depth++;
        else if (c === "}") {
            if (depth === 0) return i;
            depth--;
        }
    }
    return -1;
}

/** The step types that take a step-level `input` / `output` mapping. */
export const MAPPED_STEP_TYPES = ["ACTION", "USER_TASK", "RULE", "PROCESS"];

/** What every template reads besides the variables: offered next to them by the variable pickers. */
export const CONTEXT_NAMES = ["businessKey", "now", "process.id", "process.businessKey", "process.workflowDefinitionId",
    "process.version", "step.id", "step.name"];

/**
 * A value typed into an `input` row: empty is "" (the row stays); text that starts with `{` or `[` and parses
 * as JSON (bare `${…}` values allowed) is kept as structure; anything else — a template above all — is text.
 */
export function parseMappingValue(text: string): unknown {
    const trimmed = text.trim();
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        try { return JSON.parse(quoteBareTemplates(trimmed)); } catch { return text; }
    }
    return text;
}

/**
 * Problems with an `output` row, as the engine would report them: an expression, not a template; not empty.
 * Empty string when it is fine.
 */
export function outputExpressionProblem(expression: unknown): string {
    if (typeof expression !== "string" || expression.trim() === "") return "an expression over what the step returned, e.g. id";
    if (expression.includes("${")) return "an expression, not a template: write " + expression.replace(/\$\{|\}/g, "").trim();
    return "";
}

/** "200, 201" → [200, 201]; empty → undefined (any 2xx); anything but 100–599 integers is an error. */
export function parseStatuses(text: string): {statuses: number[] | undefined} | {error: string} {
    const parts = text.split(",").map(p => p.trim()).filter(Boolean);
    if (!parts.length) return {statuses: undefined};
    const statuses = parts.map(Number);
    if (statuses.some(s => !Number.isInteger(s) || s < 100 || s > 599)) return {error: "HTTP statuses, comma-separated: 200, 201"};
    return {statuses};
}
