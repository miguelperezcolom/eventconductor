import {customElement, property, state} from "lit/decorators.js";
import {css, html, LitElement, nothing, svg} from "lit";
import {ref} from "lit/directives/ref.js";
import type {ELK, ElkNode, ElkExtendedEdge} from "elkjs/lib/elk.bundled.js";
import {neutralButtonStyles, iconCog, iconSitemap, iconFit, iconDownload, iconMinimap} from "./neutralChrome";
import {
    type ConnectorCatalogueEntry, findOperation, httpBodyText, inputRows, insertVariable, knownVariables, latestConnectors,
    missingRequired, outputRows, parseConnectorCatalogue, parseHttpBody, parseStatuses, withInput, withOutput, withSetEntry,
    MAPPED_STEP_TYPES, CONTEXT_NAMES, parseMappingValue, outputExpressionProblem, displayValue,
} from "./dataMapping";

// ── Clipboard bridge ─────────────────────────────────────────────────────────
//
// The process detail's "Copy state" toolbar action runs on the server, which cannot reach the
// browser's clipboard, so it dispatches an `ec-copy-to-clipboard` event carrying the JSON; this
// writes it and shows a "copied" toast. Registered once at module load — which happens when the
// detail mounts its diagram — and on `window`, so it works whichever tab is showing when the
// button is pressed, and outlives the graph element being torn down as tabs switch.
declare global {
    interface Window { __ecClipboardBridge?: boolean; }
}

function ecShowToast(message: string) {
    const toast = document.createElement("div");
    toast.textContent = message;
    toast.setAttribute("role", "status");
    toast.style.cssText = "position:fixed;left:50%;bottom:32px;transform:translateX(-50%);"
        + "background:#1e293b;color:#fff;padding:10px 16px;border-radius:8px;font:500 13px/1.4 "
        + "system-ui,sans-serif;box-shadow:0 6px 20px rgba(15,23,42,.25);z-index:100000;"
        + "opacity:0;transition:opacity .15s;pointer-events:none;";
    document.body.appendChild(toast);
    requestAnimationFrame(() => { toast.style.opacity = "1"; });
    setTimeout(() => {
        toast.style.opacity = "0";
        setTimeout(() => toast.remove(), 200);
    }, 2200);
}

if (typeof window !== "undefined" && !window.__ecClipboardBridge) {
    window.__ecClipboardBridge = true;
    window.addEventListener("ec-copy-to-clipboard", (e: Event) => {
        const detail = (e as CustomEvent).detail ?? {};
        const text = typeof detail.text === "string" ? detail.text : "";
        const ok = detail.message || "Copied to the clipboard";
        // clipboard.writeText needs a secure context (https, or localhost); the console makes
        // the reason plain when a stray http origin has none, rather than failing silently.
        navigator.clipboard?.writeText(text).then(
            () => ecShowToast(ok),
            (err) => { console.error("Clipboard write failed", err); ecShowToast("Could not copy to the clipboard"); },
        );
    });
}

// ── Domain types ─────────────────────────────────────────────────────────────

/** Catalogue metadata safe to expose to an editor host; excludes runtime configuration and secrets. */
export interface AgentCatalogueEntry {
    id: string;
    name?: string;
    mcp?: string[];
    rag?: string[];
    peers?: string[];
}

/** One piece of code an IDE host found behind an ACTION step (see the class comment). */
export interface ImplementationEntry {
    /** What to show: a class, a method, or `File.java:44`. */
    label: string;
    /** How it is bound: `TaskHandler`, `implements GreetV1Task`, `case "enviar"`… */
    kind: string;
    /** Where it is, for the host; opaque to the component. */
    ref: string;
    /** A weaker match: the id as a string literal (a `case`, an `equals`). */
    weak?: boolean;
}

type StepType =
    | "START" | "ACTION" | "USER_TASK" | "RULE" | "TIMER"
    | "WAIT_FOR_MESSAGE" | "SEND_MESSAGE" | "FORK" | "JOIN" | "CHOICE" | "PROCESS" | "END" | "DYNAMIC"
    | "LOCK" | "UNLOCK" | "REPLY" | "PUBLISH_EVENT" | "HTTP_CALL" | "LLM_CALL"
    | "TRANSFORM" | "CONTINUE_AS_NEW" | "AGENT";
/** Whether a workflow is open for business. DRAFT is an older value that meant nothing. */
type WorkflowStatus = "ACTIVE" | "DISABLED" | "ARCHIVED" | "DRAFT";

interface WorkflowStep {
    id: string;
    type: StepType;
    name: string;
    description?: string;
    preconditionStepId?: string;
    preconditionStepIds?: string[];
    /**
     * The incoming links of this step, each with its own guard. Takes precedence over the two
     * older spellings, which say which steps to wait for and nothing about the routes.
     */
    preconditions?: Precondition[];
    preconditionExpression?: string;
    parallel?: boolean;
    topic?: string;
    formId?: string;
    ruleId?: string;
    messageName?: string;
    childWorkflowDefinitionId?: string;
    timeout?: number;
    retries?: number;
    compensable?: boolean;
    compensationStepId?: string;
    /** The step to run when this step times out — a native forward route instead of a failure. */
    onTimeoutStepId?: string;
    /** The step group (the definition's `groups`) this step belongs to. */
    group?: string;
    /** Compensation steps only: the fallback run when this compensation fails for good. */
    onErrorStepId?: string;
    /** View only, on a collapsed group's node: its further routes (onTimeout after onError), drawn like its
     *  on-timeout edge. Never written back. */
    groupRouteStepIds?: string[];
    /** View only, on a collapsed group's node: the compensations of its members that are drawn outside
     *  it, so their rollback lines leave from the card instead of vanishing with the hidden members. */
    groupCompensationStepIds?: string[];
    /** JOIN only: "AND" (default, wait all) or "XOR" (proceed on any one). */
    joinType?: "AND" | "XOR";
    /** REPLY only: the variables the reply is made of. */
    replyVariables?: string[];
    /** REPLY only: a JEXL expression whose value is the reply. */
    replyExpression?: string;
    /** PUBLISH_EVENT only: the event to publish. */
    event?: { destination?: string; type?: string; key?: string };
    /** HTTP_CALL only: the request to make. */
    http?: { connection?: string; url?: string; method?: string; path?: string;
        /** A connector operation (<connector>@<version>/<operation>), and its title — set on import. */
        operation?: string; operationTitle?: string;
        /** Connector steps: the operation's inputs (templates), its outputs → process variables, the credential. */
        input?: Record<string, unknown>; output?: Record<string, unknown>; auth?: unknown;
        [key: string]: unknown };
    agent?: {ref: string; taskPrompt?: string; input?: unknown; mcp?: string[]; rag?: string[]; peers?: string[]; outputVariable: string;
        /** Lets taskPrompt/input read the definition's sensitive variables; task context, kept when the agent changes. */
        allowSensitiveVariables?: boolean};
    /** LLM_CALL only: what to ask the model. */
    llm?: { connection?: string; model?: string; responseSchema?: unknown };
    /** Worker steps only: 0–100, higher first; absent means the default, 50. */
    priority?: number;
    /** USER_TASK only: who the task is for and how urgent it is, rendered from the process. */
    assignment?: TaskAssignment;
    /** USER_TASK only: what happens while the task stays open, in the order the entries fire. */
    escalation?: EscalationLevel[];
    /** Whether this step's outputVariables are sensitive (encrypted, masked). */
    sensitiveOutputs?: boolean;
    /** CONTINUE_AS_NEW only: the version the next run starts from and the variables it carries. */
    continueAsNew?: ContinueAsNewSpec;
    /** TIMER only: wait a duration, until a variable's date, or until a moment. */
    duration?: number | string;
    untilVariable?: string;
    until?: Moment;
    /** A moment by which a waiting step must have finished. */
    deadline?: Moment;
    /** WAIT_FOR_MESSAGE only: the domain event that is this step's message. */
    onEvent?: EventSource;
    /** HTTP_CALL / PUBLISH_EVENT only: the reply the step waits for after sending its request. */
    awaitReply?: AwaitReply;
    /** Multi-instance: run this step once per item of a list. */
    forEach?: ForEachSpec;
    /** Run this step again until a condition holds. */
    repeat?: RepeatSpec;
    /** An explicit back-edge: run the section from `to` to this step again while `while` holds. */
    loopBack?: LoopBackSpec;
    /** ACTION only: the task contract the step runs, `<id>` or `<id>@<version>`. */
    task?: string;
    /** WAIT_FOR_MESSAGE / SEND_MESSAGE: JEXL giving the correlation key. */
    correlationExpression?: string;
    /** SEND_MESSAGE only: the variables the message carries. */
    messageVariables?: string[];
    /** PROCESS only: the child's variables copied back into the parent. */
    outputVariables?: string[];
    /** PROCESS only: the child workflow written in line, instead of `childWorkflowDefinitionId`. */
    steps?: WorkflowStep[];
    /** XOR JOIN only: abandon the losing branches and compensate what they completed. */
    compensateLosers?: boolean;
    /** END only: compensate what the branches this END cuts short had completed. */
    compensateAbandoned?: boolean;
    /** END only: reaching it rolls the process back on purpose (compensates what completed; ends COMPENSATED). */
    compensate?: boolean;
    /** LOCK / UNLOCK: the lock domain, and a JEXL expression giving the key locked. */
    lockName?: string;
    lockKey?: string;
    /** REPLY only: the reply as a structured template. */
    replyTemplate?: unknown;
    /** TRANSFORM only: variable name → template, written to the process. */
    set?: Record<string, unknown>;
    /** TRANSFORM only: variables removed from the process. */
    unset?: string[];
    /** ACTION, USER_TASK, RULE, PROCESS: what the step receives, name → template; present = only these. */
    input?: Record<string, unknown>;
    /** ACTION, USER_TASK, RULE, PROCESS: what reaches the process, name → expression over the result; present = only these. */
    output?: Record<string, string>;
    /** Deprecated alias for `compensable`. */
    rollbackable?: boolean;
    /** Cap on successful runs within one process; 0 inherits the workflow's default. */
    maxSuccessfulExecutions?: number;
    /** Flow authorization: scopes / roles the caller must all hold for this step to run. */
    requiredScopes?: string[];
    requiredRoles?: string[];
}

/** The reply an HTTP_CALL or a PUBLISH_EVENT waits for — the fields of a WAIT_FOR_MESSAGE. */
interface AwaitReply {
    messageName?: string;
    correlationExpression?: string;
    onEvent?: EventSource;
}

/** The reply in words — "⇄ quote-ready", or the event it comes as. */
function describeAwaitReply(reply: AwaitReply): string {
    return "⇄ " + (reply.onEvent ? describeEventSource(reply.onEvent) : (reply.messageName || "reply"));
}

/** The reply in full, for the properties panel: message, key and the event it may come as. */
function describeAwaitReplyFully(reply: AwaitReply): string {
    return (reply.messageName || "?") + " · key " + (reply.correlationExpression || "?")
        + (reply.onEvent ? " · ⚡ " + describeEventWait(reply.onEvent) : "");
}

/** A step's `forEach` block (see the engine's ForEach). */
interface ForEachSpec {
    items?: string;
    as?: string;
    indexAs?: string;
    mode?: "parallel" | "sequential";
    maxConcurrency?: number;
    output?: string;
    outputElement?: string;
    completion?: string;
    /** What a failed iteration does to the others: failFast (default), continue or compensateAll. */
    onIterationFailure?: string;
    /** JEXL naming each iteration ("'Hab. ' + room.number"), shown instead of "item N". */
    label?: string;
}

/** A step's `repeat` block. */
interface RepeatSpec {
    until?: string;
    maxIterations?: number;
    delay?: number | string;
}

/** A CONTINUE_AS_NEW's block: `version` same (default) | latest; `variables` absent (all), a list, or name → template. */
interface ContinueAsNewSpec {
    version?: "same" | "latest";
    variables?: string[] | Record<string, string>;
}
/** "latest · count, customer" — what a CONTINUE_AS_NEW carries into the next run. */
function describeContinueAsNew(spec?: ContinueAsNewSpec): string {
    const version = spec?.version === "latest" ? "latest version" : "same version";
    const v = spec?.variables;
    const vars = v === undefined ? "all variables"
        : Array.isArray(v) ? (v.length ? v.join(", ") : "no variables")
        : Object.keys(v).length ? Object.entries(v).map(([k, t]) => `${k}=${t}`).join(", ") : "no variables";
    return version + " · " + vars;
}

/** A trigger's or a definition's `startPolicy`: per-key debounce, throttle and singleton. */
interface StartPolicySpec {
    key?: string;
    debounce?: string;
    throttle?: { limit?: number; period?: string; onLimit?: "queue" | "drop" };
    singleton?: "skip" | "replace";
}
/** "debounce PT30S · throttle 10/PT1M queue · singleton skip · key ${data.customerId}". */
function describeStartPolicy(p?: StartPolicySpec): string {
    if (!p) return "";
    const parts: string[] = [];
    if (p.debounce) parts.push("debounce " + p.debounce);
    if (p.throttle) parts.push("throttle " + (p.throttle.limit ?? "?") + "/" + (p.throttle.period ?? "?")
        + " " + (p.throttle.onLimit ?? "queue"));
    if (p.singleton) parts.push("singleton " + p.singleton);
    if (p.key) parts.push("key " + p.key);
    return parts.join(" · ");
}

/** A step's `loopBack` block. */
interface LoopBackSpec {
    to?: string;
    while?: string;
    maxIterations?: number;
    delay?: number | string;
}

/** "∥ rooms" for a parallel forEach, "⇣ rooms" for a sequential one — the stacked card's caption. */
function describeForEach(f: ForEachSpec): string {
    return (f.mode === "sequential" ? "⇣ " : "∥ ") + (f.items || "items")
        + (f.maxConcurrency ? " ≤" + f.maxConcurrency : "");
}

/** "↻ until … · ≤N" for a repeat. */
function describeRepeat(r: RepeatSpec): string {
    return "↻ " + (r.until ? "until " + r.until : "repeat") + (r.maxIterations ? " · ≤" + r.maxIterations : "");
}

/** "↺ while … · ≤N" for a loopBack. */
function describeLoopBack(l: LoopBackSpec): string {
    return "↺ " + (l.while ? "while " + l.while : "loop") + (l.maxIterations ? " · ≤" + l.maxIterations : "");
}

/** A USER_TASK's assignment: an assignee, candidates (a list, or one template giving one), priority and dates. */
interface TaskAssignment {
    assignee?: string;
    candidateUsers?: string[] | string;
    candidateGroups?: string[] | string;
    priority?: number | string;
    dueDate?: string;
    followUpDate?: string;
}

/** One escalation entry of a USER_TASK. */
interface EscalationLevel {
    after?: string;
    action?: "reassign" | "notify" | "escalateTo";
    to?: {assignee?: string; candidateUsers?: string[] | string; candidateGroups?: string[] | string};
    escalateTo?: string;
}

/** A candidate list as the panel types it: "a, b", or the one template that gives the list. */
function candidatesText(value: string[] | string | undefined): string {
    return value === undefined ? "" : Array.isArray(value) ? value.join(", ") : value;
}

/** Back from the panel: a single ${...} template stays one template, anything else is a comma list. */
function parseCandidates(text: string): string[] | string | undefined {
    const trimmed = text.trim();
    if (trimmed === "") return undefined;
    if (trimmed.startsWith("${") && trimmed.endsWith("}") && !trimmed.includes(",")) return trimmed;
    return parseNameList(trimmed);
}

/** "PT48H reassign → ops · P3D escalate → manual-review" — a USER_TASK's escalation, in firing order. */
function describeEscalation(levels: EscalationLevel[]): string {
    return levels.map(level => {
        const action = level.action ?? (level.escalateTo ? "escalateTo" : level.to ? "reassign" : "notify");
        const target = action === "escalateTo" ? " → " + (level.escalateTo || "?")
            : action === "reassign" ? " → " + (level.to?.assignee || candidatesText(level.to?.candidateGroups)
                || candidatesText(level.to?.candidateUsers) || "?")
            : "";
        return (level.after || "?") + " " + (action === "escalateTo" ? "escalate" : action) + target;
    }).join(" · ");
}

/** Step types whose task is dispatched to a worker, and so may be routed to a topic of their own. */
/** The connector-operation select's value for "no operation": a plain HTTP call. */
const PLAIN_HTTP = "__plain__";
const HTTP_METHODS = ["GET", "POST", "PUT", "PATCH", "DELETE", "HEAD"] as const;

/**
 * The step types `timeout` and `retries` mean something on: those that stay open for a while — a worker
 * answering, a person, a message, a child process — so they can time out, fail and be tried again
 * (reference/step-types.md "Common fields"). The others complete the moment they start (START, END, CHOICE,
 * FORK, TRANSFORM, REPLY, SEND_MESSAGE, UNLOCK, CONTINUE_AS_NEW), wait on something a timeout does not bound
 * (a JOIN on its branches, a LOCK on its queue) or carry their own moment (a TIMER ignores `timeout`).
 */
export const TIME_BOUND_STEP_TYPES: ReadonlySet<StepType> = new Set<StepType>(["ACTION", "DYNAMIC", "USER_TASK", "RULE",
    "WAIT_FOR_MESSAGE", "PROCESS", "HTTP_CALL", "LLM_CALL", "PUBLISH_EVENT", "AGENT"]);

/**
 * Whether the panel shows a step's Timeout and Retries: on the types they apply to, and on any other step that
 * already carries one (written in the YAML), so a value that does nothing is shown — and said to do nothing —
 * rather than hidden.
 */
export function showsTimeoutAndRetries(step: {type: StepType; timeout?: number; retries?: number}): boolean {
    return TIME_BOUND_STEP_TYPES.has(step.type) || (step.timeout ?? 0) > 0 || (step.retries ?? 0) > 0;
}

const WORKER_STEP_TYPES: ReadonlySet<StepType> = new Set<StepType>(["ACTION", "DYNAMIC", "USER_TASK", "RULE", "HTTP_CALL", "LLM_CALL", "PUBLISH_EVENT"]);

/** "a, b , c" → ["a", "b", "c"], or undefined when empty — how list fields are typed in the panel. */
function parseNameList(text: string): string[] | undefined {
    const names = text.split(",").map(v => v.trim()).filter(v => v.length > 0);
    return names.length ? names : undefined;
}

/** A structured template on one line, for a read-only summary. */
function oneLine(value: unknown): string {
    if (value === undefined || value === null) return "";
    const text = typeof value === "string" ? value : JSON.stringify(value);
    return text.length > 120 ? text.slice(0, 117) + "…" : text;
}

/** Where a domain event comes from and how it is read: a trigger's or a wait's `onEvent`. */
interface EventSource {
    id?: string;
    destination?: string;
    type?: string;
    filter?: string;
    correlationKey?: string;
    businessKey?: string;
    /** Triggers only: per-key flow control of the starts it makes. */
    startPolicy?: StartPolicySpec;
}

/** A domain event in words — "com.acme.booking.created ← bookings". */
function describeEventSource(source: EventSource | undefined): string {
    if (!source) return "";
    return (source.type || "event") + " ← " + (source.destination || "?");
}

/** A trigger in words, with its start policy when it has one. */
function describeTrigger(trigger: EventSource): string {
    return describeEventSource(trigger) + (trigger.startPolicy ? " [" + describeStartPolicy(trigger.startPolicy) + "]" : "");
}

/** The ⚡ caption of a WAIT_FOR_MESSAGE fed by a domain event, the event's summary in its panel. */
function describeEventWait(source: EventSource): string {
    return describeEventSource(source) + " · key " + (source.correlationKey || "the record key")
        + (source.filter ? " · if " + source.filter : "");
}

/** A moment from the process's data: a date template, or {date, offset, at, zone, ifPast}. */
type Moment = string | { date?: string; offset?: string; at?: string; zone?: string; ifPast?: string };

/** A moment in words — "${checkinDate} −P3D at 09:00 Europe/Madrid". */
function describeMoment(moment: Moment | undefined): string {
    if (!moment) return "";
    if (typeof moment === "string") return moment;
    return [moment.date, moment.offset, moment.at ? "at " + moment.at : "", moment.zone]
        .filter(part => part && part.length > 0).join(" ");
}

/**
 * The kind of connection being drawn: by drag gesture (precondition, compensation, on-timeout) or
 * from the palette's relations, which add the loop back-edge the properties panel can also set.
 */
type LinkKind = "precondition" | "compensation" | "timeout" | "loop";

/**
 * Collapses however a definition says it is out of service into the one field the engine reads.
 *
 * <p>The `disabled` and `archived` booleans said between them what `status` says in a word, and an
 * older editor wrote a `status` with values the engine did not have. Read on the way in, so that
 * anything saved afterwards carries one answer — and so that a definition which said it was
 * disabled still says it. DRAFT meant nothing and becomes ACTIVE.
 */
function normaliseLegacyStatus(definition: WorkflowDefinition): WorkflowDefinition {
    const {disabled, archived, status, ...rest} = definition;
    const declared: WorkflowStatus = archived || status === "ARCHIVED" ? "ARCHIVED"
        : disabled || status === "DISABLED" ? "DISABLED"
        : "ACTIVE";
    return declared === "ACTIVE" ? rest : {...rest, status: declared};
}

/** One incoming link: the step to wait for, and the condition under which arriving by it counts. */
interface Precondition {
    stepId: string;
    expression?: string;
}

interface WorkflowDefinition {
    id?: string;
    name: string;
    version?: number;
    description?: string;
    /**
     * Whether this workflow is open for business — ACTIVE, DISABLED or ARCHIVED. A floor the
     * runtime cannot lift, which is what lets a definition live in the repository without being
     * live.
     */
    status?: WorkflowStatus;
    /** The older way of saying it, still read so files written against it keep their meaning. */
    disabled?: boolean;
    archived?: boolean;
    limitConcurrentExecutions?: boolean;
    maxConcurrentExecutions?: number;
    enqueueOnLimit?: boolean;
    /**
     * How long a finished process is kept before the engine purges it: one ISO-8601 duration
     * ("P30D") or "forever", or one per terminal status ({completed: "P30D", error: "P180D"}).
     */
    retention?: string | Record<string, string>;
    steps: WorkflowStep[];
    /**
     * Where each node sits, by step id — the arrangement someone made by hand. The only key here
     * that says nothing about what the workflow does, and the only one this component writes on its
     * own rather than because a field was edited.
     *
     * <p>Absent means nobody has arranged this workflow and ELK lays it out, which is how every
     * graph behaved before. Present means the file decides, so the picture in the IDE, in the
     * console and in a colleague's checkout is the same picture.
     */
    layout?: Record<string, NodePos>;
    /** The domain events that start this workflow (drawn as a ⚡ badge on the START node). */
    triggers?: EventSource[];
    /** Per-key flow control of API/sync starts and of the triggers without a policy of their own. */
    startPolicy?: StartPolicySpec;
    /** Whether a start may reuse a held business key: unique (default) and the reuse policies. */
    businessKeyPolicy?: "unique" | "allowAfterFinished" | "allowAfterFailed" | "terminateRunning";
    /** Step groups: steps (by their `group`) that fail, are compensated and route on as one. */
    groups?: StepGroupSpec[];
}

/** One entry of a definition's `groups`. */
interface StepGroupSpec {
    id: string;
    name?: string;
    description?: string;
    timeout?: number | string;
    onError?: string;
    onTimeout?: string;
}

type StepState = "PENDING" | "RUNNING" | "COMPLETED" | "ERROR" | "TIMEOUT" | "CANCELLED" | "COMPENSATED" | "WAITING_ON_LOCK" | "REVIEW_REQUIRED";
/**
 * Per-step monitoring overlay entry (read-only views): a live process count and/or a state, plus
 * the diagnostic detail the hover shows so an operator can answer "why is it here?" without opening
 * the code — the consolidated reason, the last error, retries, what it awaits, deadlines, the
 * worker and a snapshot of the step's variables.
 */
interface StepOverlay {
    count?: number;
    /**
     * Definition view only: processes that are RUNNING and stopped here — nothing live anywhere in
     * them, this being the last step they finished. Kept separate from {@link count} rather than
     * added to it: a live step is a worker owing an answer, a stopped one is a process that is not
     * going anywhere, and one number covering both reads as throughput when half of it is a stall.
     */
    stopped?: number;
    /**
     * Process view only: this step's place in the order the process actually ran — 1 for the step
     * that started first. Absent on a step that never started, and on the definition view, where
     * there is no single run to order.
     */
    order?: number;
    /**
     * Definition view only: per-day histogram of the step's currently stopped/waiting tasks, index =
     * days ago (`heat[0]` = started today). Drives the heatmap toggle + last-N-days slider entirely
     * client-side — the windowed heat is the sum of buckets `[0, days)`.
     */
    heat?: number[];
    state?: StepState;
    active?: boolean;
    reason?: string;
    error?: string;
    attempt?: number;
    maxRetries?: number;
    awaitingMessage?: string;
    correlationKey?: string;
    deadlineAt?: string;
    startedAt?: string;
    worker?: string;
    variables?: { name: string; value: string }[];
    /** USER_TASK only: the form the task shows, who it is assigned to and who it is offered to. */
    form?: string;
    assignee?: string;
    candidates?: string;
    /**
     * A loop's step that ran (and completed) on an earlier pass and whose later pass — this run
     * number — was cancelled: drawn as the completed step it was, with the cancelled pass noted.
     */
    cancelledPass?: number;
    /** True when a DYNAMIC step injected this step into the process at runtime (not declared). */
    injected?: boolean;
    /** The DYNAMIC step execution that injected it — provenance, for tooling that traces it back. */
    injectedBy?: string;
    /** Process view, forEach steps: how its iterations stand, and (`items`) each one, in item order. */
    iterations?: {total: number; completed: number; failed: number; active: number; items?: IterationItem[]};
    /** Process view, PROCESS steps: the child run this step started (opened on a double click). */
    childProcessId?: string;
    /** Process view, an inline PROCESS body without forEach: how each body step stands in the child run. */
    body?: Record<string, StepState>;
    /** Process view, looped steps: how many times the step has run (passes of a repeat/loopBack). */
    runs?: number;
}

/** One forEach iteration as the process view sends it (see ProcessGraphProjection). */
interface IterationItem {
    index: number;
    /** Absent while the iteration has not been reached. */
    state?: StepState;
    reason?: string;
    error?: string;
    attempt?: number;
    /** For a forEach over PROCESS: the child run this iteration started. */
    childProcessId?: string;
    /** The iteration's forEach label ("Hab. 101"), when the step declares one. */
    itemLabel?: string;
    /** For a forEach over an inline PROCESS body: how each body step stands in this iteration's run. */
    body?: Record<string, StepState>;
}

interface NodePos { x: number; y: number; }
interface Pt { x: number; y: number; }
/** A node's geometry as center + size — the shape the router works in. */
interface Box { x: number; y: number; w: number; h: number; }

// ── Constants ─────────────────────────────────────────────────────────────────

const NODE_W = 176;
const NODE_H = 60;
const PAD = 60;

/** The minimap's largest box, its distance from the canvas edges, and its collapsed button. */
const MINIMAP_W = 168, MINIMAP_H = 116, MINIMAP_MARGIN = 10, MINIMAP_BUTTON = 30;
const MINIMAP_COLLAPSED_KEY = "ec-graph-minimap-collapsed";

/** The minimap's size for a graph's bounds: the graph scaled to fit {@link MINIMAP_W}×{@link MINIMAP_H}. */
function minimapSize(b: {w: number; h: number}) {
    const scale = Math.min(MINIMAP_W / b.w, MINIMAP_H / b.h);
    return {w: b.w * scale, h: b.h * scale, scale};
}

/** Whether the reader folded the minimap away last time; false when storage cannot be read. */
function readMinimapCollapsed(): boolean {
    try { return window.localStorage.getItem(MINIMAP_COLLAPSED_KEY) === "1"; } catch { return false; }
}

// An expanded forEach (process view, double click): the node opens into a frame with one small card
// per iteration, stacked, fanning out of the frame's left edge and back into its right one — so the
// iterations hang off the same incoming and outgoing edges as the collapsed node.
const EXP_W = 236;
/** Room above the first iteration for the step's title and id. */
const EXP_HEAD = 44;
/** Horizontal room either side of the iteration cards for the fan-in/fan-out lines. */
const EXP_SIDE = 30;
const EXP_PAD_B = 12;
const ITER_H = 24;
const ITER_GAP = 6;
/** More than this and the rest are summarised in one "+N more" row (the Steps tab lists them all). */
const MAX_EXPANDED_ITERATIONS = 20;
/** The glyph an iteration card ends with, by state; a card not reached yet has none. */
const ITERATION_MARKS: Record<string, string> = {
    COMPLETED: "✓", ERROR: "✕", TIMEOUT: "⏱", CANCELLED: "⊘", RUNNING: "…", PENDING: "…",
    WAITING_ON_LOCK: "🔒", REVIEW_REQUIRED: "!",
};

// An expanded inline PROCESS body: one lane per run (per forEach iteration, or the one child run;
// in a definition, the body once), each drawing the body's steps in columns by dependency depth.
const BODY_W = 104;
const BODY_H = 24;
const BODY_COL_GAP = 22;
const BODY_ROW_GAP = 6;
const LANE_HEAD = 24;
const LANE_PAD_X = 10;
const LANE_PAD_B = 9;
const LANE_GAP = 8;
const BODY_LABEL_CHARS = 14;

/** One level up from an inline body being edited: the definition it sits in and how that level was being viewed. */
interface BodyFrame {
    stepId: string;
    wf: WorkflowDefinition;
    positions: Record<string, NodePos>;
    elkPositioned: Set<string>;
    expanded: Set<string>;
    beforeExpansion: {positions: Record<string, NodePos>; elkPositioned: Set<string>} | null;
    zoomK: number;
    panX: number;
    panY: number;
    viewTouched: boolean;
    selectedId: string | null;
    overlayData: Record<string, StepOverlay>;
}

/** A PROCESS step that writes its child in line (`steps:`), rather than naming one. */
function hasInlineBody(step: WorkflowStep): boolean {
    return step.type === "PROCESS" && (step.steps?.length ?? 0) > 0;
}

/** The values of a forEach's `onIterationFailure` (the engine's LoopRules.ON_ITERATION_FAILURE); absent = failFast. */
const ON_ITERATION_FAILURE = ["failFast", "continue", "compensateAll"] as const;

/** What definition-analysis (LoopRules) would say about a forEach's failure policy, or "" when nothing. */
function forEachFailureProblem(fe: ForEachSpec | undefined): string {
    const policy = fe?.onIterationFailure?.trim();
    if (!fe || !policy) return "";
    const known = ON_ITERATION_FAILURE.find(p => p.toLowerCase() === policy.toLowerCase());
    if (!known) return `onIterationFailure '${policy}' is not one of ${ON_ITERATION_FAILURE.join(", ")}.`;
    const completion = fe.completion?.trim();
    if (known === "compensateAll" && completion && completion.toLowerCase() !== "all") {
        return `compensateAll waits for every iteration, which completion '${completion}' would cut short; `
            + "use completion all (the default), or continue / failFast.";
    }
    return "";
}

/** What definition-analysis (BranchCleanupRules) would say about a step's branch-cleanup flags, or "". */
function branchCleanupProblem(step: WorkflowStep): string {
    if (step.compensateLosers === true && !(step.type === "JOIN" && step.joinType === "XOR")) {
        return "compensateLosers is only allowed on a JOIN with joinType XOR.";
    }
    if (step.compensateAbandoned === true && step.type !== "END") {
        return "compensateAbandoned is only allowed on an END.";
    }
    if (step.compensate === true && step.type !== "END") {
        return "compensate is only allowed on an END.";
    }
    if (step.compensate === true && step.compensateAbandoned === true) {
        return "compensate and compensateAbandoned cannot both be set: compensate already undoes every branch.";
    }
    return "";
}

/** The smallest body a PROCESS gets when it is switched to "written in line": a START and an END. */
function starterBody(): WorkflowStep[] {
    return [
        {id: "start", type: "START", name: "Start"} as WorkflowStep,
        {id: "end", type: "END", name: "End", preconditionStepId: "start"} as WorkflowStep,
    ];
}

/** The body's steps placed for a lane: columns by dependency depth, START/END and compensations left out. */
interface BodyLayout {
    nodes: {step: WorkflowStep; col: number; row: number}[];
    edges: {from: string; to: string}[];
    cols: number;
    rows: number;
}

function bodyLayout(steps: WorkflowStep[]): BodyLayout {
    const byId = new Map(steps.map(s => [s.id, s]));
    const comp = compTargets(steps);
    const depth = new Map<string, number>();
    const depthOf = (id: string, seen: Set<string>): number => {
        if (depth.has(id)) return depth.get(id)!;
        if (seen.has(id)) return 0;   // a cycle: cut it, never loop
        seen.add(id);
        const step = byId.get(id);
        const preds = step ? preconditionsOf(step).filter(p => byId.has(p)) : [];
        const d = preds.length === 0 ? 0 : Math.max(...preds.map(p => depthOf(p, seen))) + 1;
        seen.delete(id);
        depth.set(id, d);
        return d;
    };
    const shown = steps.filter(s => s.type !== "START" && s.type !== "END" && !comp.has(s.id));
    const shownIds = new Set(shown.map(s => s.id));
    const levels = [...new Set(shown.map(s => depthOf(s.id, new Set())))].sort((a, b) => a - b);
    const colOf = new Map(levels.map((d, i) => [d, i]));
    const rowsInCol = new Map<number, number>();
    const nodes = shown.map(step => {
        const col = colOf.get(depth.get(step.id)!)!;
        const row = rowsInCol.get(col) ?? 0;
        rowsInCol.set(col, row + 1);
        return {step, col, row};
    });
    const edges = shown.flatMap(s => preconditionsOf(s).filter(p => shownIds.has(p)).map(p => ({from: p, to: s.id})));
    return {nodes, edges, cols: Math.max(1, levels.length), rows: Math.max(1, ...rowsInCol.values())};
}

/** One lane of an expanded inline body: a run of it (live) or the body as declared (not live). */
interface BodyLane {
    key: string;
    title: string;
    live: boolean;
    state?: StepState;
    childProcessId?: string;
    index?: number;
    states: Record<string, StepState>;
    tip: string;
}

/** What an expanded node draws: iteration cards (a forEach over anything else) or body lanes. */
type ExpandedView =
    | {kind: "cards"; items: IterationItem[]; hidden: number}
    | {kind: "lanes"; lanes: BodyLane[]; hidden: number; body: BodyLayout};

/** A lane's box for a body laid out as `body`. */
function laneSize(body: BodyLayout): {w: number; h: number} {
    return {
        w: body.cols * BODY_W + (body.cols - 1) * BODY_COL_GAP + 2 * LANE_PAD_X,
        h: LANE_HEAD + body.rows * BODY_H + (body.rows - 1) * BODY_ROW_GAP + LANE_PAD_B,
    };
}

/** The hover text of one iteration: its name, why it is where it is, and what a double click does. */
function iterationTip(item: IterationItem): string {
    return [item.itemLabel ? `${item.itemLabel} (item ${item.index})` : `item ${item.index}`, item.reason,
        item.error && item.error !== item.reason ? item.error : "",
        item.attempt ? `attempt ${item.attempt + 1}` : "",
        item.childProcessId ? "Double-click to open its child process" : ""].filter(Boolean).join("\n");
}

export const STEP_TYPES: StepType[] = [
    "START", "ACTION", "USER_TASK", "RULE", "TIMER",
    "WAIT_FOR_MESSAGE", "SEND_MESSAGE", "FORK", "JOIN", "CHOICE", "PROCESS", "END", "DYNAMIC",
    "LOCK", "UNLOCK", "REPLY", "PUBLISH_EVENT", "HTTP_CALL", "LLM_CALL", "TRANSFORM", "CONTINUE_AS_NEW", "AGENT",
];

/**
 * Per-type visual identity — fill, stroke and a corner glyph — echoing modux's workflow
 * palette. Type colours are intentionally literal (like modux's view adapters); the canvas,
 * text and edges use the themeable `--ec-*` custom properties instead so the component dresses
 * like its host (light / Lumo dark).
 */
/**
 * The theme the page around `el` declares: true = dark, false = light, null = none declared.
 * The nearest `theme` attribute up the tree (crossing shadow roots) with a `dark` or `light`
 * token wins; `light-dark` and other tokens do not count as a declaration.
 */
export function hostThemeOf(el: Element): boolean | null {
    let node: Node | null = el.parentNode ?? null;
    while (node) {
        if (node instanceof Element) {
            const tokens = (node.getAttribute("theme") ?? "").split(/\s+/);
            if (tokens.includes("dark")) return true;
            if (tokens.includes("light")) return false;
        }
        node = node.parentNode ?? ((node as ShadowRoot).host ?? null);
    }
    return null;
}

interface NodeStyle { fill: string; stroke: string; symbol: string; dashed?: boolean; }
const NODE_STYLE: Record<StepType, NodeStyle> = {
    // BPMN events: start = thin green circle, end = thick red circle.
    START:            {fill: "#f0fdf4", stroke: "#16a34a", symbol: "flow"},
    ACTION:           {fill: "#ffffff", stroke: "#6d28d9", symbol: "process"},
    USER_TASK:        {fill: "#fef9c3", stroke: "#ca8a04", symbol: "person"},
    RULE:             {fill: "#ffffff", stroke: "#4f46e5", symbol: "operation"},
    TIMER:            {fill: "#ffffff", stroke: "#d97706", symbol: "clock"},
    WAIT_FOR_MESSAGE: {fill: "#ffffff", stroke: "#0891b2", symbol: "event"},
    SEND_MESSAGE:     {fill: "#ffffff", stroke: "#0891b2", symbol: "flow"},
    // BPMN parallel gateways: amber diamonds with a "+". CHOICE is the exclusive split gateway
    // (an "×"), the split counterpart of the XOR join.
    FORK:             {fill: "#fffbeb", stroke: "#b45309", symbol: "flow"},
    JOIN:             {fill: "#fffbeb", stroke: "#b45309", symbol: "flow"},
    CHOICE:           {fill: "#fffbeb", stroke: "#b45309", symbol: "flow"},
    PROCESS:          {fill: "#eef2ff", stroke: "#4f46e5", symbol: "component"},
    END:              {fill: "#fef2f2", stroke: "#dc2626", symbol: "event"},
    // A generator step: its worker may inject new steps into the running process. Teal task node
    // with a spark glyph, distinct from the ACTION/RULE indigos so "this one grows the graph" reads
    // at a glance.
    DYNAMIC:          {fill: "#ecfeff", stroke: "#0d9488", symbol: "spark"},
    // Serialization locks: slate task nodes with a padlock glyph, so "this stretch runs one process
    // at a time" reads at a glance. LOCK takes the key, UNLOCK releases it.
    LOCK:             {fill: "#f8fafc", stroke: "#475569", symbol: "lock"},
    UNLOCK:           {fill: "#f8fafc", stroke: "#475569", symbol: "unlock"},
    // The answer to a synchronous caller: an emerald task node with a "reply" arrow, so where the
    // caller gets its response — at the end, or early while the saga carries on — reads at a glance.
    REPLY:            {fill: "#ecfdf5", stroke: "#059669", symbol: "reply"},
    // Engine-side integrations: a domain event broadcast out (sky), an HTTP call out (blue).
    PUBLISH_EVENT:    {fill: "#f0f9ff", stroke: "#0284c7", symbol: "broadcast"},
    HTTP_CALL:        {fill: "#eff6ff", stroke: "#2563eb", symbol: "globe"},
    AGENT:            {fill: "#f5f3ff", stroke: "#7c3aed", symbol: "robot"},
    // A language model asked a question: violet, with a sparkle — a colour no other step uses.
    LLM_CALL:         {fill: "#f5f3ff", stroke: "#7c3aed", symbol: "sparkle"},
    // Ends this run and starts the next one of the chain: rose, with a restart arrow, drawn with the
    // heavy border of an END — it is an end, followed by a fresh beginning.
    CONTINUE_AS_NEW:  {fill: "#fdf2f8", stroke: "#db2777", symbol: "restart"},
    // Data shaped in place, no worker: amber, with a "transform" glyph (curly braces around an arrow).
    TRANSFORM:        {fill: "#fffbeb", stroke: "#d97706", symbol: "transform"},
};
/**
 * The paint properties written onto each element when the graph is exported as a standalone SVG.
 *
 * <p>Deliberately paint only. `display` and `visibility` are left out: inside `<defs>` a browser
 * can report values that are correct for an element that is never drawn directly and wrong for one
 * referenced by a marker, and baking those in would empty the arrowheads. Transitions and
 * animations are left out too — a file is a still.
 */
const EXPORT_PAINT_PROPS = [
    "fill", "fill-opacity", "fill-rule",
    "stroke", "stroke-opacity", "stroke-width", "stroke-dasharray", "stroke-dashoffset",
    "stroke-linecap", "stroke-linejoin", "stroke-miterlimit",
    "opacity", "color", "paint-order",
    "font-family", "font-size", "font-weight", "font-style", "letter-spacing",
    "text-anchor", "dominant-baseline", "alignment-baseline",
    "filter", "marker-start", "marker-mid", "marker-end",
];

/** A node shows this many characters of its name; the hover card has the rest. */
const NODE_LABEL_CHARS = 22;
/** Where a task card's title starts… */
const TITLE_X = 14;
/** …and how far it keeps from the first thing in the card's top-right corner (the type glyph, the code badge). */
const TITLE_GAP = 6;

let measureCtx: CanvasRenderingContext2D | null | undefined;
const measuredWidths = new Map<string, number>();

/** How wide {@code text} draws in {@code font}; an estimate where there is no canvas to ask. */
function textWidth(text: string, font: string): number {
    const key = font + "\u0000" + text;
    const known = measuredWidths.get(key);
    if (known !== undefined) return known;
    if (measureCtx === undefined) {
        try { measureCtx = document.createElement("canvas").getContext("2d"); } catch { measureCtx = null; }
    }
    let width = text.length * 7.6;
    if (measureCtx) {
        measureCtx.font = font;
        width = measureCtx.measureText(text).width;
    }
    if (measuredWidths.size > 5000) measuredWidths.clear();
    measuredWidths.set(key, width);
    return width;
}

/**
 * A name as it fits in {@code maxWidth}: at most {@link NODE_LABEL_CHARS} characters, and fewer —
 * ending in "…" — when those would draw wider than the room. Counting characters alone let a
 * 21- or 22-character name in a wide face run under the glyph and badges in the card's corner.
 */
export function fitTitle(name: string, maxWidth: number, measure: (text: string) => number): string {
    const cut = (n: number) => n >= name.length ? name : name.slice(0, n - 1).trimEnd() + "…";
    let keep = Math.min(name.length, NODE_LABEL_CHARS);
    let label = cut(keep);
    while (keep > 2 && measure(label) > maxWidth) label = cut(--keep);
    return label;
}
/** …and this many of the caption above a task card. */
const NODE_BADGE_CHARS = 26;

/**
 * Classes that say what the pointer is doing rather than what the graph is: selection, the
 * drop-target and source of a line being drawn, the token animation's transient dim / active /
 * failure shake, and the sticky focus dimming. The export takes them off before reading styles.
 */
const EXPORT_STRIP_CLASSES = ["sel", "link-source", "link-target", "dim", "active", "err", "focus-dim"];

/**
 * A computed colour as every SVG viewer reads it. Chromium serialises a resolved color-mix() as
 * {@code color(srgb r g b / a)}, which browsers understand and Inkscape, librsvg and most office
 * suites do not; rgb()/rgba() they all do.
 */
function plainColours(v: string): string {
    return v.replace(/color\(srgb\s+([\d.e+-]+)\s+([\d.e+-]+)\s+([\d.e+-]+)(?:\s*\/\s*([\d.e+-]+%?))?\s*\)/g,
        (_m, r, g, b, a) => {
            const c = (x: string) => Math.round(Math.max(0, Math.min(1, Number(x))) * 255);
            if (a === undefined) return `rgb(${c(r)}, ${c(g)}, ${c(b)})`;
            const alpha = a.endsWith("%") ? Number(a.slice(0, -1)) / 100 : Number(a);
            return alpha >= 1 ? `rgb(${c(r)}, ${c(g)}, ${c(b)})` : `rgba(${c(r)}, ${c(g)}, ${c(b)}, ${+alpha.toFixed(3)})`;
        });
}

const DEFAULT_STYLE: NodeStyle = {fill: "#ffffff", stroke: "#94a3b8", symbol: "process"};
const styleOf = (t: StepType): NodeStyle => NODE_STYLE[t] ?? DEFAULT_STYLE;

/** BPMN events (START/END) and gateways (FORK/JOIN) are compact squares; the rest are tasks. */
const EVENT_SIZE = 56;
function isEventType(t: StepType): boolean { return t === "START" || t === "END"; }
function isGatewayType(t: StepType): boolean { return t === "FORK" || t === "JOIN" || t === "CHOICE"; }
/**
 * Task steps: the ones that do work and can sit PENDING/RUNNING — a worker task, a human task, a
 * rule, a message wait, a child process, a generator. Only these can declare a **compensation** (a
 * completed one has an effect worth undoing) or an **on-timeout** route (only they can time out).
 * Control-flow steps (START/FORK/JOIN/CHOICE/END/TIMER) complete instantly and have neither.
 */
function isTaskStepType(t: StepType): boolean {
    return t === "ACTION" || t === "USER_TASK" || t === "RULE"
        || t === "WAIT_FOR_MESSAGE" || t === "PROCESS" || t === "DYNAMIC" || t === "HTTP_CALL"
        || t === "LLM_CALL" || t === "AGENT";
}
/** Steps that may carry a `loopBack` — every one but START, END, REPLY and CONTINUE_AS_NEW (the panel's rule). */
function canLoopBackFrom(t: StepType): boolean {
    return t !== "START" && t !== "END" && t !== "REPLY" && t !== "CONTINUE_AS_NEW";
}
/** Whether a link of this kind may start at a step of this type: the rules the modifier drags apply. */
function canStartLink(kind: LinkKind, t: StepType): boolean {
    if (kind === "compensation" || kind === "timeout") return isTaskStepType(t);
    if (kind === "loop") return canLoopBackFrom(t);
    return true;
}
/** The palette's relations: what each draws, its shortcut, and which steps it may start from. */
const RELATIONS: {kind: LinkKind; label: string; shortcut: string; from: string}[] = [
    {kind: "precondition", label: "Sequence", shortcut: "Shift+drag from a node", from: "any step"},
    {kind: "compensation", label: "Compensation", shortcut: "Alt+drag from a node", from: "a task step"},
    {kind: "timeout", label: "On timeout", shortcut: "Shift+Alt+drag from a node", from: "a task step"},
    {kind: "loop", label: "Loop back", shortcut: "'Loop back to' in the step's panel", from: "any step but START, END, REPLY and CONTINUE_AS_NEW"},
];
function relationOf(kind: LinkKind) { return RELATIONS.find(r => r.kind === kind)!; }

/**
 * The palette's step sections, in the order they are shown: every type of {@link STEP_TYPES}
 * appears in exactly one. The relations follow as a section of their own ("relations").
 */
export const PALETTE_SECTIONS: {id: string; label: string; types: StepType[]}[] = [
    {id: "flow", label: "Flow", types: ["START", "END", "REPLY", "CONTINUE_AS_NEW"]},
    {id: "work", label: "Work", types: ["ACTION", "RULE", "TRANSFORM"]},
    {id: "people-ai", label: "People & AI", types: ["USER_TASK", "LLM_CALL", "AGENT"]},
    {id: "decisions", label: "Decisions & branches", types: ["CHOICE", "FORK", "JOIN"]},
    {id: "waiting", label: "Waiting & time", types: ["TIMER", "WAIT_FOR_MESSAGE"]},
    {id: "integrations", label: "Integrations & messages", types: ["HTTP_CALL", "SEND_MESSAGE", "PUBLISH_EVENT"]},
    {id: "composition", label: "Composition", types: ["PROCESS", "DYNAMIC"]},
    {id: "concurrency", label: "Concurrency", types: ["LOCK", "UNLOCK"]},
];
export const RELATIONS_SECTION = {id: "relations", label: "Relations"};
const PALETTE_COLLAPSED_KEY = "ec-graph-palette-collapsed";
/** The properties panel's width, as the user last dragged it, remembered across editors. */
const PROPERTIES_WIDTH_KEY = "ec-graph-properties-width";
/** Wide enough for an Input/Output row (name, value, variable picker) to read without cutting either off. */
export const PROPERTIES_DEFAULT_WIDTH = 360;
export const PROPERTIES_MIN_WIDTH = 260;
export const PROPERTIES_MAX_WIDTH = 720;

/**
 * A properties-panel width the workspace can hold: within [PROPERTIES_MIN_WIDTH, PROPERTIES_MAX_WIDTH] and never more
 * than 70% of the workspace, so the canvas keeps room; a value that is not a number gives the default.
 */
export function clampPropertiesWidth(width: number, workspaceWidth?: number): number {
    if (!Number.isFinite(width)) return PROPERTIES_DEFAULT_WIDTH;
    const room = workspaceWidth && workspaceWidth > 0 ? Math.max(PROPERTIES_MIN_WIDTH, Math.floor(workspaceWidth * 0.7)) : PROPERTIES_MAX_WIDTH;
    return Math.round(Math.max(PROPERTIES_MIN_WIDTH, Math.min(width, PROPERTIES_MAX_WIDTH, room)));
}

/** The canvas never gets narrower than this beside a docked properties panel: room to see and drop on a graph. */
export const CANVAS_MIN_WIDTH = 240;
/** The palette's width in a workspace this wide (its CSS: 252px, 132px in a container of 560px or less). */
export function paletteWidthFor(workspaceWidth: number): number {
    return workspaceWidth > 0 && workspaceWidth <= 560 ? 132 : 252;
}

/**
 * Where the properties panel goes in a workspace this wide. Docked beside the canvas while the canvas keeps at least
 * {@link CANVAS_MIN_WIDTH} (the panel narrower than asked if need be, never under {@link PROPERTIES_MIN_WIDTH}); in a
 * pane too narrow for both — an IDE split, a narrow webview — it floats over the canvas instead, starting folded to a
 * tab, so the canvas keeps its whole width. It used to take the room and leave the canvas at zero width.
 */
export function propertiesPlacement(workspaceWidth: number, paletteWidth: number, panelWidth: number):
        {mode: "docked" | "overlay"; width: number} {
    if (!(workspaceWidth > 0)) return {mode: "docked", width: panelWidth};
    const room = workspaceWidth - paletteWidth - CANVAS_MIN_WIDTH;
    if (room >= PROPERTIES_MIN_WIDTH) return {mode: "docked", width: Math.min(panelWidth, room)};
    return {mode: "overlay", width: Math.max(160, Math.min(panelWidth, workspaceWidth - paletteWidth - 32))};
}

function storedPropertiesWidth(): number {
    try {
        const raw = window.localStorage.getItem(PROPERTIES_WIDTH_KEY);
        return raw ? clampPropertiesWidth(Number(raw)) : PROPERTIES_DEFAULT_WIDTH;
    } catch { return PROPERTIES_DEFAULT_WIDTH; }
}

/**
 * Words a palette search also finds each item by, besides its label and type id — what an author
 * might type for it, in English and Spanish. Matched without case or accents.
 */
const PALETTE_KEYWORDS: Record<StepType | LinkKind, string[]> = {
    START: ["begin", "trigger", "entry", "inicio", "empezar", "comienzo", "arranque"],
    END: ["finish", "stop", "done", "exit", "fin", "final", "terminar", "acabar"],
    REPLY: ["respond", "response", "answer", "return", "sync", "responder", "respuesta", "devolver"],
    CONTINUE_AS_NEW: ["restart", "chain", "next run", "reiniciar", "continuar", "encadenar"],
    ACTION: ["task", "worker", "job", "do", "execute", "service", "tarea", "accion", "ejecutar", "trabajo"],
    RULE: ["business rule", "dmn", "evaluate", "regla", "evaluar"],
    TRANSFORM: ["map", "mapping", "data", "jexl", "assign", "set", "variables", "datos", "mapear", "transformar", "asignar"],
    USER_TASK: ["human", "person", "approve", "approval", "form", "review", "manual", "persona", "humano", "aprobar", "aprobacion", "formulario", "revisar"],
    LLM_CALL: ["ai", "llm", "gpt", "prompt", "model", "chat", "ia", "modelo", "llamada", "pregunta"],
    AGENT: ["ai", "agent", "tools", "assistant", "ia", "agente", "asistente", "herramientas"],
    CHOICE: ["decision", "decide", "if", "else", "condition", "branch", "switch", "gateway", "xor", "decidir", "si", "condicion", "rama"],
    FORK: ["parallel", "split", "branch", "concurrent", "and", "paralelo", "dividir", "rama", "bifurcar"],
    JOIN: ["merge", "sync", "synchronize", "gather", "wait all", "unir", "juntar", "sincronizar", "esperar"],
    TIMER: ["wait", "delay", "sleep", "pause", "schedule", "cron", "time", "esperar", "espera", "retraso", "pausa", "tiempo", "temporizador"],
    WAIT_FOR_MESSAGE: ["wait", "event", "message", "receive", "callback", "signal", "esperar", "mensaje", "evento", "recibir"],
    HTTP_CALL: ["rest", "api", "http", "request", "webhook", "url", "connector", "email", "sms", "slack", "llamada", "peticion", "conector"],
    SEND_MESSAGE: ["message", "send", "notify", "emit", "kafka", "enviar", "mensaje", "notificar"],
    PUBLISH_EVENT: ["event", "publish", "broadcast", "notify", "kafka", "publicar", "evento", "notificar"],
    PROCESS: ["subprocess", "sub-process", "child", "call", "workflow", "foreach", "loop", "subproceso", "hijo", "proceso", "llamada"],
    DYNAMIC: ["generate", "generator", "inject", "dynamic", "generar", "dinamico", "inyectar"],
    LOCK: ["mutex", "serialize", "lock", "exclusive", "bloquear", "bloqueo", "cerrojo"],
    UNLOCK: ["release", "unlock", "lock", "liberar", "desbloquear"],
    precondition: ["link", "arrow", "connect", "next", "then", "edge", "enlace", "flecha", "conectar", "secuencia", "siguiente"],
    compensation: ["undo", "rollback", "saga", "revert", "compensate", "deshacer", "compensar", "revertir"],
    timeout: ["timeout", "deadline", "expire", "late", "caducar", "plazo", "vencimiento"],
    loop: ["loop", "retry", "repeat", "again", "while", "bucle", "repetir", "reintentar", "volver"],
};

/** Lower case, accents off: how palette labels, keywords and the query are compared. */
export function foldForSearch(s: string): string {
    return s.normalize("NFD").replace(/[̀-ͯ]/g, "").toLowerCase();
}

/**
 * Whether a palette item matches a search: every word of the query starts a word of its label, of
 * its type id (whole, or a part between underscores) or of one of its keywords. Prefixes, not
 * substrings, so "if" does not find "notify". An empty query matches everything.
 */
export function paletteItemMatches(query: string, id: StepType | LinkKind, label: string): boolean {
    const words = foldForSearch(query).split(/\s+/).filter(Boolean);
    if (!words.length) return true;
    const tokens = foldForSearch([label, id, ...(PALETTE_KEYWORDS[id] ?? [])].join(" "))
        .split(/[^a-z0-9_&-]+/).filter(Boolean);
    const all = [...tokens, ...tokens.flatMap(t => t.split(/[_-]/))];
    return words.every(w => all.some(t => t.startsWith(w)));
}

/** The sections the reader folded away last time; none when storage cannot be read. */
function readPaletteCollapsed(): Set<string> {
    try {
        const raw = JSON.parse(window.localStorage.getItem(PALETTE_COLLAPSED_KEY) ?? "[]");
        return new Set(Array.isArray(raw) ? raw.filter((x: unknown) => typeof x === "string") : []);
    } catch { return new Set(); }
}

/** A timeout in ms as a short human string: 30000 → "30s", 90000 → "1m 30s", 120000 → "2m". */
function formatTimeout(ms: number): string {
    if (!ms || ms <= 0) return "—";
    if (ms < 60000) return `${Math.round(ms / 1000)}s`;
    if (ms >= 3600000) {
        const hrs = Math.floor(ms / 3600000), mins = Math.round((ms % 3600000) / 60000);
        return mins ? `${hrs}h ${mins}m` : `${hrs}h`;
    }
    const m = Math.floor(ms / 60000), s = Math.round((ms % 60000) / 1000);
    return s ? `${m}m ${s}s` : `${m}m`;
}
/** A TIMER's duration as its card shows it: one in ms reads as a time (600000 → "10m"), an ISO-8601 one as written. */
function describeDuration(duration: number | string): string {
    const text = String(duration);
    if (!/^\d+$/.test(text)) return text;
    const ms = Number(text);
    if (ms < 1000) return `${ms}ms`;
    return ms < 60000 ? `${ms / 1000}s` : formatTimeout(ms);
}
/** The on-timeout edge's chip: "⏱ timeout 30s", or "⏱ timeout · deadline" for a step bounded by a moment. */
function timeoutChipText(timeoutMs: number, deadline: boolean): string {
    return "⏱ timeout" + (timeoutMs > 0 ? " " + formatTimeout(timeoutMs) : deadline ? " · deadline" : "");
}
function timeoutChipSize(text: string): {w: number; h: number} {
    return {w: Math.max(34, text.length * 6.3 + 20), h: 19};
}
function sizeOf(t: StepType): {w: number; h: number} {
    return (isEventType(t) || isGatewayType(t)) ? {w: EVENT_SIZE, h: EVENT_SIZE} : {w: NODE_W, h: NODE_H};
}

/**
 * ArchiMate-inspired glyphs (ported from modux), each fitting a 12×12 box, stroke-only — drawn
 * in the node's top-right corner in the node's own stroke colour.
 */
const SYMBOLS: Record<string, ReturnType<typeof svg>> = {
    flow:      svg`<path d="M0.5 6 H8"/><path d="M5.5 2.5 L9.5 6 L5.5 9.5"/>`,
    process:   svg`<path d="M0.5 3 H7 V0.8 L11.5 6 L7 11.2 V9 H0.5 Z"/>`,
    person:    svg`<circle cx="6" cy="3.2" r="2.4"/><path d="M1.5 11.5 C1.5 7.6, 10.5 7.6, 10.5 11.5"/>`,
    operation: svg`<circle cx="6" cy="6" r="2.4"/><path d="M6 0.8 V2.6 M6 9.4 V11.2 M0.8 6 H2.6 M9.4 6 H11.2" stroke-linecap="round"/>`,
    clock:     svg`<circle cx="6" cy="6" r="4.4"/><path d="M6 3.4 L6 6 L7.9 7.4" stroke-linecap="round"/>`,
    event:     svg`<circle cx="6" cy="6" r="5"/><circle cx="6" cy="6" r="2.6"/>`,
    component: svg`<rect x="3.5" y="0.5" width="8" height="11" rx="1"/><rect x="0.5" y="2.5" width="6" height="2.6"/><rect x="0.5" y="6.9" width="6" height="2.6"/>`,
    // A lightning spark — the generator step that grows the graph at runtime.
    spark:     svg`<path d="M6.5 0.5 L2 6.5 H5.5 L4.5 11.5 L9.5 5 H6 Z"/>`,
    // An AI agent: the same 12×12 stroke glyph style as the other task icons.
    robot:     svg`<rect x="2" y="3.5" width="8" height="7" rx="1.5"/>
                   <path d="M6 3.5 V1.5 M0.5 5.5 V8.5 M11.5 5.5 V8.5 M4.5 8.5 H7.5" stroke-linecap="round"/>
                   <circle cx="6" cy="1" r="0.5"/><circle cx="4.2" cy="6" r="0.6"/><circle cx="7.8" cy="6" r="0.6"/>`,
    // A padlock (shackle closed) for LOCK; the same body with an open shackle for UNLOCK.
    lock:      svg`<rect x="2" y="5.5" width="8" height="6" rx="1"/><path d="M3.5 5.5 V3.6 Q3.5 1.2 6 1.2 Q8.5 1.2 8.5 3.6 V5.5"/>`,
    unlock:    svg`<rect x="2" y="5.5" width="8" height="6" rx="1"/><path d="M3.5 5.5 V3.6 Q3.5 1.2 6 1.2 Q8.5 1.2 8.5 3.6" />`,
    // A curved "reply" arrow, bending back towards the caller.
    reply:     svg`<path d="M11 10.5 V8 Q11 4.5 7.5 4.5 H1.5"/><path d="M4.5 1.5 L1.5 4.5 L4.5 7.5"/>`,
    // Waves going out from a point — an event broadcast to whoever listens.
    broadcast: svg`<circle cx="3" cy="6" r="1.2"/><path d="M5.5 3.5 Q7 6 5.5 8.5"/><path d="M8 1.8 Q10.5 6 8 10.2"/>`,
    // A globe — a call out over the network.
    globe:     svg`<circle cx="6" cy="6" r="5"/><path d="M1 6 H11"/><path d="M6 1 Q9 6 6 11 Q3 6 6 1"/>`,
    // A four-pointed sparkle with a small companion — a language model asked a question.
    sparkle:   svg`<path d="M5 1 Q5.6 4.4 9 5 Q5.6 5.6 5 9 Q4.4 5.6 1 5 Q4.4 4.4 5 1 Z"/><path d="M9.5 8 Q9.7 9.3 11 9.5 Q9.7 9.7 9.5 11 Q9.3 9.7 8 9.5 Q9.3 9.3 9.5 8 Z"/>`,
    // A robot head with an antenna — a model that acts, through tools.
    // A circular arrow coming back on itself — the run ends and starts again (CONTINUE_AS_NEW).
    restart:   svg`<path d="M10.2 4.2 A4.6 4.6 0 1 0 10.6 7.6"/><path d="M10.6 1.2 V4.4 H7.4"/>`,
    // Curly braces around an arrow — data reshaped in place (TRANSFORM).
    transform: svg`<path d="M3 1 Q1.5 1 1.5 2.5 V4.5 Q1.5 6 0.5 6 Q1.5 6 1.5 7.5 V9.5 Q1.5 11 3 11"/>
                   <path d="M9 1 Q10.5 1 10.5 2.5 V4.5 Q10.5 6 11.5 6 Q10.5 6 10.5 7.5 V9.5 Q10.5 11 9 11"/>
                   <path d="M3.8 6 H8.2 M6.6 4.4 L8.2 6 L6.6 7.6" stroke-linecap="round"/>`,
};

/**
 * A 22×22 icon of a step type as it appears on the canvas — the same shape (event circle, gateway
 * diamond, or task card) in the type's own colours, with its glyph. Used in the palette so each
 * item reads as the node it drops.
 */
function paletteIcon(t: StepType) {
    const st = styleOf(t);
    if (isEventType(t)) {
        return svg`<svg class="palette-icon" viewBox="0 0 22 22" width="22" height="22" aria-hidden="true">
            <circle cx="11" cy="11" r="8.5" fill="${st.fill}" stroke="${st.stroke}"
                    stroke-width="${t === "END" ? 2.6 : 1.6}"/>
        </svg>`;
    }
    if (isGatewayType(t)) {
        const exclusive = t === "CHOICE";
        const glyph = exclusive
            ? svg`<path d="M7,7 L15,15 M15,7 L7,15" stroke="${st.stroke}" stroke-width="1.7" stroke-linecap="round"/>`
            : svg`<path d="M5.5,11 H16.5 M11,5.5 V16.5" stroke="${st.stroke}" stroke-width="1.7" stroke-linecap="round"/>`;
        return svg`<svg class="palette-icon" viewBox="0 0 22 22" width="22" height="22" aria-hidden="true">
            <polygon points="11,2 20,11 11,20 2,11" fill="${st.fill}" stroke="${st.stroke}" stroke-width="1.5"/>
            ${glyph}
        </svg>`;
    }
    return svg`<svg class="palette-icon" viewBox="0 0 22 22" width="22" height="22" aria-hidden="true">
        <rect x="1.5" y="4.5" width="19" height="13" rx="3.2" fill="${st.fill}" stroke="${st.stroke}"
              stroke-width="${t === "CONTINUE_AS_NEW" ? 2.4 : 1.5}" stroke-dasharray="${st.dashed ? "3 2" : "0"}"/>
        <g transform="translate(5, 5)" fill="none" stroke="${st.stroke}" stroke-width="1.2"
           stroke-linejoin="round">${SYMBOLS[st.symbol] ?? svg``}</g>
    </svg>`;
}

/**
 * A 22×22 icon of a relation, drawn like the edge it creates on the canvas: the sequence line in
 * the edge colour, compensation red dashes, on-timeout amber dash-dot, the loop violet dashes
 * bending back.
 */
function relationIcon(kind: LinkKind) {
    const look = kind === "compensation" ? {stroke: "#dc2626", dash: "3 2.5"}
        : kind === "timeout" ? {stroke: "#d97706", dash: "4 1.6 1 1.6"}
        : kind === "loop" ? {stroke: "#7c3aed", dash: "2.6 2"}
        : {stroke: "var(--ec-edge)", dash: "0"};
    const line = kind === "loop"
        ? svg`<path d="M18 16 Q18 7 11 7 H7" fill="none" stroke="${look.stroke}" stroke-width="1.6" stroke-dasharray="${look.dash}"/>
              <path d="M8 3.5 L2.5 7 L8 10.5 Z" style="fill:${look.stroke}"/>`
        : svg`<path d="M2 11 H15" fill="none" stroke="${look.stroke}" stroke-width="1.6" stroke-dasharray="${look.dash}"/>
              <path d="M14 7.5 L20 11 L14 14.5 Z" style="fill:${look.stroke}"/>`;
    return svg`<svg class="palette-icon" viewBox="0 0 22 22" width="22" height="22" aria-hidden="true">${line}</svg>`;
}

/** Short caption shown above each node — the step's salient reference, modux-style. */
function badgeOf(step: WorkflowStep): string {
    switch (step.type) {
        case "ACTION": return step.task ? "▶ " + step.task + (step.topic ? " → " + step.topic : "")
            : step.topic ? "→ " + step.topic : "ACTION";
        case "USER_TASK": return "👤 " + (step.formId || "form");
        case "RULE": return "ƒ " + (step.ruleId || "rule");
        case "WAIT_FOR_MESSAGE": return step.onEvent ? "⚡ " + describeEventSource(step.onEvent)
            : "✉ " + (step.messageName || "message");
        case "SEND_MESSAGE": return "✉→ " + (step.messageName || "message");
        case "FORK": return "⑃ FORK";
        case "JOIN": return step.joinType === "XOR" ? "⨝ JOIN (XOR)" : "⨝ JOIN";
        case "CHOICE": return "◇ CHOICE";
        case "LOCK": return "🔒 " + lockLabel(step);
        case "UNLOCK": return "🔓 " + lockLabel(step);
        case "PROCESS": return "⚙ " + (hasInlineBody(step) ? "inline · " + step.steps!.length + " steps"
            : (step.childWorkflowDefinitionId || "subprocess"));
        case "DYNAMIC": return "⚡ " + (step.topic ? "→ " + step.topic : "DYNAMIC");
        case "REPLY": return "↩ " + (step.replyVariables && step.replyVariables.length
            ? step.replyVariables.join(", ") : step.replyExpression ? "expression"
            : step.replyTemplate !== undefined && step.replyTemplate !== null ? "template" : "REPLY");
        case "PUBLISH_EVENT": return "📣 " + (step.event?.destination || "event")
            + (step.awaitReply ? " " + describeAwaitReply(step.awaitReply) : "");
        case "HTTP_CALL": return (step.http?.operation
                ? "⧉ " + (step.http.operationTitle || step.http.operation)
                : (step.http?.method || "GET") + " " + (step.http?.connection || step.http?.url || "http"))
            + (step.awaitReply ? " " + describeAwaitReply(step.awaitReply) : "");
        case "LLM_CALL": return "✦ " + (step.llm?.connection || "llm") + (step.llm?.model ? " · " + step.llm.model : "");
        case "CONTINUE_AS_NEW": return "↻ " + (step.continueAsNew?.version === "latest" ? "latest" : "same version");
        case "TRANSFORM": return "{ } " + describeTransform(step);
        case "AGENT": return step.agent?.ref || "Select agent";
        case "TIMER": return "⏱ " + (step.until ? describeMoment(step.until)
            : step.untilVariable ? "until " + step.untilVariable
            : step.duration ? describeDuration(step.duration) : "TIMER");
        default: return step.type; // START, END
    }
}

/** "total, title − raw" — what a TRANSFORM writes and removes. */
function describeTransform(step: WorkflowStep): string {
    const written = step.set ? Object.keys(step.set) : [];
    const removed = step.unset ?? [];
    const shown = written.length > 3 ? written.slice(0, 3).join(", ") + " +" + (written.length - 3) : written.join(", ");
    return (shown || "TRANSFORM") + (removed.length ? " − " + removed.join(", ") : "");
}

/** "booking:bookingId" — the lock a LOCK/UNLOCK step names. */
function lockLabel(step: WorkflowStep): string {
    if (!step.lockName && !step.lockKey) return step.type;
    return (step.lockName || "lock") + (step.lockKey ? ":" + step.lockKey : "");
}

// ── Edge routing (ported from modux) ───────────────────────────────────────────

/** Point on the border of `box` along the line from its center towards (tx, ty). */
function borderTowards(box: Box, tx: number, ty: number): Pt {
    const dx = tx - box.x, dy = ty - box.y;
    if (dx === 0 && dy === 0) return {x: box.x, y: box.y};
    const scale = 1 / Math.max(Math.abs(dx) / (box.w / 2), Math.abs(dy) / (box.h / 2));
    return {x: box.x + dx * scale, y: box.y + dy * scale};
}

function straightRoute(a: Box, b: Box, spread: number): Pt[] {
    let p0 = borderTowards(a, b.x, b.y);
    let p1 = borderTowards(b, a.x, a.y);
    if (spread !== 0) {
        const len = Math.hypot(p1.x - p0.x, p1.y - p0.y) || 1;
        const nx = (-(p1.y - p0.y) / len) * spread;
        const ny = ((p1.x - p0.x) / len) * spread;
        p0 = {x: p0.x + nx, y: p0.y + ny};
        p1 = {x: p1.x + nx, y: p1.y + ny};
    }
    return [p0, p1];
}

/** Orthogonal route between two node boxes; `spread` separates edges sharing a node pair. */
function orthogonalRoute(a: Box, b: Box, spread = 0): Pt[] {
    const dx = b.x - a.x, dy = b.y - a.y, EPS = 0.5;
    if (Math.abs(dx) <= EPS || Math.abs(dy) <= EPS) return straightRoute(a, b, spread);
    const gapX = dx > 0 ? b.x - b.w / 2 - (a.x + a.w / 2) : a.x - a.w / 2 - (b.x + b.w / 2);
    const gapY = dy > 0 ? b.y - b.h / 2 - (a.y + a.h / 2) : a.y - a.h / 2 - (b.y + b.h / 2);
    const horizontalPreferred = Math.abs(dx) >= Math.abs(dy);
    const horizontal = () => {
        const p0 = {x: a.x + (Math.sign(dx) * a.w) / 2, y: a.y + spread};
        const p1 = {x: b.x - (Math.sign(dx) * b.w) / 2, y: b.y + spread};
        const midX = (p0.x + p1.x) / 2 + spread;
        return [p0, {x: midX, y: p0.y}, {x: midX, y: p1.y}, p1];
    };
    const vertical = () => {
        const p0 = {x: a.x + spread, y: a.y + (Math.sign(dy) * a.h) / 2};
        const p1 = {x: b.x + spread, y: b.y - (Math.sign(dy) * b.h) / 2};
        const midY = (p0.y + p1.y) / 2 + spread;
        return [p0, {x: p0.x, y: midY}, {x: p1.x, y: midY}, p1];
    };
    if (gapX >= 0 && (horizontalPreferred || gapY < 0)) return horizontal();
    if (gapY >= 0) return vertical();
    if (gapX >= 0) return horizontal();
    return straightRoute(a, b, spread);
}

/** Does the segment a→b clip the axis-aligned box (centre + size)? Liang–Barsky. */
function segmentCrossesBox(a: Pt, b: Pt, box: Box): boolean {
    const minX = box.x - box.w / 2, maxX = box.x + box.w / 2;
    const minY = box.y - box.h / 2, maxY = box.y + box.h / 2;
    let t0 = 0, t1 = 1;
    const dx = b.x - a.x, dy = b.y - a.y;
    for (const [p, q] of [[-dx, a.x - minX], [dx, maxX - a.x], [-dy, a.y - minY], [dy, maxY - a.y]] as [number, number][]) {
        if (p === 0) { if (q < 0) return false; continue; }
        const r = q / p;
        if (p < 0) { if (r > t1) return false; if (r > t0) t0 = r; }
        else { if (r < t0) return false; if (r < t1) t1 = r; }
    }
    return t1 - t0 > 0.02; // a mere corner graze does not count
}

/** Border exit of `box` aligned to (tx,ty)'s perpendicular coord, so the stub stays orthogonal. */
function orthoBorder(box: Box, tx: number, ty: number): Pt {
    const dx = tx - box.x, dy = ty - box.y, hw = box.w / 2, hh = box.h / 2;
    if (Math.abs(dx) >= Math.abs(dy) && Math.abs(dy) <= hh) return {x: box.x + Math.sign(dx) * hw, y: ty};
    if (Math.abs(dy) >= Math.abs(dx) && Math.abs(dx) <= hw) return {x: tx, y: box.y + Math.sign(dy) * hh};
    if (dx === 0 && dy === 0) return {x: box.x, y: box.y};
    const scale = 1 / Math.max(Math.abs(dx) / hw, Math.abs(dy) / hh);
    return {x: box.x + dx * scale, y: box.y + dy * scale};
}

/**
 * Orthogonal route between two boxes that steers around the other nodes (obstacles), so no
 * line ever runs across a node. Ported from modux: if the default route is clean it is kept;
 * otherwise a family of orthogonal detours (L-shapes and Z-channels, plus channels that clear
 * each nearby obstacle) is scored (boxes crossed dominate, then length + bends) and the best is
 * taken. Endpoints are re-anchored to the borders so the whole path stays horizontal/vertical.
 */
function routeAvoiding(src: Box, tgt: Box, obstacles: Box[], spread = 0, margin = 22): Pt[] {
    const crossings = (pts: Pt[]): number => {
        let n = 0;
        for (let i = 0; i < pts.length - 1; i++)
            for (const o of obstacles)
                if (segmentCrossesBox(pts[i], pts[i + 1], {x: o.x, y: o.y, w: o.w + 2 * margin, h: o.h + 2 * margin})) n++;
        return n;
    };
    const base = orthogonalRoute(src, tgt, spread);
    const baseCross = crossings(base);
    if (baseCross === 0) return base;

    const S = {x: src.x, y: src.y}, T = {x: tgt.x, y: tgt.y};
    const cands: Pt[][] = [[{x: T.x, y: S.y}], [{x: S.x, y: T.y}]]; // two L shapes
    for (const f of [0.5, 0.38, 0.62, 0.26, 0.74]) {
        const mx = S.x + (T.x - S.x) * f, my = S.y + (T.y - S.y) * f;
        cands.push([{x: mx, y: S.y}, {x: mx, y: T.y}]);
        cands.push([{x: S.x, y: my}, {x: T.x, y: my}]);
    }
    const loX = Math.min(S.x, T.x), hiX = Math.max(S.x, T.x), loY = Math.min(S.y, T.y), hiY = Math.max(S.y, T.y);
    for (const o of obstacles) {
        const m = margin + 8;
        if (o.x > loX - o.w && o.x < hiX + o.w) {
            cands.push([{x: S.x, y: o.y - o.h / 2 - m}, {x: T.x, y: o.y - o.h / 2 - m}]);
            cands.push([{x: S.x, y: o.y + o.h / 2 + m}, {x: T.x, y: o.y + o.h / 2 + m}]);
        }
        if (o.y > loY - o.h && o.y < hiY + o.h) {
            cands.push([{x: o.x - o.w / 2 - m, y: S.y}, {x: o.x - o.w / 2 - m, y: T.y}]);
            cands.push([{x: o.x + o.w / 2 + m, y: S.y}, {x: o.x + o.w / 2 + m, y: T.y}]);
        }
    }
    let best: Pt[] | null = null, bestScore = Infinity, bestCross = Infinity;
    for (const c of cands) {
        const full = [S, ...c, T];
        const cross = crossings(full);
        const score = cross * 1e6 + polylineLength(full) + c.length * 40;
        if (score < bestScore) { best = c; bestScore = score; bestCross = cross; }
    }
    if (best && bestCross < baseCross) {
        return [orthoBorder(src, best[0].x, best[0].y), ...best, orthoBorder(tgt, best[best.length - 1].x, best[best.length - 1].y)];
    }
    return base;
}

type Side = "R" | "L" | "T" | "B";

/**
 * Move a box-border attach point onto the node's actual outline so lines meet the shape with no
 * gap: a circle for events, a diamond for gateways, the box itself for tasks. `cx,cy` is the node
 * centre; `pt` is the (possibly offset) point on the box side; `side` is the side it exits.
 */
function snapToShape(cx: number, cy: number, type: StepType, pt: Pt, side: Side): Pt {
    const horiz = side === "L" || side === "R", sgn = (side === "R" || side === "B") ? 1 : -1;
    const clamp = (v: number, m: number) => Math.max(-m, Math.min(m, v));
    if (isEventType(type)) {
        const R = EVENT_SIZE / 2 - 3;
        if (horiz) { const dy = clamp(pt.y - cy, R - 1); return {x: cx + sgn * Math.sqrt(R * R - dy * dy), y: cy + dy}; }
        const dx = clamp(pt.x - cx, R - 1); return {x: cx + dx, y: cy + sgn * Math.sqrt(R * R - dx * dx)};
    }
    if (isGatewayType(type)) {
        const hw = EVENT_SIZE / 2 - 2, hh = EVENT_SIZE / 2 - 2; // diamond inscribed in the box
        if (horiz) { const dy = clamp(pt.y - cy, hh - 1); return {x: cx + sgn * hw * (1 - Math.abs(dy) / hh), y: cy + dy}; }
        const dx = clamp(pt.x - cx, hw - 1); return {x: cx + dx, y: cy + sgn * hh * (1 - Math.abs(dx) / hw)};
    }
    return pt; // rectangle: the box border already is the shape
}

function stubOut(pt: Pt, side: Side, d: number): Pt {
    return side === "R" ? {x: pt.x + d, y: pt.y} : side === "L" ? {x: pt.x - d, y: pt.y}
        : side === "T" ? {x: pt.x, y: pt.y - d} : {x: pt.x, y: pt.y + d};
}

/**
 * Orthogonal route between two *specific border points* (each leaving its node perpendicular
 * to its side), avoiding the other nodes. Lets edges attach at distinct points on a node so
 * parallel edges never lie on top of one another. Same candidate-scoring idea as routeAvoiding.
 */
function routeThrough(sPt: Pt, sSide: Side, tPt: Pt, tSide: Side, obstacles: Box[], prior: [Pt, Pt][] = [], margin = 20): Pt[] {
    const STUB = 16;
    const S = stubOut(sPt, sSide, STUB), T = stubOut(tPt, tSide, STUB);
    const crossings = (pts: Pt[]): number => {
        let n = 0;
        for (let i = 0; i < pts.length - 1; i++)
            for (const o of obstacles)
                if (segmentCrossesBox(pts[i], pts[i + 1], {x: o.x, y: o.y, w: o.w + 2 * margin, h: o.h + 2 * margin})) n++;
        return n;
    };
    // Length that this path runs collinear-and-coincident with an already-routed edge (what we
    // must avoid): two verticals at the same x, or two horizontals at the same y, that share span.
    const overlap = (pts: Pt[]): number => {
        let total = 0;
        for (let i = 0; i < pts.length - 1; i++) {
            const a = pts[i], b = pts[i + 1];
            const vert = Math.abs(a.x - b.x) < 1.5, horiz = Math.abs(a.y - b.y) < 1.5;
            if (!vert && !horiz) continue;
            for (const [c, d] of prior) {
                if (vert && Math.abs(c.x - d.x) < 1.5 && Math.abs(c.x - a.x) < 2.5) {
                    total += Math.max(0, Math.min(Math.max(a.y, b.y), Math.max(c.y, d.y)) - Math.max(Math.min(a.y, b.y), Math.min(c.y, d.y)));
                } else if (horiz && Math.abs(c.y - d.y) < 1.5 && Math.abs(c.y - a.y) < 2.5) {
                    total += Math.max(0, Math.min(Math.max(a.x, b.x), Math.max(c.x, d.x)) - Math.max(Math.min(a.x, b.x), Math.min(c.x, d.x)));
                }
            }
        }
        return total;
    };
    const cands: Pt[][] = [[{x: T.x, y: S.y}], [{x: S.x, y: T.y}]];
    for (const f of [0.5, 0.4, 0.6, 0.3, 0.7, 0.2, 0.8, 0.15, 0.85]) {
        const mx = S.x + (T.x - S.x) * f, my = S.y + (T.y - S.y) * f;
        cands.push([{x: mx, y: S.y}, {x: mx, y: T.y}]);
        cands.push([{x: S.x, y: my}, {x: T.x, y: my}]);
    }
    const loX = Math.min(S.x, T.x), hiX = Math.max(S.x, T.x), loY = Math.min(S.y, T.y), hiY = Math.max(S.y, T.y);
    for (const o of obstacles) {
        const m = margin + 8;
        if (o.x > loX - o.w && o.x < hiX + o.w) {
            cands.push([{x: S.x, y: o.y - o.h / 2 - m}, {x: T.x, y: o.y - o.h / 2 - m}]);
            cands.push([{x: S.x, y: o.y + o.h / 2 + m}, {x: T.x, y: o.y + o.h / 2 + m}]);
        }
        if (o.y > loY - o.h && o.y < hiY + o.h) {
            cands.push([{x: o.x - o.w / 2 - m, y: S.y}, {x: o.x - o.w / 2 - m, y: T.y}]);
            cands.push([{x: o.x + o.w / 2 + m, y: S.y}, {x: o.x + o.w / 2 + m, y: T.y}]);
        }
    }
    let best = cands[0], bestScore = Infinity;
    for (const c of cands) {
        const full = [sPt, S, ...c, T, tPt];
        // crossings dominate, then avoiding overlap with existing lines, then length + bend count.
        const score = crossings(full) * 1e6 + overlap(full) * 2e3 + polylineLength(full) + c.length * 40;
        if (score < bestScore) { best = c; bestScore = score; }
    }
    return [sPt, S, ...best, T, tPt];
}

/** Where do segments a→b and c→d cross (strictly interior)? Returns the point + its t on a→b. */
function segIntersect(a: Pt, b: Pt, c: Pt, d: Pt): (Pt & {t: number}) | null {
    const rx = b.x - a.x, ry = b.y - a.y, sx = d.x - c.x, sy = d.y - c.y;
    const denom = rx * sy - ry * sx;
    if (Math.abs(denom) < 1e-9) return null;
    const t = ((c.x - a.x) * sy - (c.y - a.y) * sx) / denom;
    const u = ((c.x - a.x) * ry - (c.y - a.y) * rx) / denom;
    if (t <= 0.02 || t >= 0.98 || u <= 0.02 || u >= 0.98) return null;
    return {x: a.x + t * rx, y: a.y + t * ry, t};
}

/** A straight run a→b that hops over each prior segment it crosses with a small arc (a wire bridge). */
function straightWithBridges(a: Pt, b: Pt, prior: [Pt, Pt][], radius: number): string {
    const len = Math.hypot(b.x - a.x, b.y - a.y) || 1;
    const ux = (b.x - a.x) / len, uy = (b.y - a.y) / len;
    const crossings = prior
        .map(([c, e]) => segIntersect(a, b, c, e))
        .filter((p): p is Pt & {t: number} => p !== null)
        .filter(p => p.t * len > radius + 2 && (1 - p.t) * len > radius + 2)
        .sort((p, q) => p.t - q.t);
    let d = "";
    let lastEnd = -Infinity;
    for (const p of crossings) {
        if (p.t * len - radius <= lastEnd + 2) continue; // merged with the previous hop
        d += ` L ${p.x - ux * radius} ${p.y - uy * radius}`;
        d += ` A ${radius} ${radius} 0 0 1 ${p.x + ux * radius} ${p.y + uy * radius}`;
        lastEnd = p.t * len + radius;
    }
    return d + ` L ${b.x} ${b.y}`;
}

/** Rounded-corner polyline path that also bridges (hops over) every prior segment it crosses. */
function bridgedPath(pts: Pt[], prior: [Pt, Pt][], cornerR = 9, bridgeR = 6): string {
    if (pts.length < 2) return pts.length ? `M ${pts[0].x} ${pts[0].y}` : "";
    let d = `M ${pts[0].x} ${pts[0].y}`;
    let from = pts[0];
    for (let i = 1; i < pts.length - 1; i++) {
        const p = pts[i], next = pts[i + 1];
        const dPrev = Math.hypot(p.x - from.x, p.y - from.y) || 1;
        const dNext = Math.hypot(next.x - p.x, next.y - p.y) || 1;
        const r = Math.min(cornerR, dPrev / 2, dNext / 2);
        const a1 = {x: p.x + ((from.x - p.x) / dPrev) * r, y: p.y + ((from.y - p.y) / dPrev) * r};
        const a2 = {x: p.x + ((next.x - p.x) / dNext) * r, y: p.y + ((next.y - p.y) / dNext) * r};
        d += straightWithBridges(from, a1, prior, bridgeR);
        d += ` Q ${p.x} ${p.y} ${a2.x} ${a2.y}`;
        from = a2;
    }
    return d + straightWithBridges(from, pts[pts.length - 1], prior, bridgeR);
}

/** How much of a guard expression the chip shows before the pointer asks for the rest. */
const GUARD_CHIP_CHARS = 16;
/** Longest loop condition drawn on a back-edge or a repeat chip before it is cut (the hover has it whole). */
const LOOP_CHIP_CHARS = 30;

/** A box on the canvas: nodes and already-placed chips, for keeping chips off both. */
interface Rect {
    x: number;
    y: number;
    w: number;
    h: number;
}

/** The visible text of a guard chip — the whole expression when it is short enough to fit. */
function guardChipText(expr: string): string {
    return expr.length > GUARD_CHIP_CHARS ? expr.slice(0, GUARD_CHIP_CHARS - 1) + "…" : expr;
}

/** The chip's box for that text. Kept with the text so placement and drawing cannot disagree. */
function guardChipSize(expr: string): {w: number; h: number} {
    return {w: Math.max(30, guardChipText(expr).length * 6.3 + 22), h: 19};
}

function overlaps(a: Rect, b: Rect, margin = 4): boolean {
    return a.x - margin < b.x + b.w && a.x + a.w + margin > b.x
        && a.y - margin < b.y + b.h && a.y + a.h + margin > b.y;
}

/**
 * The first of `offsets` that puts a `size` box at `at` clear of everything in `taken` — and `at`
 * itself when none is, because a chip that is drawn somewhere wrong is still better than a
 * condition the reader never learns about.
 */
function clearOf(at: Pt, size: {w: number; h: number}, taken: Rect[],
                 offsets: {dx: number; dy: number}[]): Pt {
    for (const o of offsets) {
        const candidate = {x: at.x + o.dx, y: at.y + o.dy};
        const box = {x: candidate.x - size.w / 2, y: candidate.y - size.h / 2, w: size.w, h: size.h};
        if (!taken.some(t => overlaps(box, t))) return candidate;
    }
    return at;
}

/**
 * Where along an edge to sit a chip so it covers nothing.
 *
 * <p>0.38 is where these have always gone — toward the source, clear of the target node's own
 * badges — and it stays the first candidate, so a graph whose chips already sit well does not move.
 * From there the search widens in two directions, and the order says which compromise is preferred:
 * sliding **along** the edge first, because a chip that has moved along its own line is still
 * obviously that line's, and only then stepping **off** it, which starts to look like a chip
 * belonging to nothing.
 *
 * <p>Off-the-line candidates go perpendicular to the local direction of the edge rather than
 * straight up: on a vertical edge — which is most of them in a top-down layout — "up" slides the
 * chip along the line it is trying to leave, and the first version of this did exactly that and
 * still landed on a node. The browser test caught it.
 *
 * <p>Failing is a real outcome: a short edge between two large nodes may have nowhere clear at all.
 * The fallback is the original spot, because a chip drawn where it belongs and overlapping is
 * easier to make sense of than one parked far away from anything.
 */
function clearPointOn(route: Pt[], size: {w: number; h: number}, taken: Rect[]): Pt {
    const fracs = [0.38, 0.5, 0.28, 0.62, 0.2, 0.74, 0.12];
    const sideways = [0, 1, -1, 2, -2, 3, -3];
    const step = size.h + 8;
    for (const away of sideways) {
        for (const frac of fracs) {
            const at = polylinePointAt(route, frac);
            const n = normalAt(route, frac);
            const candidate = {x: at.x + n.x * away * step, y: at.y + n.y * away * step};
            const box = {
                x: candidate.x - size.w / 2, y: candidate.y - size.h / 2, w: size.w, h: size.h,
            };
            if (!taken.some(t => overlaps(box, t))) return candidate;
        }
    }
    return polylinePointAt(route, 0.38);
}

/** A unit vector perpendicular to the edge where the chip sits — which way "off the line" is. */
function normalAt(route: Pt[], frac: number): Pt {
    const a = polylinePointAt(route, Math.max(0, frac - 0.06));
    const b = polylinePointAt(route, Math.min(1, frac + 0.06));
    const dx = b.x - a.x, dy = b.y - a.y;
    const len = Math.hypot(dx, dy);
    return len < 0.001 ? {x: 0, y: -1} : {x: -dy / len, y: dx / len};
}

/** The point at `frac` (0 = source … 1 = target) along a polyline — where an edge label sits. */
function polylinePointAt(pts: Pt[], frac = 0.5): Pt {
    let total = 0;
    for (let i = 0; i < pts.length - 1; i++) total += Math.hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y);
    let remaining = total * Math.min(Math.max(frac, 0), 1);
    for (let i = 0; i < pts.length - 1; i++) {
        const seg = Math.hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y);
        if (seg >= remaining && seg > 0) {
            const t = remaining / seg;
            return {x: pts[i].x + (pts[i + 1].x - pts[i].x) * t, y: pts[i].y + (pts[i + 1].y - pts[i].y) * t};
        }
        remaining -= seg;
    }
    return pts[Math.floor(pts.length / 2)];
}

/** Total length of a polyline. */
function polylineLength(pts: Pt[]): number {
    let total = 0;
    for (let i = 0; i < pts.length - 1; i++) total += Math.hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y);
    return total;
}

/** SVG path along a polyline with the interior corners rounded off. */
function roundedPath(pts: Pt[], r = 9): string {
    if (pts.length < 2) return "";
    let d = `M ${pts[0].x} ${pts[0].y}`;
    for (let i = 1; i < pts.length - 1; i++) {
        const p = pts[i], a = pts[i - 1], b = pts[i + 1];
        const da = Math.hypot(p.x - a.x, p.y - a.y) || 1;
        const db = Math.hypot(b.x - p.x, b.y - p.y) || 1;
        const rr = Math.min(r, da / 2, db / 2);
        const p1 = {x: p.x + ((a.x - p.x) / da) * rr, y: p.y + ((a.y - p.y) / da) * rr};
        const p2 = {x: p.x + ((b.x - p.x) / db) * rr, y: p.y + ((b.y - p.y) / db) * rr};
        d += ` L ${p1.x} ${p1.y} Q ${p.x} ${p.y} ${p2.x} ${p2.y}`;
    }
    const last = pts[pts.length - 1];
    d += ` L ${last.x} ${last.y}`;
    return d;
}

// elkjs (~1.4 MB) is lazy-loaded on first layout so it stays out of the initial bundle.
let elkPromise: Promise<ELK> | undefined;
const getElk = (): Promise<ELK> => {
    if (!elkPromise) {
        elkPromise = import("elkjs/lib/elk.bundled.js").then(m => new m.default());
    }
    return elkPromise;
};

function newId(): string {
    return "step-" + Math.random().toString(36).slice(2, 8);
}

/**
 * The step ids that must ALL have completed before this step can start — the plural
 * `preconditionStepIds` when non-empty, else the singular `preconditionStepId`, else none.
 * Mirrors the engine's `Step.preconditions()` so the graph draws exactly the edges the
 * orchestrator honours.
 */
/**
 * This step's links, whichever way the definition spelled them. The older two carry no guard,
 * which is what they have always meant.
 */
function linksOf(step: WorkflowStep): Precondition[] {
    if (step.preconditions && step.preconditions.length > 0) {
        return step.preconditions.filter(p => p && p.stepId);
    }
    if (step.preconditionStepIds && step.preconditionStepIds.length > 0) {
        return step.preconditionStepIds.filter(Boolean).map(stepId => ({stepId}));
    }
    if (step.preconditionStepId) {
        return [{stepId: step.preconditionStepId}];
    }
    return [];
}

/** Guard of the link from `fromId` into `step`, if that link declares one. */
function guardOf(step: WorkflowStep, fromId: string): string | undefined {
    const expr = linksOf(step).find(l => l.stepId === fromId)?.expression?.trim();
    return expr ? expr : undefined;
}

function preconditionsOf(step: WorkflowStep): string[] {
    return linksOf(step).map(l => l.stepId);
}

/**
 * Every root→sink path through the sequence graph (each a list of step ids), for the
 * path-by-path token animation. Roots are steps with no precondition; sinks are steps nothing
 * depends on. Capped, and cycle-guarded, so a pathological graph can't blow up.
 */
/** Step ids that are some compensable step's compensationStepId. */
function compTargets(steps: WorkflowStep[]): Set<string> {
    const t = new Set<string>();
    for (const s of steps) if (s.compensable && s.compensationStepId) t.add(s.compensationStepId);
    return t;
}

/**
 * The incoming links of a step that are not flow: the legacy anchor a compensation step needed
 * back when a step with no preconditions never ran, wired to some step it had no relationship
 * with and guarded with a literal `false` so the dataflow would stay away from it.
 *
 * <p>Only that shape is hidden. A compensation target is not otherwise a special node: a link
 * into it that carries no such guard is flow the engine will honour — nothing in eligibility
 * knows the step is also someone's rollback pointer — so drawing the step but not the lines
 * that lead to it said the opposite of what the file says. It also made alt+drag look
 * destructive: naming a step as a compensation appeared to delete its preconditions.
 */
function flowLinksOf(step: WorkflowStep, targets: Set<string>, timeouts?: Set<string>): Precondition[] {
    const links = linksOf(step);
    const anchored = (l: Precondition) => (l.expression ?? step.preconditionExpression)?.trim() === "false";
    // The same kind of anchor on a route reached only by a timeout: a `false`-guarded link from the
    // step whose onTimeoutStepId this is. Nothing arrives along it — the on-timeout edge, drawn as
    // one, is how the flow gets here — so it is not drawn as a second, "false"-guarded line.
    const timeoutOnly = (l: Precondition) => !!timeouts?.has(`${l.stepId}->${step.id}`) && anchored(l);
    return links.filter(l => !(targets.has(step.id) && anchored(l)) && !timeoutOnly(l));
}

/** ELK's compound node for an open group, and the room its frame keeps round the members. */
const GROUP_FRAME_PREFIX = "__frame:";
const GROUP_FRAME_PAD = 18;
const GROUP_FRAME_HEAD = 22;

/** The id the graph draws a collapsed group under — never a real step id (`__` is reserved). */
const GROUP_NODE_PREFIX = "__group:";
export function groupNodeId(groupId: string): string { return GROUP_NODE_PREFIX + groupId; }
export function isGroupNodeId(id: string | null | undefined): boolean { return !!id && id.startsWith(GROUP_NODE_PREFIX); }
function groupIdOf(nodeId: string): string { return nodeId.slice(GROUP_NODE_PREFIX.length); }

/**
 * The steps as drawn with the given groups collapsed: each collapsed group's members fold into one
 * node, which waits for what its members wait for outside the group and is waited for by whatever
 * waited for one of them. Its route (onError, else onTimeout) is drawn as its on-timeout edge — the
 * group's way out when it fails. Links inside the group, and its members' compensation edges, are
 * not drawn. Never written back: only a way of looking.
 */
export function foldGroups(steps: WorkflowStep[], groups: StepGroupSpec[] | undefined, collapsed: Set<string>): WorkflowStep[] {
    if (collapsed.size === 0 || !groups?.length) return steps;
    const memberOf = new Map<string, string>();
    for (const s of steps) if (s.group && collapsed.has(s.group) && groups.some(g => g.id === s.group)) memberOf.set(s.id, s.group);
    if (memberOf.size === 0) return steps;
    const outerId = (id: string) => memberOf.has(id) ? groupNodeId(memberOf.get(id)!) : id;
    const targets = compTargets(steps);
    const timeouts = timeoutRoutes(steps);
    const out: WorkflowStep[] = [];
    const folded = new Map<string, WorkflowStep>();
    for (const s of steps) {
        const gid = memberOf.get(s.id);
        if (!gid) {
            const links = linksOf(s);
            if (!links.some(l => memberOf.has(l.stepId))) { out.push(s); continue; }
            const seen = new Set<string>();
            const preconditions: Precondition[] = [];
            for (const l of links) {
                const from = outerId(l.stepId);
                if (seen.has(from)) continue;
                seen.add(from);
                preconditions.push({...l, stepId: from});
            }
            const {preconditionStepId: _a, preconditionStepIds: _b, ...rest} = s;
            out.push({...rest, preconditions});
            continue;
        }
        let node = folded.get(gid);
        if (!node) {
            const spec = groups.find(g => g.id === gid)!;
            const members = steps.filter(m => memberOf.get(m.id) === gid);
            node = {
                id: groupNodeId(gid), type: "GROUP" as StepType, name: spec.name || gid,
                description: `${members.length} step${members.length === 1 ? "" : "s"}: ${members.map(m => m.name || m.id).join(", ")}`,
                preconditions: [],
                onTimeoutStepId: groupRouteTargets(spec)[0],
                groupRouteStepIds: groupRouteTargets(spec).slice(1),
                groupCompensationStepIds: [...new Set(members
                    .filter(m => m.compensable && m.compensationStepId && !memberOf.has(m.compensationStepId))
                    .map(m => m.compensationStepId!))],
            };
            folded.set(gid, node);
            out.push(node);
        }
        for (const l of flowLinksOf(s, targets, timeouts)) {
            if (memberOf.get(l.stepId) === gid) continue;
            const from = outerId(l.stepId);
            if (!node.preconditions!.some(p => p.stepId === from)) node.preconditions!.push({...l, stepId: from});
        }
    }
    return out;
}

/**
 * How a collapsed group stands in a run, from its members' states: failed (ERROR/TIMEOUT) wins, then
 * running, then completed once something completed and nothing is still to run; PENDING when none of
 * them started.
 */
export function groupState(states: (StepState | undefined)[]): StepState | undefined {
    const known = states.filter((s): s is StepState => !!s);
    if (known.length === 0) return undefined;
    if (known.includes("TIMEOUT") && !known.includes("ERROR")) return "TIMEOUT";
    if (known.includes("ERROR")) return "ERROR";
    if (known.some(s => s === "RUNNING" || s === "WAITING_ON_LOCK" || s === "REVIEW_REQUIRED")) return "RUNNING";
    if (known.includes("COMPLETED") || known.includes("COMPENSATED")) {
        return known.includes("PENDING") ? "RUNNING" : "COMPLETED";
    }
    if (known.every(s => s === "CANCELLED")) return "CANCELLED";
    return "PENDING";
}

/** Where a group goes when it fails: its onError route, then its onTimeout one (each once). */
function groupRouteTargets(g: StepGroupSpec): string[] {
    return [...new Set([g.onError, g.onTimeout].filter((t): t is string => !!t))];
}

/** `from->to` for every step's on-timeout route, for {@link flowLinksOf}. */
/**
 * Where a step goes when it runs out of time: its `onTimeoutStepId`, and a USER_TASK's `escalateTo`, which
 * routes the step there exactly the same way — so both are drawn as its on-timeout edge.
 */
function timeoutTargets(s: WorkflowStep): string[] {
    const t: string[] = [];
    if (s.onTimeoutStepId) t.push(s.onTimeoutStepId);
    for (const level of s.escalation ?? []) if (level?.escalateTo && !t.includes(level.escalateTo)) t.push(level.escalateTo);
    return t;
}

function timeoutRoutes(steps: WorkflowStep[]): Set<string> {
    const t = new Set<string>();
    for (const s of steps) for (const to of timeoutTargets(s)) t.add(`${s.id}->${to}`);
    return t;
}

function allPaths(steps: WorkflowStep[]): string[][] {
    const ids = new Set(steps.map(s => s.id));
    const targets = compTargets(steps);
    const timeouts = timeoutRoutes(steps);
    const outgoing: Record<string, string[]> = {};
    const hasIncoming = new Set<string>();
    for (const s of steps) {
        // Normal sequence edges — but not the false-guarded anchor that keeps a compensation
        // step valid at load: nothing ever arrives by it, so no token walks it.
        for (const {stepId: from} of flowLinksOf(s, targets, timeouts)) {
            if (!ids.has(from)) continue;
            (outgoing[from] ??= []).push(s.id);
            hasIncoming.add(s.id);
        }
        // Compensation edge — the error case: a compensable step can go to its compensation.
        if (s.compensable && s.compensationStepId && ids.has(s.compensationStepId)) {
            (outgoing[s.id] ??= []).push(s.compensationStepId);
            hasIncoming.add(s.compensationStepId);
        }
        for (const to of s.groupCompensationStepIds ?? []) {
            if (ids.has(to)) { (outgoing[s.id] ??= []).push(to); hasIncoming.add(to); }
        }
        // On-timeout edge — the timeout case: a task step can route to its on-timeout step.
        for (const to of timeoutTargets(s)) {
            if (!ids.has(to)) continue;
            (outgoing[s.id] ??= []).push(to);
            hasIncoming.add(to);
        }
        for (const to of s.groupRouteStepIds ?? []) {
            if (ids.has(to)) { (outgoing[s.id] ??= []).push(to); hasIncoming.add(to); }
        }
    }
    const roots = steps.map(s => s.id).filter(id => !hasIncoming.has(id));
    const paths: string[][] = [];
    const MAX = 200;
    const dfs = (node: string, trail: string[], seen: Set<string>) => {
        if (paths.length >= MAX) return;
        trail.push(node);
        seen.add(node);
        const outs = (outgoing[node] ?? []).filter(n => !seen.has(n));
        if (outs.length === 0) {
            // A lone node is not a path: nothing flows anywhere, and animating it means a token
            // walking a zero-length line while the simulation waits out its turn. A step that is
            // not wired up yet — one just added in the editor — is exactly this case.
            if (trail.length > 1) paths.push([...trail]);
        } else {
            for (const nxt of outs) dfs(nxt, trail, seen);
        }
        trail.pop();
        seen.delete(node);
    };
    for (const r of roots) dfs(r, [], new Set());
    return paths;
}

// ── Component ─────────────────────────────────────────────────────────────────

/**
 * `<eventconductor-workflow-graph>` — the workflow graph shared by the console, the VS Code extension and the
 * IntelliJ plugin.
 *
 * ## Debugging a local run (host API)
 *
 * Off unless a host opts in; the console sets none of these and is unaffected.
 *
 * - `breakpoints: string[] | null` (property; attribute `breakpoints` as a JSON array) — the step ids that have a
 *   breakpoint. `null` (the default) turns node breakpoints off: no gutter, no F9. An array (even empty) turns them
 *   on: each node gets a gutter dot left of its top-left corner, faint on hover and red when its id is listed.
 *   The host owns the list: the component never changes it, it only asks.
 * - `ec-breakpoint-toggle` (CustomEvent, bubbles, composed) — `detail: {stepId}`, fired when the gutter dot is
 *   clicked, or on F9 with a node selected. The host adds or removes the breakpoint (in VS Code a function
 *   breakpoint named with the step id, as the runner's DAP contract says) and sets `breakpoints` again. Also
 *   `toggleBreakpoint(stepId)`, for a host's own action or shortcut. Allowed in read-only views too: a breakpoint
 *   does not edit the definition.
 * - `debugStoppedStepId: string` (property; attribute `debug-stopped-step-id`) — the step a debug session is
 *   stopped at (the runner's `eventconductor.step` event with `stopped: true`, or the top stack frame). Drawn with
 *   an amber border and an execution arrow in the gutter, apart from the monitoring `overlay`, and scrolled into
 *   view. Empty when running or not debugging. Step statuses of the run (`eventconductor.step` `status`) can be
 *   shown with the existing `overlay` (`{stepId: {state}}`).
 * - `host-local-run` (boolean attribute, `hostLocalRun`) — adds **Run locally** and **Debug locally** to the
 *   toolbar, beside the engine's Run workflow. They fire `ec-run-local` with `detail: {debug: boolean}`; the host
 *   starts the runner on this editor's document. Hidden in read-only views, as the toolbar is.
 *
 * ## The code behind an ACTION (host API)
 *
 * Off unless a host opts in — an IDE, where there is project code to find. The console sets none of it.
 *
 * - `implementations: Record<stepId, ImplementationEntry[]> | null` (property; attribute `implementations` as JSON)
 *   — what the host found for each ACTION step: `{label, kind, ref, weak?}`, e.g. `{label: "EnviarSaludo", kind:
 *   "TaskHandler", ref: "/abs/EnviarSaludo.java:11"}`. `ref` is opaque to the component: it only hands it back.
 *   `weak: true` marks a weaker match (the id as a string literal in a `case` or an `equals`), shown muted. A step
 *   missing from the map (or with an empty list) has none. `null` (the default) turns the feature off: no badge, no
 *   field. An object (even empty) turns it on.
 * - With it on, each ACTION node carries a small `</>` badge — solid when the step has an implementation (click or
 *   double-click the node: go to it; several: the properties panel lists them), muted when it has none (click:
 *   create one). The properties panel of an ACTION gets an **Implementation** field: one row per entry with
 *   **Go to**, "None found" otherwise, and **Create implementation…**.
 * - `ec-open-implementation` (CustomEvent, bubbles, composed) — `detail: {stepId, ref}`: the host opens the code.
 * - `ec-create-implementation` (CustomEvent, bubbles, composed) — `detail: {stepId, taskRef, stepJson}` (`taskRef`
 *   the step's `task:` or "", `stepJson` the step as JSON): the host asks how to implement it, writes the files and
 *   sets `implementations` again. Both are hidden in read-only views (an execution, a snapshot), where the
 *   properties panel is not shown either.
 */
@customElement("eventconductor-workflow-graph")
export class MateuWorkflowElk extends LitElement {

    /** JSON string of the WorkflowDefinition. */
    @property() value = '{"name":"New Workflow","steps":[]}';

    /** When true, all editing interactions are disabled. */
    @property({type: Boolean}) readOnly = false;
    @property() agentCatalogueUrl = "/api/workflow-agents";
    /** IDE hosts supply catalogue metadata through events instead of browser HTTP or credentials. */
    @property({type: Boolean, attribute: "host-agent-catalogue"}) hostAgentCatalogue = false;
    /** The properties panel's width in px: dragged by its left edge, double-click there for the default. */
    @state() private propertiesWidth = storedPropertiesWidth();
    /** In a pane too narrow to dock the properties panel (see propertiesPlacement): whether its overlay is unfolded. */
    @state() private overlayPropertiesOpen = false;
    /** The workspace's width as last measured (reactive: the properties panel docks or floats by it). */
    @state() private workspaceWidth = 0;
    @state() private agentCatalogue: AgentCatalogueEntry[] = [];
    @state() private agentCatalogueError = "";

    /** Same-origin endpoint with the connectors' operations, inputs and outputs (no secrets). */
    @property() connectorCatalogueUrl = "/api/workflow-connectors";
    /** IDE hosts supply the connectors (the pack and the workspace's .ecconnector files) through events. */
    @property({type: Boolean, attribute: "host-connector-catalogue"}) hostConnectorCatalogue = false;
    @state() private connectorCatalogue: ConnectorCatalogueEntry[] = [];
    @state() private connectorCatalogueError = "";
    /** A plain HTTP call's field whose typed text could not be written (invalid body JSON, statuses), by step. */
    @state() private httpFieldProblems: Record<string, Record<string, string>> = {};

    /** Connectors as a host parsed them (.ecconnector files) or as the engine projects them. */
    public setConnectorCatalogue(entries: unknown, error = "") {
        this.connectorCatalogue = error ? [] : parseConnectorCatalogue(entries);
        this.connectorCatalogueError = error || (Array.isArray(entries) ? "" : "Invalid connector catalogue");
    }

    private async loadConnectorCatalogue() {
        if (this.hostConnectorCatalogue) {
            this.connectorCatalogueError = "";
            this.dispatchEvent(new CustomEvent("ec-connector-catalogue-request", {bubbles: true, composed: true}));
            return;
        }
        try {
            const endpoint = new URL(this.connectorCatalogueUrl, window.location.href);
            // As for the agent catalogue: this origin only, and Mateu's token only to it.
            if (endpoint.origin !== window.location.origin || !["http:", "https:"].includes(endpoint.protocol))
                throw new Error("The connector catalogue must use the editor's own origin");
            const headers: Record<string, string> = {};
            const token = window.localStorage.getItem("__mateu_auth_token");
            if (token) headers.Authorization = "Bearer " + token;
            const response = await fetch(endpoint.href, {credentials: "same-origin", headers});
            // 404: no integration-connectors on this engine — no catalogue, and nothing to complain about.
            if (response.status === 404) { this.setConnectorCatalogue([]); return; }
            if (!response.ok) throw new Error("Connector catalogue unavailable (" + response.status + ")");
            this.setConnectorCatalogue(await response.json());
        } catch (error) {
            this.setConnectorCatalogue([], error instanceof Error ? error.message : String(error));
        }
    }

    /** Accept only the catalogue projection shared by the web app and editor hosts. */
    public setAgentCatalogue(entries: AgentCatalogueEntry[], error = "") {
        if (error) {
            this.agentCatalogue = [];
            this.agentCatalogueError = error;
            return;
        }
        try {
            if (!Array.isArray(entries)) throw new Error("Invalid catalogue response");
            const projected = entries.map(entry => {
                if (!entry || typeof entry !== "object" || typeof entry.id !== "string" || !entry.id.trim()
                    || (entry.name != null && typeof entry.name !== "string"))
                    throw new Error("Invalid catalogue response");
                for (const capability of ["mcp", "rag", "peers"] as const) {
                    const values = entry[capability];
                    if (values != null && (!Array.isArray(values) || values.some(value => typeof value !== "string")))
                        throw new Error("Invalid catalogue response");
                }
                return {
                    id: entry.id,
                    name: entry.name,
                    mcp: entry.mcp == null ? undefined : [...entry.mcp],
                    rag: entry.rag == null ? undefined : [...entry.rag],
                    peers: entry.peers == null ? undefined : [...entry.peers],
                };
            });
            this.agentCatalogue = projected;
            this.agentCatalogueError = "";
        } catch (error) {
            this.agentCatalogue = [];
            this.agentCatalogueError = error instanceof Error ? error.message : String(error);
        }
    }

    private async loadAgentCatalogue() {
        if (this.hostAgentCatalogue) {
            this.agentCatalogueError = "";
            this.dispatchEvent(new CustomEvent("ec-agent-catalogue-request", {bubbles: true, composed: true}));
            return;
        }
        try {
            const endpoint = new URL(this.agentCatalogueUrl, window.location.href);
            // Mateu's Axios interceptor does not cover fetch. Reuse its established token key,
            // exclusively for this origin: an embedded component must never forward it elsewhere.
            if (endpoint.origin !== window.location.origin || !["http:", "https:"].includes(endpoint.protocol))
                throw new Error("The agent catalogue must use the editor's own origin");
            const headers: Record<string, string> = {};
            const token = window.localStorage.getItem("__mateu_auth_token");
            if (token) headers.Authorization = "Bearer " + token;
            const response = await fetch(endpoint.href, {credentials: "same-origin", headers});
            if (!response.ok) throw new Error("Catalogue unavailable (" + response.status + ")");
            this.setAgentCatalogue(await response.json());
        } catch (error) {
            this.setAgentCatalogue([], error instanceof Error ? error.message : String(error));
        }
    }

    /**
     * Drops the expand button. Inside an IDE editor pane — the VS Code custom editor, the IntelliJ
     * split editor — the component already fills everything it is allowed to fill, so "expand"
     * either does nothing visible or fights the host's own layout. The app, where the graph sits in
     * a page among other things, leaves it on.
     */
    @property({type: Boolean, attribute: "no-expand"}) noExpand = false;

    /** The IDE host owns execution; this button requests its input/run view without starting a process. */
    @property({type: Boolean, attribute: "host-execution"}) hostExecution = false;

    @property({type: Boolean, attribute: "host-execution-active"}) hostExecutionActive = false;
    @property({type: Boolean, attribute: "host-execution-stopping"}) hostExecutionStopping = false;

    /** Run / Debug locally in the toolbar (see the class comment): the host runs the workflow-runner. */
    @property({type: Boolean, attribute: "host-local-run"}) hostLocalRun = false;

    /** Step ids with a node breakpoint; null = node breakpoints off (see the class comment). */
    @property({type: Array}) breakpoints: string[] | null = null;

    /** The step a debug session is stopped at, or "" (see the class comment). */
    @property({attribute: "debug-stopped-step-id"}) debugStoppedStepId = "";

    /** What implements each ACTION step, as the host found it; null = the feature is off (see the class comment). */
    @property({type: Object}) implementations: Record<string, ImplementationEntry[]> | null = null;

    /** The implementations of a step, or null when the feature is off (or the view is read-only, or not an ACTION). */
    private titleFont?: string;

    /**
     * A task card's title as it fits between its left edge and the first thing in its top-right corner: the
     * type glyph, and left of it the code badge when the host shows implementations.
     */
    private cardTitle(step: WorkflowStep, w: number, withCodeBadge: boolean): string {
        // No getComputedStyle where the graph is rendered outside a browser (the IDE plugins' tests run it under Node).
        this.titleFont ??= `600 13px ${(typeof getComputedStyle === "function" && getComputedStyle(this).fontFamily) || "sans-serif"}`;
        const font = this.titleFont;
        const right = (withCodeBadge ? w - 46 : w - 23) - TITLE_GAP;
        return fitTitle(step.name, right - TITLE_X, text => textWidth(text, font));
    }

    private implementationsOf(step: WorkflowStep): ImplementationEntry[] | null {
        if (!this.implementations || typeof this.implementations !== "object" || this.readOnly || step.type !== "ACTION") return null;
        const list = this.implementations[step.id];
        return Array.isArray(list) ? list.filter(entry => entry && typeof entry.ref === "string") : [];
    }

    /** Asks the host to open the code behind a step (one of the entries it found). */
    public openImplementation(stepId: string, ref: string) {
        if (!this.implementations || this.readOnly || !stepId || !ref) return;
        this.dispatchEvent(new CustomEvent("ec-open-implementation", {detail: {stepId, ref}, bubbles: true, composed: true}));
    }

    /** Asks the host to create the code behind an ACTION step. */
    public createImplementation(stepId: string) {
        const step = (this.wf.steps ?? []).find(s => s.id === stepId);
        if (!step || this.implementationsOf(step) === null) return;
        this.dispatchEvent(new CustomEvent("ec-create-implementation", {
            detail: {stepId, taskRef: step.task ?? "", stepJson: JSON.stringify(step)}, bubbles: true, composed: true}));
    }

    /** The node's code badge, or a double click: one implementation opens; several open the panel's list; none, create. */
    private goToImplementation(stepId: string, createWhenNone: boolean) {
        const step = (this.wf.steps ?? []).find(s => s.id === stepId);
        const list = step ? this.implementationsOf(step) : null;
        if (!list) return;
        if (list.length === 1) this.openImplementation(stepId, list[0].ref);
        else if (list.length > 1) { this.selectedId = stepId; this.selectedEdge = null; }
        else if (createWhenNone) this.createImplementation(stepId);
    }

    /** Asks the host to add or remove the breakpoint of a step; the host answers by setting `breakpoints`. */
    public toggleBreakpoint(stepId: string) {
        if (!Array.isArray(this.breakpoints) || !stepId) return;
        this.dispatchEvent(new CustomEvent("ec-breakpoint-toggle", {detail: {stepId}, bubbles: true, composed: true}));
    }

    private requestLocalRun(debug: boolean) {
        if (!this.hostLocalRun || this.readOnly) return;
        this.dispatchEvent(new CustomEvent("ec-run-local", {detail: {debug}, bubbles: true, composed: true}));
    }

    private requestWorkflowStop() {
        if (!this.hostExecution || !this.hostExecutionActive || this.hostExecutionStopping) return;
        this.dispatchEvent(new CustomEvent("ec-stop-workflow", {bubbles: true, composed: true}));
    }

    private requestWorkflowExecution() {
        if (!this.hostExecution || this.readOnly || this.hostExecutionStopping) return;
        this.dispatchEvent(new CustomEvent("ec-run-workflow", {bubbles: true, composed: true}));
    }

    /**
     * Whether to offer the stopped/waiting heatmap toggle. Set by the definition view, where the
     * heatmap belongs. Kept separate from there being heat data: the overlay is empty until some
     * process is live or stopped, and gating the toggle on the data hid it exactly when an operator
     * wanted to turn it on to look for stalls. With no data the toggle simply tints nothing.
     */
    @property({type: Boolean, attribute: "heatmap"}) heatmap = false;

    /**
     * JSON string with a per-step monitoring overlay (read-only views). Map of stepId →
     * `{count?, state?, active?}`:
     *  - `count`: how many process instances currently sit at this step (definition view badge).
     *  - `state`: this step's status in one process (process view): PENDING | RUNNING | COMPLETED
     *    | ERROR | CANCELLED | COMPENSATED.
     *  - `active`: highlight this node as "where the process is now" (process view).
     * Reused as-is by the IDE plugins.
     */
    @property() overlay = "";

    /** Reflected so `:host([dark])` maps the theme onto the host's Lumo dark palette. */
    @property({type: Boolean, reflect: true}) dark = false;

    @state() private wf: WorkflowDefinition = {name: "New Workflow", steps: []};
    /** Parsed monitoring overlay (see the `overlay` property): stepId → live count / state. */
    @state() private overlayData: Record<string, StepOverlay> = {};
    @state() private positions: Record<string, NodePos> = {};
    /**
     * Process view: the forEach steps opened (double click) into their iterations. Purely a way of
     * looking — never written into the definition, never emitted.
     */
    @state() private expanded = new Set<string>();
    /** The step groups drawn collapsed into one node. A way of looking only, like {@link expanded}. */
    @state() private collapsedGroups = new Set<string>();
    /** The arrangement from before the first group was collapsed, restored when the last one opens. */
    private beforeGroupCollapse: {positions: Record<string, NodePos>; elkPositioned: Set<string>} | null = null;
    private viewStepsCache: {steps: WorkflowStep[]; groups: StepGroupSpec[] | undefined; collapsed: Set<string>; view: WorkflowStep[]} | null = null;
    /**
     * The arrangement as it was before the first expansion, restored as it was when the last one is
     * collapsed — so opening and closing a forEach leaves the graph exactly where it found it,
     * including the positions a file declares.
     */
    private beforeExpansion: {positions: Record<string, NodePos>; elkPositioned: Set<string>} | null = null;
    /**
     * The inline PROCESS bodies being edited, outermost first. Editing a body swaps it in as the
     * graph (`wf` becomes the body's steps) so every tool — palette, links, panel, delete — works on
     * it unchanged; each frame keeps the level it came from (its definition and its view) to go back
     * to. `emit` puts the edited body back into its PROCESS step, frame by frame, so the host only
     * ever sees the whole definition.
     */
    private bodyFrames: BodyFrame[] = [];
    @state() private bodyPath: string[] = [];
    /** The sizes the current layout was computed for; a change (iterations arriving) relays it out. */
    private expansionSignature = "";
    @state() private layoutReady = false;
    @state() private layoutPending = false;
    private layoutGeneration = 0;
    @state() private selectedId: string | null = null;
    /**
     * The selected connection, when one is. A graph has two kinds of thing to delete and only one
     * of them is a node; without this, removing a link meant finding the step, opening its panel
     * and unticking a precondition.
     */
    @state() private selectedEdge: {from: string; to: string; comp: boolean; timeout: boolean} | null = null;
    /** The step type being dragged out of the palette, while a pointer drag is in flight. */
    @state() private palettePlacing: StepType | null = null;
    /** Viewport coords of the drag ghost that follows the cursor during a palette drag. */
    @state() private paletteGhost: Pt | null = null;
    /** The node the cursor is over during a palette drag — dropping there connects the new node. */
    @state() private paletteHoverNode: string | null = null;
    /** What is typed in the palette's search box: items that do not match it are hidden. */
    @state() private paletteQuery = "";
    /** The palette sections folded away (by id), remembered across editors in localStorage. */
    @state() private paletteCollapsed: Set<string> = readPaletteCollapsed();
    /** Node the pointer is over in monitoring view — drives the diagnostic hover tooltip. */
    @state() private hoverId: string | null = null;
    /**
     * Monitoring views: the step whose diagnostic card a click pinned open. Hover still shows the
     * card of whatever is under the pointer; leaving it falls back to the pinned one, and a second
     * click on the step (or a click on the empty canvas, or Escape) unpins it.
     */
    @state() private pinnedId: string | null = null;
    /** A press that began on a node: the canvas's plain-click handling must not unpin what the click is about to toggle. */
    private nodePressed = false;
    /**
     * Pending close of the hover card. The card sits 8px below the node, so moving the pointer from
     * the node onto the card crosses a gap where neither is hovered; a short grace timer bridges it,
     * and the card's own mouseenter cancels the timer so it can be scrolled and read.
     */
    private hoverHideTimer?: ReturnType<typeof setTimeout>;
    @state() private showMeta = false;
    /** Whether the editing-gestures help popover is open. */
    @state() private showHelp = false;
    @state() private layoutError: string | null = null;
    /** When true, the graph overlays the whole viewport (expand button). */
    @state() private fullscreen = false;
    /**
     * When true, animated tokens flow along the sequence edges (BPMN token simulation). Off on
     * open — a workflow arrives paused, and the viewbar play button starts the animation.
     */
    @state() private flowOn = false;
    /** Token speed in px/second, adjustable via the viewbar slider. */
    @state() private flowSpeed = 260;
    /** Definition view: when on, nodes are tinted by their stopped/waiting task count (heatmap). */
    @state() private heatmapOn = false;
    /** Heatmap window: only tasks started within the last N days are counted. */
    @state() private heatDays = 30;
    /** Max windowed heat across nodes, recomputed each render so the tint scale is relative. */
    private heatMax = 0;

    // ── Token-flow animation state (driven by requestAnimationFrame, off the render path) ──
    private flowRaf = 0;
    private flowStartTs = 0;
    /** All root→sink paths; one is animated at a time, cycling. */
    private flowPaths: string[][] = [];
    private flowPathIndex = 0;
    /** nodes already pinged on the current path pass (so each pings once per pass). */
    private pulsedThisPath = new Set<string>();
    /** nodeId → timestamp of the last token arrival, for the ping effect. */
    private pulseAt: Record<string, number> = {};
    /** nodeId → ping colour ("" = default/primary, red on a failed attempt / error path). */
    private pulseColor: Record<string, string> = {};
    /** nodeId → how many times it has pinged on this pass (retry simulation counts attempts). */
    private pulseCount: Record<string, number> = {};
    /** the token's distance along the path on the previous frame, to detect guard-crossings once. */
    private flowPrevPosD = 0;

    // ── Focus interaction ───────────────────────────────────────────────────────
    /**
     * 'auto' cycles every path; 'reachable' (click a node) keeps that node's ancestors +
     * descendants and dims the rest; 'path' (alt+click) shows a single path through the node and
     * cycles to the next on each further alt+click. Both hold in a monitoring (process) view,
     * where the token animation is off — see focusSets().
     */
    private focusMode: "auto" | "reachable" | "path" = "auto";
    private focusNodeId: string | null = null;
    /** The paths currently animated — all of them, or the ones passing through the focus node. */
    private activePaths: string[][] = [];
    /** The focused sub-graph to keep lit, recomputed each render (null = nothing dims). */
    private focusPaint: {nodes: Set<string>; edges: Set<string>} | null = null;

    /** Distributed edge routes ("from->to" → polyline), set by renderEdges and reused by the
     * token (pathGeometry) and guard chips so they follow the exact painted lines. */
    private edgeCache = new Map<string, Pt[]>();

    /** compTargets memo, keyed by the steps array it was computed from (see compensationTargets). */
    private compTargetsCache = new Set<string>();
    private compTargetsFor: WorkflowStep[] | null = null;

    private draggingId: string | null = null;
    private dragOffset = {x: 0, y: 0};
    private svgEl: SVGSVGElement | null = null;
    /** Track which step ids already have an ELK-computed position so we only
     *  re-layout genuinely new nodes, not ones the user has repositioned. */
    private elkPositioned = new Set<string>();

    // ── Edge drawing (shift+drag = precondition, alt+drag = compensation) ────────
    /** The source node id while dragging a new line, else null. */
    private linkingFrom: string | null = null;
    /**
     * The guard chip under the pointer, by edge key (or `step:<id>` for a step-wide one).
     *
     * <p>Drives two things a class alone cannot: which chip renders last, and therefore which one
     * expands on top of its neighbours rather than underneath them.
     */
    @state() private guardHover: string | null = null;

    /** Which kind of line is being drawn: precondition (shift), compensation (alt), on-timeout (shift+alt). */
    @state() private linkingKind: LinkKind = "precondition";
    /** Live cursor position (scene coords) while drawing, for the rubber-band line. */
    @state() private linkCursor: Pt | null = null;
    /** The node currently hovered as a drop target while drawing. */
    @state() private linkHoverId: string | null = null;
    /**
     * The relation picked in the palette, while its link mode is on: a press on a step that may
     * start it begins the line (the same {@link startLink} as the modifier drags), released over
     * another step it links them; a click leaves the line on the cursor until a click on the target.
     */
    @state() private paletteLink: LinkKind | null = null;
    /** Palette link mode: the source was clicked (not dragged), so the next release picks the target. */
    private linkSticky = false;
    /** The click that ends a palette-link gesture must not also select the step under it. */
    private swallowNodeClick = false;

    // ── Zoom / pan viewport ─────────────────────────────────────────────────────
    /** Scene→screen transform: screen = scene * zoomK + pan. */
    @state() private zoomK = 1;
    @state() private panX = 0;
    @state() private panY = 0;
    /** Measured size of the visible canvas area (drives fit + minimap viewport rect). */
    @state() private viewW = 0;
    @state() private viewH = 0;
    private didInitialFit = false;
    private viewportSetup = false;
    private resizeObs?: ResizeObserver;
    /**
     * The reader has zoomed or panned by hand since the graph was last fitted. While false the
     * graph follows its container: hiding VS Code's Explorer after a file is open widens the panel,
     * and the fit made for the narrower one left the nodes huddled (or cut off) on one side. Once
     * the reader has chosen a viewport, a resize keeps it. The Fit button hands control back.
     */
    private viewTouched = false;
    /** Last measured size of the workspace (canvas + palette + step panel): the HOST's resize signal. */
    private hostW = 0;
    private hostH = 0;
    /** Background pan drag state. */
    private panning = false;
    private panMoved = false;
    /** Whether the node being pressed has actually been dragged anywhere since mousedown. */
    private dragMoved = false;
    private panStart = {x: 0, y: 0, panX: 0, panY: 0};
    /** True while dragging inside the minimap to scrub the viewport. */
    private miniDrag = false;
    /** The minimap folded away to a button — the reader's choice, remembered per browser. */
    @state() private minimapCollapsed = readMinimapCollapsed();

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    updated(changed: Map<string, unknown>) {
        if (changed.has("value")) {
            try {
                const root: WorkflowDefinition = JSON.parse(this.value);
                const parsed = (this.bodyFrames?.length ?? 0) ? this.reopenBodiesIn(root) : root;
                // Detect if the step list changed so we re-run ELK
                const oldIds = new Set((this.wf.steps ?? []).map(s => s.id));
                const newIds = new Set((parsed.steps ?? []).map(s => s.id));
                const structureChanged =
                    oldIds.size !== newIds.size ||
                    [...newIds].some(id => !oldIds.has(id)) ||
                    [...newIds].some(id => {
                        const oldStep = (this.wf.steps ?? []).find(s => s.id === id);
                        const newStep = (parsed.steps ?? []).find(s => s.id === id);
                        return oldStep && newStep &&
                            preconditionsOf(oldStep).join(",") !== preconditionsOf(newStep).join(",");
                    });
                this.wf = normaliseLegacyStatus(parsed);
                // Before any layout runs: what the file says wins over what ELK would decide. Pinned
                // as well as placed, so the run below only has to find room for the steps the file
                // says nothing about — a step added since the arrangement was made, or one a DYNAMIC
                // step injected into a running process.
                // While a forEach is expanded the file's arrangement is set aside (it is restored on
                // collapse) — re-pinning it here, on every poll, would pull the expanded layout apart.
                if (this.expanded.size === 0 && (this.bodyFrames?.length ?? 0) === 0) this.adoptLayout(this.wf.layout);
                if (structureChanged || !this.layoutReady) {
                    this.didInitialFit = false;   // re-fit the new graph in view
                    this.runElkLayout();
                }
            } catch {
                /* keep previous */
            }
        }
        // Keyed on the graph itself, not on the `value` attribute it may have arrived in. An edit
        // made in the editor — a node added, deleted, or rewired — changes `wf` and never touches
        // `value`, so deriving these from `value` left the animation cycling the paths of the graph
        // as it was before the edit, alt+click cycling paths through nodes that were gone, and new
        // nodes on no path at all. It only looked intermittent because a host that echoes the
        // edited document back re-set `value` and papered over it — unless the round trip produced
        // the identical JSON, in which case nothing was pushed and the staleness stuck.
        if (changed.has("wf")) {
            this.refreshFlowPaths();
        }
        if (changed.has("debugStoppedStepId") && this.debugStoppedStepId) this.revealStep(this.debugStoppedStepId);
        if (changed.has("overlay")) {
            let data: Record<string, StepOverlay> = {};
            try {
                data = this.overlay ? JSON.parse(this.overlay) : {};
            } catch {
                data = {};
            }
            // Keyed by the outer level's step ids: inside a body it would paint the wrong nodes.
            if ((this.bodyFrames?.length ?? 0)) this.bodyFrames[0].overlayData = data;
            else this.overlayData = data;
            // An expanded forEach is as tall as its iterations: when they arrive (or the node stops
            // having any), the boxes changed size and the layout has to make room again.
            if (this.expanded.size > 0 && this.layoutReady && this.currentExpansionSignature() !== this.expansionSignature) {
                void this.layoutForExpansion();
            }
        }
        // Keep the token-flow loop in sync with the toggle and layout readiness. A monitoring
        // overlay turns the graph into a live monitor, so the simulation steps aside for it.
        if (this.flowOn && this.layoutReady && !this.isMonitoring()) this.startFlow();
        else this.stopFlow();

        // The canvas only exists once layout is ready — wire up viewport measuring/zoom then.
        this.ensureViewportSetup();

        // Once the layout is ready and the viewport is measured, fit the whole graph in view once.
        if (this.layoutReady && !this.layoutPending && this.viewW > 0 && this.viewH > 0 && !this.didInitialFit && this.graphBounds()) {
            this.didInitialFit = true;
            this.fitToView();
        }

        // Expanding/collapsing resizes the canvas to a whole new box; re-measure and auto-fit so the
        // graph fills the new viewport instead of keeping its previous pan/zoom. rAF lets the
        // fullscreen layout settle first; reading clientWidth/Height forces the reflow it needs.
        if (changed.has("fullscreen") && this.layoutReady) {
            requestAnimationFrame(() => {
                const wrap = (this.renderRoot as ParentNode)
                    .querySelector(".canvas-wrap") as HTMLElement | null;
                if (wrap) { this.viewW = wrap.clientWidth; this.viewH = wrap.clientHeight; }
                this.fitToView();
            });
        }
    }

    /** Attach the resize observer and wheel-zoom to the canvas once it is in the DOM (idempotent). */
    private ensureViewportSetup() {
        if (this.viewportSetup) return;
        const root = this.renderRoot as ParentNode;
        const svg = root.querySelector("svg.canvas") as SVGSVGElement | null;
        const wrap = root.querySelector(".canvas-wrap") as HTMLElement | null;
        if (!svg || !wrap) return;
        this.viewportSetup = true;
        this.svgEl = svg;
        // The canvas is measured for the fit; the workspace around it says whether the HOST changed
        // size. Opening the step panel narrows the canvas but not the workspace, and re-fitting on
        // every selection would rescale the graph under the pointer that just clicked it.
        const host = (root.querySelector(".workspace") as HTMLElement | null) ?? wrap;
        const measure = () => this.onViewportResize(
            {w: wrap.clientWidth, h: wrap.clientHeight}, {w: host.clientWidth, h: host.clientHeight});
        measure();
        this.resizeObs = new ResizeObserver(measure);
        this.resizeObs.observe(wrap);
        if (host !== wrap) this.resizeObs.observe(host);
        // Native listener (not @wheel) so we can preventDefault the page scroll while zooming.
        svg.addEventListener("wheel", this.onWheel, {passive: false});
    }

    /**
     * Records the canvas size and, when the host itself changed size, re-fits the graph — unless the
     * reader has zoomed or panned by hand, whose viewport is kept as they left it.
     */
    private onViewportResize(view: {w: number; h: number}, host: {w: number; h: number}) {
        this.viewW = view.w;
        this.viewH = view.h;
        const hostChanged = host.w !== this.hostW || host.h !== this.hostH;
        if (host.w !== this.workspaceWidth) this.workspaceWidth = host.w; // the properties panel docks or floats by it
        this.hostW = host.w;
        this.hostH = host.h;
        if (!hostChanged || !this.didInitialFit || this.viewTouched) return;
        if (!this.layoutReady || this.layoutPending || view.w === 0 || view.h === 0) return;
        this.fitToView();
    }

    /**
     * Follows the HOST's theme. Nobody set `dark` on the graph inside a Mateu console, so under a
     * dark console it stayed a white board with white cards. The theme a page declares is a
     * `theme` attribute — Lumo's `<html theme="dark">`, which Mateu's theme toggle flips, or a
     * scoped one on an ancestor (Mateu's `mateu-ui[theme]`) — so the nearest such attribute up the
     * tree, across shadow roots, decides. A page that declares none (a renderer without a dark
     * mode, an IDE plugin that sets `dark` itself) is left exactly as it was.
     */
    private themeObs?: MutationObserver;

    connectedCallback() {
        super.connectedCallback();
        if (!this.readOnly) { void this.loadAgentCatalogue(); void this.loadConnectorCatalogue(); }
        this.syncThemeFromHost();
        this.themeObs = new MutationObserver(() => this.syncThemeFromHost());
        this.themeObs.observe(document.documentElement, {attributes: true, attributeFilter: ["theme", "class"]});
    }

    private syncThemeFromHost() {
        const declared = hostThemeOf(this);
        if (declared != null && declared !== this.dark) this.dark = declared;
    }

    disconnectedCallback() {
        super.disconnectedCallback();
        this.themeObs?.disconnect();
        this.stopFlow();
        this.cancelHoverHide();
        this.resizeObs?.disconnect();
        this.svgEl?.removeEventListener("wheel", this.onWheel);
        document.removeEventListener("fullscreenchange", this.onFullscreenChange);
    }

    /**
     * Expands through the Fullscreen API rather than by positioning ourselves over the page.
     *
     * <p>`position: fixed` is relative to the viewport only while no ancestor establishes a
     * containing block for it, and a transform, a filter, `perspective` or `contain` on any
     * ancestor does — which a page of cards, tabs and panels has somewhere almost by definition.
     * Expanded inside the process detail, the graph covered its own card and stopped there. The
     * top layer has no ancestors.
     *
     * <p>Kept working if the request is refused (an iframe without `allowfullscreen`, a browser
     * that requires a different gesture): the class-based overlay is still there and still better
     * than nothing.
     */
    private async toggleFullscreen() {
        const wanted = !this.fullscreen;
        this.fullscreen = wanted;                 // the fallback overlay, and the button's icon
        try {
            if (wanted) {
                document.addEventListener("fullscreenchange", this.onFullscreenChange);
                await this.requestFullscreen?.();
            } else if (document.fullscreenElement === this) {
                await document.exitFullscreen?.();
            }
        } catch {
            // Refused: the class-based overlay above stands in for it.
        }
    }

    /** Esc leaves fullscreen without going through our button; the icon has to follow. */
    private onFullscreenChange = () => {
        const active = document.fullscreenElement === this;
        if (this.fullscreen !== active) {
            this.fullscreen = active;
        }
        if (!active) {
            document.removeEventListener("fullscreenchange", this.onFullscreenChange);
        }
    };

    // ── ELK layout ────────────────────────────────────────────────────────────

    /**
     * Everything the layout has to know about, which is more than the flow.
     *
     * <p>One edge per precondition — a step with several incoming preconditions gets several edges
     * into it — <b>and one per rollback pointer</b>. The rollback edges used to be drawn but never
     * laid out, and a compensation step declares no preconditions, so ELK saw nodes with no edges
     * at all: it stacked them in the first layer, at the far left, and each rollback line was then
     * drawn from somewhere in the middle of the flow back across everything in front of it.
     *
     * <p>Given the edge, ELK puts a compensation in the layer after the step it undoes — to its
     * right, where the eye goes to look for it — and routes around what is already there. It costs
     * no width of its own: a compensation lands in the layer its predecessor's successor occupies,
     * stacked above or below it rather than beyond it.
     *
     * <p>The same goes for the on-timeout branch: what a step falls back to when it gives up is
     * its consequence, so it belongs beside it or after it. Without the edge the branch was
     * another node ELK saw no reason to place anywhere in particular, so it landed in the first
     * layer — the timeout of a step half-way through the flow drawn to the left of the start.
     * With it, the branch sits in the layer after the step that timed out, at about its height,
     * and the line is a short hop rather than a return trip across the drawing.
     *
     * <p>Sequence edges carry a higher direction priority so the flow stays the straight line
     * through the middle and the rollback and timeout edges are the ones that bend.
     */
    private layoutEdges(steps: WorkflowStep[]): ElkExtendedEdge[] {
        const ids = new Set(steps.map(s => s.id));
        const targets = compTargets(steps);
        const timeouts = timeoutRoutes(steps);
        const flow = steps.flatMap(s =>
            flowLinksOf(s, targets, timeouts)
                .map(l => l.stepId)
                .filter(from => ids.has(from))
                .map(from => ({
                    id: `${from}->${s.id}`,
                    sources: [from],
                    targets: [s.id],
                    layoutOptions: {"elk.layered.priority.direction": "10"},
                } as ElkExtendedEdge)));
        const rollback = steps
            .filter(s => s.compensable && s.compensationStepId && ids.has(s.compensationStepId))
            .map(s => ({
                id: `${s.id}~>${s.compensationStepId}`,
                sources: [s.id],
                targets: [s.compensationStepId!],
                layoutOptions: {"elk.layered.priority.direction": "0"},
            } as ElkExtendedEdge));
        // A collapsed group's members' compensations: laid out from the card, as their lines are drawn.
        rollback.push(...steps.flatMap(s => (s.groupCompensationStepIds ?? [])
            .filter(to => ids.has(to))
            .map(to => ({
                id: `${s.id}~>${to}`,
                sources: [s.id],
                targets: [to],
                layoutOptions: {"elk.layered.priority.direction": "0"},
            } as ElkExtendedEdge))));
        const timeout = steps.flatMap(s => timeoutTargets(s)
            .filter(to => ids.has(to) && to !== s.id)
            .map(to => ({
                id: `${s.id}~t~${to}`,
                sources: [s.id],
                targets: [to],
                layoutOptions: {"elk.layered.priority.direction": "0"},
            } as ElkExtendedEdge)));
        const fallback = steps
            .filter(s => s.onErrorStepId && ids.has(s.onErrorStepId) && s.onErrorStepId !== s.id)
            .map(s => ({
                id: `${s.id}~e~${s.onErrorStepId}`,
                sources: [s.id],
                targets: [s.onErrorStepId!],
                layoutOptions: {"elk.layered.priority.direction": "0"},
            } as ElkExtendedEdge));
        const collapsedRoutes = steps.flatMap(s => (s.groupRouteStepIds ?? [])
            .filter(to => !timeoutTargets(s).includes(to) && ids.has(to))
            .map(to => ({
                id: `${s.id}~t~${to}`,
                sources: [s.id],
                targets: [to],
                layoutOptions: {"elk.layered.priority.direction": "0"},
            } as ElkExtendedEdge)));
        // An open group's routes leave from its frame, as the collapsed card's leave from the card: without
        // them ELK sees nothing leading to the route's target and lays it out anywhere.
        const open = this.openGroupIds(steps);
        const groupRoutes = (this.wf.groups ?? [])
            .filter(g => open.has(g.id))
            .flatMap(g => groupRouteTargets(g)
                .filter(to => ids.has(to) && steps.find(m => m.id === to)?.group !== g.id)
                .map(to => ({
                    id: `${GROUP_FRAME_PREFIX}${g.id}~t~${to}`,
                    sources: [GROUP_FRAME_PREFIX + g.id],
                    targets: [to],
                    layoutOptions: {"elk.layered.priority.direction": "0"},
                } as ElkExtendedEdge)));
        return [...flow, ...rollback, ...timeout, ...fallback, ...collapsedRoutes, ...groupRoutes];
    }

    /** The open (not collapsed) step groups with at least one member among the steps drawn. */
    private openGroupIds(steps: WorkflowStep[]): Set<string> {
        const declared = new Set((this.wf.groups ?? []).map(g => g.id));
        const open = new Set<string>();
        for (const s of steps) if (s.group && declared.has(s.group) && !this.collapsedGroups.has(s.group)) open.add(s.group);
        return open;
    }

    /** ELK's nodes: each step, with the members of an open group nested in a frame node of their own. */
    private layoutChildren(steps: WorkflowStep[]): ElkNode[] {
        const open = this.openGroupIds(steps);
        const nodeOf = (s: WorkflowStep): ElkNode => { const {w, h} = this.sizeOfStep(s); return {id: s.id, width: w, height: h}; };
        const out: ElkNode[] = [];
        const frames = new Map<string, ElkNode>();
        for (const s of steps) {
            if (!s.group || !open.has(s.group)) { out.push(nodeOf(s)); continue; }
            let frame = frames.get(s.group);
            if (!frame) {
                frame = {id: GROUP_FRAME_PREFIX + s.group, children: [],
                    layoutOptions: {
                        "elk.padding": `[top=${GROUP_FRAME_PAD + GROUP_FRAME_HEAD},left=${GROUP_FRAME_PAD},bottom=${GROUP_FRAME_PAD + 14},right=${GROUP_FRAME_PAD}]`,
                        "elk.spacing.nodeNode": "45",
                        "elk.layered.spacing.nodeNodeBetweenLayers": "70",
                    }};
                frames.set(s.group, frame);
                out.push(frame);
            }
            frame.children!.push(nodeOf(s));
        }
        return out;
    }

    private async runElkLayout() {
        const generation = ++this.layoutGeneration;
        this.layoutPending = true;
        const steps = this.viewSteps();
        if (steps.length === 0) {
            this.positions = {};
            this.layoutReady = true;
            this.layoutPending = false;
            return;
        }

        const graph: ElkNode = {
            id: "root",
            layoutOptions: {
                "elk.algorithm": "layered",
                "elk.direction": "RIGHT",
                "elk.spacing.nodeNode": "45",
                "elk.layered.spacing.nodeNodeBetweenLayers": "90",
                "elk.layered.spacing.edgeNodeBetweenLayers": "25",
                "elk.spacing.edgeNode": "18",
                "elk.spacing.edgeEdge": "12",
                "elk.edgeRouting": "ORTHOGONAL",
                "elk.layered.nodePlacement.strategy": "BRANDES_KOEPF",
                // An open step group is a compound node, so its frame holds its steps and nothing else.
                ...(this.openGroupIds(steps).size > 0 ? {"elk.hierarchyHandling": "INCLUDE_CHILDREN"} : {}),
            },
            children: this.layoutChildren(steps),
            edges: this.layoutEdges(steps),
        };

        try {
            const elk = await getElk();
            const laid = await elk.layout(graph);
            if (generation !== this.layoutGeneration) return;
            const newPositions: Record<string, NodePos> = {...this.positions};
            // A group's members come back relative to its frame: lifted to the scene's coordinates.
            const flat: ElkNode[] = [];
            for (const child of laid.children ?? []) {
                if (child.id.startsWith(GROUP_FRAME_PREFIX)) {
                    for (const m of child.children ?? []) flat.push({...m, x: (m.x ?? 0) + (child.x ?? 0), y: (m.y ?? 0) + (child.y ?? 0)});
                } else flat.push(child);
            }
            for (const child of flat) {
                // Only override position for nodes not manually repositioned
                if (!this.elkPositioned.has(child.id) || !newPositions[child.id]) {
                    newPositions[child.id] = {
                        x: (child.x ?? 0) + PAD,
                        y: (child.y ?? 0) + PAD,
                    };
                    this.elkPositioned.add(child.id);
                }
            }
            this.positions = newPositions;
            this.layoutReady = true;
            this.layoutError = null;
        } catch (e) {
            if (generation !== this.layoutGeneration) return;
            this.layoutError = (e as Error)?.message ?? "ELK layout failed";
            this.layoutReady = true;
        } finally {
            if (generation === this.layoutGeneration) this.layoutPending = false;
        }
    }

    // ── Mutation helpers ──────────────────────────────────────────────────────

    private emit() {
        const json = JSON.stringify(this.composeRoot(), null, 2);
        this.dispatchEvent(new CustomEvent("value-changed", {detail: {value: json}, bubbles: true, composed: true}));
    }

    /**
     * Whether this workflow carries a hand-made arrangement. The graph has two modes and this is
     * the switch between them: an arranged workflow is drawn where its file says, an unarranged one
     * wherever ELK puts it today.
     */
    private isArranged(): boolean {
        return !!this.wf.layout && Object.keys(this.wf.layout).length > 0;
    }

    /** Takes the positions a file declares as given, and pins them so a layout run leaves them be. */
    private adoptLayout(layout?: Record<string, NodePos>) {
        if (!layout) return;
        const adopted: Record<string, NodePos> = {...this.positions};
        for (const [id, pos] of Object.entries(layout)) {
            if (!pos || typeof pos.x !== "number" || typeof pos.y !== "number") continue;
            adopted[id] = {x: pos.x, y: pos.y};
            this.elkPositioned.add(id);
        }
        this.positions = adopted;
    }

    /**
     * Writes the current arrangement into the definition and emits it, so the host can persist it.
     *
     * <p>Every step's position goes in, not only the ones just dragged. Half an arrangement is
     * worse than none: the steps the file did not mention would be re-placed by whatever ELK
     * decided on the viewer's machine, landing on top of the ones it did, and the author would be
     * the only person ever to see the graph they arranged. So arranging is all-or-nothing — which
     * is also why an untouched workflow keeps no `layout` key at all and its file does not change.
     *
     * <p>Rounded to whole pixels. A drag that lands a fraction of a pixel away is not a change
     * anybody should have to read in a diff.
     */
    private captureLayout() {
        const layout: Record<string, NodePos> = {};
        for (const step of this.wf.steps ?? []) {
            const pos = this.positions[step.id];
            if (pos) layout[step.id] = {x: Math.round(pos.x), y: Math.round(pos.y)};
        }
        this.wf = {...this.wf, layout};
        this.emit();
    }

    private updateWf(patch: Partial<WorkflowDefinition>) {
        this.wf = {...this.wf, ...patch};
        this.emit();
    }

    private updateStep(id: string, patch: Partial<WorkflowStep>) {
        const steps = this.wf.steps.map(s => s.id === id ? {...s, ...patch} : s);
        const oldStep = this.wf.steps.find(s => s.id === id);
        const newStep = steps.find(s => s.id === id);
        const edgeChanged = !!oldStep && !!newStep &&
            preconditionsOf(oldStep).join(",") !== preconditionsOf(newStep).join(",");
        this.wf = {...this.wf, steps};
        if (edgeChanged) {
            // An arranged workflow keeps its arrangement: rewiring changes which lines are drawn,
            // not where the author decided the boxes go. Only an unarranged graph re-flows — which
            // is what every graph used to do, and what made arranging one pointless, since the next
            // link you drew put it all back.
            if (!this.isArranged()) this.elkPositioned.clear();
            this.runElkLayout();
        }
        this.emit();
    }

    /**
     * Adds or removes one incoming precondition. Normalises onto the plural
     * `preconditionStepIds` (and clears the singular `preconditionStepId`) so a step can have
     * any number of inputs; an empty set drops the field entirely.
     */
    private togglePrecondition(step: WorkflowStep, otherId: string, checked: boolean) {
        const links = linksOf(step).filter(l => l.stepId !== otherId);
        if (checked) links.push({stepId: otherId});
        this.writeLinks(step.id, links);
    }

    /** Sets the guard on one link, dropping the field when it is cleared. */
    private setGuard(step: WorkflowStep, fromId: string, expression: string) {
        const trimmed = expression.trim();
        this.writeLinks(step.id, linksOf(step).map(l =>
            l.stepId === fromId ? {stepId: l.stepId, expression: trimmed || undefined} : l));
    }

    /**
     * Writes the links back in the one shape that can hold a guard, and clears the two older
     * spellings so a definition never says the same thing twice in two places. A step left with no
     * links drops the field entirely rather than carrying an empty array.
     */
    private writeLinks(stepId: string, links: Precondition[]) {
        this.updateStep(stepId, {
            preconditions: links.length ? links : undefined,
            preconditionStepIds: undefined,
            preconditionStepId: undefined,
        });
    }

    /**
     * Creates a step of a chosen type at a scene point — how the palette makes nodes. It keeps the
     * drop position: the node is pinned there (added to {@code elkPositioned}) so the layout run
     * that follows the edit routes edges around it instead of relaying the whole graph out from
     * under the author's hand.
     */
    private addStepOfType(type: StepType, at: Pt) {
        const id = newId();
        const pretty = type.charAt(0) + type.slice(1).toLowerCase().replace(/_/g, " ");
        const step: WorkflowStep = {id, type, name: "New " + pretty};
        if (type === "AGENT") { step.agent = {ref: "", input: {}, outputVariable: "assessment"}; step.timeout = 300000; step.retries = 0; }
        this.wf = {...this.wf, steps: [...(this.wf.steps ?? []), step]};
        const {w, h} = sizeOf(type);
        this.positions = {
            ...this.positions,
            // Where it was dropped, even above or left of the other nodes: the canvas grows to its bounds.
            [id]: {x: at.x - w / 2, y: at.y - h / 2},
        };
        this.elkPositioned.add(id);   // the author placed it — ELK must not move it
        this.selectedEdge = null;
        this.selectedId = id;
        // Dropping a node onto an arranged graph is itself an arrangement — the author chose where
        // it lands. On an unarranged one it is not, and the file stays free of coordinates.
        if (this.isArranged()) this.captureLayout(); else this.emit();
    }

    /**
     * Creates a step linked as a successor of an existing node — a palette drop onto that node.
     * The new node gets a precondition on the target, so a line runs target → new, and is placed
     * just to its right (pinned, so a later layout run leaves it there).
     */
    private addStepConnectedTo(fromId: string, type: StepType) {
        const from = this.wf.steps.find(s => s.id === fromId);
        if (!from) return;
        const id = newId();
        const pretty = type.charAt(0) + type.slice(1).toLowerCase().replace(/_/g, " ");
        const step: WorkflowStep = {id, type, name: "New " + pretty};
        if (type === "AGENT") { step.agent = {ref: "", input: {}, outputVariable: "assessment"}; step.timeout = 300000; step.retries = 0; }
        // START never has an incoming link; everything else is wired as a successor of the target.
        if (type !== "START") step.preconditions = [{stepId: fromId}];
        this.wf = {...this.wf, steps: [...(this.wf.steps ?? []), step]};
        const fromPos = this.positions[fromId];
        if (fromPos) {
            const fs = sizeOf(from.type);
            const ns = sizeOf(type);
            this.positions = {
                ...this.positions,
                [id]: {x: fromPos.x + fs.w + 90, y: Math.max(0, fromPos.y + (fs.h - ns.h) / 2)},
            };
            this.elkPositioned.add(id);   // placed by the author relative to its predecessor
        }
        this.selectedEdge = null;
        this.selectedId = id;
        if (this.isArranged()) this.captureLayout(); else this.emit();
    }

    /**
     * Begins a pointer-driven palette drag. Native HTML5 drag-and-drop is unreliable inside the
     * IntelliJ JCEF webview, so the palette places nodes with plain mouse events instead — which
     * work identically in both the VSCode webview and JCEF.
     */
    private startPaletteDrag(e: MouseEvent, type: StepType) {
        if (this.readOnly) return;
        e.preventDefault();
        if (this.paletteLink) this.cancelPaletteLink();
        this.palettePlacing = type;
        this.paletteGhost = {x: e.clientX, y: e.clientY};
        this.paletteHoverNode = null;
        this.svgEl = (this.renderRoot as ParentNode).querySelector("svg.canvas") as SVGSVGElement | null;
        window.addEventListener("mousemove", this.onPaletteMove);
        window.addEventListener("mouseup", this.onPaletteUp);
    }

    private onPaletteMove = (e: MouseEvent) => {
        if (!this.palettePlacing) return;
        this.paletteGhost = {x: e.clientX, y: e.clientY};
        this.paletteHoverNode = this.svgEl ? this.nodeAtPoint(this.toSvgPoint(e)) : null;
    };

    private onPaletteUp = (e: MouseEvent) => {
        const type = this.palettePlacing;
        const overNode = this.paletteHoverNode;
        window.removeEventListener("mousemove", this.onPaletteMove);
        window.removeEventListener("mouseup", this.onPaletteUp);
        this.palettePlacing = null;
        this.paletteGhost = null;
        this.paletteHoverNode = null;
        if (!type || !this.svgEl) return;
        const rect = this.svgEl.getBoundingClientRect();
        const inside = e.clientX >= rect.left && e.clientX <= rect.right
                    && e.clientY >= rect.top && e.clientY <= rect.bottom;
        if (!inside) return;                                   // released off the canvas — no-op
        if (overNode) this.addStepConnectedTo(overNode, type);
        else this.addStepOfType(type, this.toSvgPoint(e));
    };

    /** The node whose box contains a scene point, or null. */
    private nodeAtPoint(pt: Pt): string | null {
        for (const s of this.viewSteps()) {
            const b = this.boxForId(s.id);
            if (b && Math.abs(pt.x - b.x) <= b.w / 2 && Math.abs(pt.y - b.y) <= b.h / 2) return s.id;
        }
        return null;
    }

    /**
     * Removes a step and every reference any other step held to it.
     *
     * <p>A step id is referenced from three places, and a leftover in any of them is a definition
     * that no longer loads: {@code preconditionStepId}, {@code preconditionStepIds}, and the
     * {@code compensationStepId} of a compensable step. The last one used to be missed, which
     * left a step pointing its rollback at something that was not there any more.
     *
     * <p>An emptied precondition list drops the field rather than persisting as `[]`, so deleting
     * the only input of a step leaves the same JSON as never having given it one. {@code
     * compensable} is left alone: whether the step still means to roll back is the author's call,
     * and the dangling half — the id — is what had to go.
     */
    private deleteStep(id: string) {
        this.wf = {
            ...this.wf,
            steps: this.wf.steps
                .filter(s => s.id !== id)
                .map(s => {
                    const next = {...s};
                    if (next.preconditionStepId === id) next.preconditionStepId = undefined;
                    if (next.preconditionStepIds) {
                        const kept = next.preconditionStepIds.filter(p => p !== id);
                        next.preconditionStepIds = kept.length ? kept : undefined;
                    }
                    if (next.preconditions) {
                        const kept = next.preconditions.filter(p => p.stepId !== id);
                        next.preconditions = kept.length ? kept : undefined;
                    }
                    if (next.compensationStepId === id) next.compensationStepId = undefined;
                    if (next.onTimeoutStepId === id) next.onTimeoutStepId = undefined;
                    return next;
                }),
        };
        const {[id]: _, ...rest} = this.positions;
        this.positions = rest;
        this.elkPositioned.delete(id);
        if (this.selectedId === id) this.selectedId = null;
        this.selectedEdge = null;      // it may have been an edge of the step just removed
        this.runElkLayout();
        // Its coordinates go with it, rather than being left behind for a step id that no longer
        // exists. Nothing breaks if they linger — a stale entry is ignored — but a file should not
        // accumulate the ghosts of deleted steps.
        if (this.isArranged()) this.captureLayout(); else this.emit();
    }

    /**
     * Removes one connection, leaving both steps in place: a sequence edge is one precondition of
     * its target, a compensation edge is the rollback pointer of its source.
     */
    private deleteEdge(edge: {from: string; to: string; comp: boolean; timeout: boolean}) {
        if (edge.comp) {
            // Drop the whole compensation: the pointer and the flag that says there is one.
            this.updateStep(edge.from, {compensationStepId: undefined, compensable: undefined});
        } else if (edge.timeout) {
            // Drop the on-timeout route (leave the step's timeout alone — it may still be wanted).
            this.updateStep(edge.from, {onTimeoutStepId: undefined});
        } else {
            const target = this.wf.steps.find(s => s.id === edge.to);
            if (target) {
                this.writeLinks(edge.to, linksOf(target).filter(l => l.stepId !== edge.from));
            }
        }
        this.selectedEdge = null;
    }

    /**
     * What the Delete key removes: the selected connection, or the selected step and every
     * reference to it. Nothing at all in a read-only view, and nothing while the caret is in a
     * field of the side panel — where Delete means delete a character, and taking the step out
     * from under someone editing its name would be the worst possible reading of the key.
     */
    private onKeyDown(e: KeyboardEvent) {
        const target = e.composedPath()[0] as HTMLElement | undefined;
        const tag = target?.tagName?.toLowerCase();
        if (tag === "input" || tag === "textarea" || tag === "select" || target?.isContentEditable) {
            return;
        }
        // Cmd (macOS) / Ctrl: + (or =, the same key unshifted) zooms in, - out, 0 fits the graph.
        if ((e.metaKey || e.ctrlKey) && !e.altKey) {
            const zoom = e.key === "+" || e.key === "=" || e.code === "NumpadAdd" ? () => this.zoomIn()
                : e.key === "-" || e.key === "_" || e.code === "NumpadSubtract" ? () => this.zoomOut()
                : e.key === "0" || e.code === "Numpad0" ? () => this.zoomToFit() : null;
            if (zoom) { e.preventDefault(); e.stopPropagation(); zoom(); return; }
        }
        // "/" puts the caret in the palette's search box (no field has focus here: see above).
        if (e.key === "/" && !this.readOnly && !e.metaKey && !e.ctrlKey && !e.altKey) {
            e.preventDefault();
            this.focusPaletteSearch();
            return;
        }
        if (e.key === "Escape" && (this.paletteLink || this.linkingFrom)) {
            e.preventDefault();
            this.cancelPaletteLink();
            return;
        }
        if (e.key === "Escape" && this.pinnedId) {
            e.preventDefault();
            this.pinnedId = null;
            return;
        }
        if (e.key === "Escape" && (this.bodyFrames?.length ?? 0) && !this.palettePlacing && !this.linkCursor) {
            e.preventDefault();
            this.leaveBody();
            return;
        }
        if (e.key === "F9" && Array.isArray(this.breakpoints) && this.selectedId && !e.metaKey && !e.ctrlKey && !e.altKey) {
            e.preventDefault();
            e.stopPropagation();
            this.toggleBreakpoint(this.selectedId);
            return;
        }
        if (this.readOnly || (e.key !== "Delete" && e.key !== "Backspace")) return;
        if (this.selectedEdge) {
            e.preventDefault();
            this.deleteEdge(this.selectedEdge);
        } else if (this.selectedId) {
            e.preventDefault();
            this.deleteStep(this.selectedId);
        }
    }

    // ── Drag & drop ───────────────────────────────────────────────────────────

    private onNodeMouseDown(e: MouseEvent, id: string) {
        this.nodePressed = true;
        this.swallowNodeClick = false;
        const type = this.wf.steps.find(s => s.id === id)?.type;
        // A relation picked in the palette: the press starts its line, from a step that may have it.
        // While a clicked source waits for its target, the press is left to the release that follows.
        if (this.paletteLink && !this.readOnly) {
            if (!this.linkingFrom && type && canStartLink(this.paletteLink, type)) {
                this.startLink(e, id, this.paletteLink);
            } else {
                e.preventDefault();
                e.stopPropagation();
            }
            return;
        }
        // shift+drag = precondition; alt+drag = compensation; shift+alt+drag = on-timeout. The two
        // task-only links start only from a step type that can have them (does work / can time out).
        if (e.shiftKey && e.altKey) {
            if (!this.readOnly && type && canStartLink("timeout", type)) this.startLink(e, id, "timeout");
            return;
        }
        if (e.shiftKey) { if (!this.readOnly) this.startLink(e, id, "precondition"); return; }
        if (e.altKey) {
            if (!this.readOnly && type && canStartLink("compensation", type)) this.startLink(e, id, "compensation");
            return;
        }
        if (this.readOnly) return;
        e.preventDefault();
        this.draggingId = id;
        this.dragMoved = false;
        const pos = this.positions[id] ?? {x: 0, y: 0};
        const pt = this.toSvgPoint(e);
        this.dragOffset = {x: pt.x - pos.x, y: pt.y - pos.y};
        this.svgEl = (e.currentTarget as SVGElement).closest("svg") as SVGSVGElement;
        window.addEventListener("mousemove", this.onMouseMove);
        window.addEventListener("mouseup", this.onMouseUp);
    }

    private onMouseMove = (e: MouseEvent) => {
        if (!this.draggingId || !this.svgEl) return;
        const pt = this.toSvgPoint(e);
        // No floor at 0: a node can go above or left of where the graph started (layout x/y are plain
        // integers, negatives included), and the canvas follows the graph's own bounds. Clamping here
        // stopped a node at the top edge, so a step could not be put above the first one.
        const next = {
            x: pt.x - this.dragOffset.x,
            y: pt.y - this.dragOffset.y,
        };
        const pos = this.positions[this.draggingId];
        // A press that does not move the node (a click to select it) is not an arrangement.
        if (pos && Math.round(pos.x) === Math.round(next.x) && Math.round(pos.y) === Math.round(next.y)) return;
        this.dragMoved = true;
        // Mark as manually positioned so ELK won't override it next run
        this.elkPositioned.add(this.draggingId);
        this.positions = {...this.positions, [this.draggingId]: next};
    };

    private onMouseUp = () => {
        const moved = this.draggingId;
        this.draggingId = null;
        window.removeEventListener("mousemove", this.onMouseMove);
        window.removeEventListener("mouseup", this.onMouseUp);
        // On the way up, not on every frame of the way across: emitting from onMouseMove would ask
        // the host to rewrite the file a few hundred times for one drag. Only when the node really
        // moved: a click that selects a node used to write the whole `layout` block into a file
        // nobody had arranged.
        const dragged = this.dragMoved;
        this.dragMoved = false;
        if (moved && dragged) this.captureLayout();
    };

    // ── Edge drawing ────────────────────────────────────────────────────────────

    private startLink(e: MouseEvent, id: string, kind: LinkKind) {
        e.preventDefault();
        e.stopPropagation(); // don't let the canvas start a pan
        this.svgEl = (e.currentTarget as SVGElement).closest("svg") as SVGSVGElement;
        this.linkingFrom = id;
        this.linkingKind = kind;
        this.linkCursor = this.toSvgPoint(e);
        this.linkHoverId = null;
        window.addEventListener("mousemove", this.onLinkMove);
        window.addEventListener("mouseup", this.onLinkUp);
    }

    private onLinkMove = (e: MouseEvent) => {
        if (!this.linkingFrom) return;
        this.linkCursor = this.toSvgPoint(e);
        this.linkHoverId = this.nodeAt(this.linkCursor);
    };

    private onLinkUp = () => {
        const from = this.linkingFrom, to = this.linkHoverId, kind = this.linkingKind;
        const fromPalette = this.paletteLink !== null;
        // Palette link mode, released before reaching another step (a click on the source): the
        // line stays on the cursor and the next release, over the target, completes it.
        if (fromPalette && from && !to && !this.linkSticky) {
            this.linkSticky = true;
            this.swallowNodeClick = true;
            return;
        }
        this.endLink();
        if (fromPalette) {                 // one relation per pick, like one step per palette drag
            this.paletteLink = null;
            this.swallowNodeClick = true;
        }
        if (from && to && from !== to) {
            if (kind === "compensation") this.createCompensationLink(from, to);
            else if (kind === "timeout") this.createTimeoutLink(from, to);
            else if (kind === "loop") this.createLoopBackLink(from, to);
            else this.createLink(from, to);
        }
    };

    /** Drops the line being drawn, if any, and stops following the pointer. */
    private endLink() {
        this.linkingFrom = null;
        this.linkingKind = "precondition";
        this.linkCursor = null;
        this.linkHoverId = null;
        this.linkSticky = false;
        window.removeEventListener("mousemove", this.onLinkMove);
        window.removeEventListener("mouseup", this.onLinkUp);
    }

    /** Leaves palette link mode (Escape, a click on the empty canvas, a second click on the item). */
    private cancelPaletteLink() {
        this.endLink();
        this.paletteLink = null;
    }

    /**
     * Picks a relation in the palette (or drops it, picked again). Plain mouse events, like the
     * step drag: native drag-and-drop is unreliable in IntelliJ's JCEF webview. The press would
     * keep focus off the editor, so it is handed to the root here: Escape has to reach it.
     */
    private togglePaletteLink(e: MouseEvent, kind: LinkKind) {
        if (this.readOnly || e.button !== 0) return;
        e.preventDefault();
        if (this.paletteLink === kind) this.cancelPaletteLink();
        else this.pickPaletteLink(kind);
    }

    /** Enters a relation's link mode, focus on the editor so Escape reaches it (the press, or Enter in the search, took it). */
    private pickPaletteLink(kind: LinkKind) {
        if (this.readOnly) return;
        this.cancelPaletteLink();
        this.paletteLink = kind;
        this.focusRoot();
    }

    /** The step whose box contains the point (for the drop target), excluding the link source. */
    private nodeAt(pt: Pt): string | null {
        for (const s of this.viewSteps()) {
            if (isGroupNodeId(s.id)) continue;
            if (s.id === this.linkingFrom) continue;
            const b = this.boxForId(s.id);
            if (b && Math.abs(pt.x - b.x) <= b.w / 2 && Math.abs(pt.y - b.y) <= b.h / 2) return s.id;
        }
        return null;
    }

    /**
     * Create a normal precondition line `from → to` (from becomes a precondition of to). At most
     * one normal line may exist between two nodes: a duplicate, the reverse direction, or a line
     * that would close a cycle is rejected silently.
     */
    private createLink(from: string, to: string) {
        const toStep = this.wf.steps.find(s => s.id === to);
        const fromStep = this.wf.steps.find(s => s.id === from);
        if (!toStep || !fromStep) return;
        if (toStep.type === "START") return;                     // START never has preconditions
        if (preconditionsOf(toStep).includes(from)) return;      // already exists
        if (preconditionsOf(fromStep).includes(to)) return;      // reverse line already exists
        if (this.ancestorsOf(from).has(to)) return;              // would close a cycle
        this.togglePrecondition(toStep, from, true);
    }

    /**
     * Make {@code to} the compensation of {@code from} (alt+drag). Only a compensable step type may
     * carry one; a step has a single compensation, so a new line replaces any previous one, and a
     * step is never its own compensation.
     */
    private createCompensationLink(from: string, to: string) {
        const fromStep = this.wf.steps.find(s => s.id === from);
        if (!fromStep || from === to || !isTaskStepType(fromStep.type)) return;
        this.updateStep(from, {compensable: true, compensationStepId: to});
    }

    /**
     * Make {@code to} the on-timeout branch of {@code from} (shift+alt+drag). Only a task step may
     * carry one; a step has a single on-timeout target, so a new line replaces any previous one, and
     * a step is never its own on-timeout. A step with no timeout gets a default one so the branch can
     * actually fire.
     */
    private createTimeoutLink(from: string, to: string) {
        const fromStep = this.wf.steps.find(s => s.id === from);
        if (!fromStep || from === to || !isTaskStepType(fromStep.type)) return;
        const patch: Partial<WorkflowStep> = {onTimeoutStepId: to};
        // Something must run out for the route to be taken. A step with a deadline has it already: a
        // default timeout on top would end it after 30 s, long before the moment its author chose.
        if (!fromStep.deadline && (!fromStep.timeout || fromStep.timeout <= 0)) patch.timeout = 30000;
        this.updateStep(from, patch);
    }

    /**
     * Make {@code from} loop back to {@code to} — what "Loop back to" in the properties panel sets,
     * keeping the block's while / maxIterations / delay. Only a step that may carry a loopBack, and
     * never to itself.
     */
    private createLoopBackLink(from: string, to: string) {
        const fromStep = this.wf.steps.find(s => s.id === from);
        if (!fromStep || from === to || !canLoopBackFrom(fromStep.type)) return;
        // maxIterations is required: a line just drawn gets a small one, so the definition stays valid.
        this.updateStep(from, {loopBack: {maxIterations: 3, ...(fromStep.loopBack ?? {}), to}});
    }

    /** All transitive preconditions (ancestors) of a step. */
    private ancestorsOf(id: string): Set<string> {
        const byId = new Map((this.wf.steps ?? []).map(s => [s.id, s] as const));
        const seen = new Set<string>();
        const stack = [...preconditionsOf(byId.get(id) ?? {} as WorkflowStep)];
        while (stack.length) {
            const cur = stack.pop()!;
            if (seen.has(cur)) continue;
            seen.add(cur);
            const s = byId.get(cur);
            if (s) stack.push(...preconditionsOf(s));
        }
        return seen;
    }

    private toSvgPoint(e: MouseEvent): {x: number; y: number} {
        if (!this.svgEl) return {x: 0, y: 0};
        const rect = this.svgEl.getBoundingClientRect();
        // screen → scene: undo the pan/zoom transform applied to the scene group
        return {
            x: (e.clientX - rect.left - this.panX) / this.zoomK,
            y: (e.clientY - rect.top - this.panY) / this.zoomK,
        };
    }

    // ── Re-layout button ──────────────────────────────────────────────────────

    /**
     * Hands the graph back to ELK: the arrangement is dropped, the file loses its `layout` key, and
     * the workflow is drawn automatically again. The way out for an arrangement that has stopped
     * helping — and the reason arranging one is safe to try.
     */
    /** The steps as drawn: the definition's, with each collapsed group folded into one node. */
    private viewSteps(): WorkflowStep[] {
        const steps = this.wf.steps ?? [];
        const c = this.viewStepsCache;
        if (c && c.steps === steps && c.groups === this.wf.groups && c.collapsed === this.collapsedGroups) return c.view;
        const view = foldGroups(steps, this.wf.groups, this.collapsedGroups);
        this.viewStepsCache = {steps, groups: this.wf.groups, collapsed: this.collapsedGroups, view};
        return view;
    }

    /** A step as drawn: a real step, or the node a collapsed group is drawn as. */
    private viewStep(id: string): WorkflowStep | undefined {
        return this.viewSteps().find(s => s.id === id);
    }

    /** The members of a declared group, in definition order. */
    private groupMembers(groupId: string): WorkflowStep[] {
        return (this.wf.steps ?? []).filter(s => s.group === groupId);
    }

    /** How a collapsed group stands in the run shown, from its members. */
    private groupOverlayState(groupId: string): StepState | undefined {
        return groupState(this.groupMembers(groupId).map(m => this.overlayData[m.id]?.state));
    }

    /** Collapses a step group into one node, or opens it again; the graph is laid out anew around it. */
    private toggleGroup(groupId: string) {
        const next = new Set(this.collapsedGroups);
        if (next.has(groupId)) next.delete(groupId); else next.add(groupId);
        if (this.collapsedGroups.size === 0 && next.size > 0) {
            this.beforeGroupCollapse = {positions: {...this.positions}, elkPositioned: new Set(this.elkPositioned)};
        }
        this.collapsedGroups = next;
        if (this.selectedId && (isGroupNodeId(this.selectedId) || this.groupMembers(groupId).some(m => m.id === this.selectedId))) {
            this.selectedId = null;
        }
        if (next.size === 0 && this.beforeGroupCollapse) {
            this.positions = this.beforeGroupCollapse.positions;
            this.elkPositioned = this.beforeGroupCollapse.elkPositioned;
            this.beforeGroupCollapse = null;
            return;
        }
        this.elkPositioned = new Set();
        void this.runElkLayout();
    }

    /**
     * The frame around each open group: a dashed box round its members with its name, and a toggle
     * that collapses it. Drawn under the edges and nodes.
     */
    private renderGroupFrames() {
        const groups = this.wf.groups ?? [];
        if (groups.length === 0) return nothing;
        const out = [];
        for (const g of groups) {
            if (this.collapsedGroups.has(g.id)) continue;
            const frame = this.groupFrameRect(g.id);
            if (!frame) continue;
            const {x1, y1, x2, y2} = frame;
            const routes = [g.onError && `on error → ${g.onError}`, g.onTimeout && `on timeout → ${g.onTimeout}`,
                g.timeout ? `timeout ${typeof g.timeout === "number" ? formatTimeout(g.timeout) : g.timeout}` : ""].filter(Boolean).join(" · ");
            out.push(svg`
                <g class="group-frame" data-group="${g.id}">
                    <rect class="group-box" x="${x1}" y="${y1}" width="${x2 - x1}" height="${y2 - y1}" rx="10"/>
                    <g class="group-head" transform="translate(${x1 + 8}, ${y1 + 15})"
                       @mousedown="${(e: MouseEvent) => { e.stopPropagation(); e.preventDefault(); }}"
                       @click="${(e: MouseEvent) => { e.stopPropagation(); this.toggleGroup(g.id); }}">
                        <title>Collapse the group '${g.name || g.id}' into one node${g.description ? " — " + g.description : ""}</title>
                        <rect class="group-toggle" x="0" y="-11" width="14" height="14" rx="3"/>
                        <text class="group-toggle-mark" x="7" y="0" text-anchor="middle">−</text>
                        <text class="group-label" x="20" y="0">${g.name || g.id}</text>
                    </g>
                    ${routes ? svg`<text class="group-routes" x="${x2 - 8}" y="${y1 + 15}" text-anchor="end">${routes}</text>` : nothing}
                </g>`);
        }
        return out;
    }

    /** The rectangle an open group's frame takes round its members, or null when none is drawn. */
    private groupFrameRect(groupId: string): {x1: number; y1: number; x2: number; y2: number} | null {
        const boxes = this.groupMembers(groupId).map(m => this.boxForId(m.id)).filter((b): b is Box => !!b);
        if (boxes.length === 0) return null;
        const PADG = GROUP_FRAME_PAD, HEAD = GROUP_FRAME_HEAD;
        return {
            x1: Math.min(...boxes.map(b => b.x - b.w / 2)) - PADG,
            y1: Math.min(...boxes.map(b => b.y - b.h / 2)) - PADG - HEAD,
            x2: Math.max(...boxes.map(b => b.x + b.w / 2)) + PADG,
            // Room under the boxes for an event's caption.
            y2: Math.max(...boxes.map(b => b.y + b.h / 2)) + PADG + 14,
        };
    }

    /**
     * An open group's routes (onError, onTimeout) drawn from its frame to their targets, in the on-timeout
     * edge's style — the same line the collapsed card draws, so opening a group does not lose its way out.
     * Leaves the frame on the side facing the target and steers round every other node.
     */
    private renderGroupRouteEdges() {
        const groups = this.wf.groups ?? [];
        if (groups.length === 0) return nothing;
        const out: unknown[] = [];
        const mon = this.hasStateOverlay();
        for (const g of groups) {
            if (this.collapsedGroups.has(g.id)) continue;
            const frame = this.groupFrameRect(g.id);
            if (!frame) continue;
            const memberIds = new Set(this.groupMembers(g.id).map(m => m.id));
            const A: Box = {x: (frame.x1 + frame.x2) / 2, y: (frame.y1 + frame.y2) / 2, w: frame.x2 - frame.x1, h: frame.y2 - frame.y1};
            groupRouteTargets(g).forEach((to, i) => {
                if (memberIds.has(to)) return;
                const B = this.boxForId(to);
                const target = this.viewStep(to);
                if (!B || !target) return;
                // The frame is wide: compare against its edges, not its centre, to pick the side facing the target.
                const sS: Side = B.x - B.w / 2 >= frame.x2 ? "R" : B.x + B.w / 2 <= frame.x1 ? "L" : B.y >= A.y ? "B" : "T";
                const tS: Side = sS === "R" ? "L" : sS === "L" ? "R" : sS === "B" ? "T" : "B";
                const f = 0.5 + i * 0.12;
                const sPt: Pt = sS === "R" ? {x: frame.x2, y: Math.max(frame.y1 + GROUP_FRAME_HEAD + 6, Math.min(frame.y2 - 6, B.y))}
                    : sS === "L" ? {x: frame.x1, y: Math.max(frame.y1 + GROUP_FRAME_HEAD + 6, Math.min(frame.y2 - 6, B.y))}
                    : sS === "B" ? {x: Math.max(frame.x1 + 6, Math.min(frame.x2 - 6, B.x)), y: frame.y2}
                    : {x: Math.max(frame.x1 + 6, Math.min(frame.x2 - 6, B.x)), y: frame.y1};
                const raw: Pt = tS === "L" ? {x: B.x - B.w / 2, y: B.y - B.h / 2 + B.h * f} : tS === "R" ? {x: B.x + B.w / 2, y: B.y - B.h / 2 + B.h * f}
                    : tS === "T" ? {x: B.x - B.w / 2 + B.w * f, y: B.y - B.h / 2} : {x: B.x - B.w / 2 + B.w * f, y: B.y + B.h / 2};
                const tPt = snapToShape(B.x, B.y, target.type, raw, tS);
                const obstacles: Box[] = [];
                for (const s of this.viewSteps()) {
                    if (s.id === to || memberIds.has(s.id)) continue;
                    const box = this.boxForId(s.id);
                    if (box) obstacles.push(box);
                }
                const pts = routeThrough(sPt, sS, tPt, tS, obstacles);
                const key = `${GROUP_FRAME_PREFIX}${g.id}~t~${to}`;
                const monDim = mon && !(this.isVisited(to) && [...memberIds].some(id => this.isVisited(id))) ? "mon-dim" : "";
                const focusDim = this.focusPaint && !this.focusPaint.nodes.has(to) ? "focus-dim" : "";
                const kind = to === g.onError ? "on error" : "on timeout";
                out.push(svg`<path class="timeout-edge group-route-edge ${monDim} ${focusDim}" data-group-route="${g.id}"
                                   data-edge="${key}" d="${bridgedPath(pts, [])}" marker-end="url(#ec-arrow-timeout)">
                                 <title>${g.name || g.id}: ${kind} → ${target.name || to}</title></path>`);
            });
        }
        return out;
    }

    /** A collapsed group: one card with its name, how many steps it holds and how they stand. */
    private renderGroupNode(step: WorkflowStep) {
        const groupId = groupIdOf(step.id);
        const pos = this.positions[step.id] ?? {x: PAD, y: PAD};
        const {w, h} = sizeOf(step.type);
        const state = this.hasStateOverlay() ? this.groupOverlayState(groupId) : undefined;
        const members = this.groupMembers(groupId).length;
        const label = step.name.length > NODE_LABEL_CHARS ? step.name.slice(0, NODE_LABEL_CHARS - 1) + "…" : step.name;
        const monDim = this.hasStateOverlay() && !this.isVisited(step.id) ? "mon-dim" : "";
        const focusDim = this.focusPaint && !this.focusPaint.nodes.has(step.id) ? "focus-dim" : "";
        const sel = this.selectedId === step.id ? "sel" : "";
        return svg`
            <g class="node group-node ${sel} ${state ? "ov-" + state.toLowerCase() : ""} ${monDim} ${focusDim}"
               data-node="${step.id}" data-group-node="${groupId}" transform="translate(${pos.x},${pos.y})"
               @mousedown="${(e: MouseEvent) => this.onNodeMouseDown(e, step.id)}"
               @click="${(e: MouseEvent) => this.onNodeClick(e, step.id)}"
               @dblclick="${(e: MouseEvent) => { e.stopPropagation(); this.toggleGroup(groupId); }}"
               @mouseenter="${() => this.onNodeHover(step.id)}"
               @mouseleave="${() => this.onNodeHover(null)}">
                <title>${step.name} — ${step.description}. Double-click to open the group.</title>
                <g class="node-inner" data-inner="${step.id}">
                    <rect class="node-shape group-stack" x="5" y="5" width="${w - 2}" height="${h - 2}" rx="8"/>
                    <rect class="node-shape" x="1" y="1" width="${w - 4}" height="${h - 4}" rx="8"/>
                    <text class="node-title" x="${w / 2}" y="${h / 2 - 2}" text-anchor="middle">${label}</text>
                    <text class="group-count" x="${w / 2}" y="${h / 2 + 14}" text-anchor="middle">${members} step${members === 1 ? "" : "s"} · group</text>
                </g>
                <g class="group-head" transform="translate(8, 16)"
                   @mousedown="${(e: MouseEvent) => { e.stopPropagation(); e.preventDefault(); }}"
                   @click="${(e: MouseEvent) => { e.stopPropagation(); this.toggleGroup(groupId); }}">
                    <rect class="group-toggle" x="0" y="-11" width="14" height="14" rx="3"/>
                    <text class="group-toggle-mark" x="7" y="0" text-anchor="middle">+</text>
                </g>
            </g>`;
    }

    private relayout() {
        this.elkPositioned.clear();
        const {layout: _dropped, ...unarranged} = this.wf;
        this.wf = unarranged;
        this.runElkLayout();
        if (!this.readOnly) this.emit();
    }

    // ── forEach expansion and child runs (process view) ───────────────────────

    /** A step's box: its type's, or — for an expanded forEach — the frame holding its iterations. */
    private sizeOfStep(step: WorkflowStep): {w: number; h: number} {
        const view = this.expandedView(step);
        if (!view) return sizeOf(step.type);
        if (view.kind === "cards") {
            const rows = view.items.length + (view.hidden > 0 ? 1 : 0);
            return {w: EXP_W, h: EXP_HEAD + rows * ITER_H + (rows - 1) * ITER_GAP + EXP_PAD_B};
        }
        const lane = laneSize(view.body);
        const n = view.lanes.length;
        return {
            w: Math.max(EXP_W, lane.w + 2 * EXP_SIDE),
            h: EXP_HEAD + n * lane.h + (n - 1) * LANE_GAP + (view.hidden > 0 ? LANE_GAP + ITER_H : 0) + EXP_PAD_B,
        };
    }

    /**
     * What a node draws expanded, or null when it is not (or has nothing to open into). A forEach
     * over a named child or a task opens into its iteration cards; an inline PROCESS body opens into
     * lanes — one per iteration with its runs' states, the one child run, or (in a definition, or
     * before any run exists) the body once as declared.
     */
    private expandedView(step: WorkflowStep): ExpandedView | null {
        if (!this.expanded.has(step.id)) return null;
        const ov = this.overlayData[step.id];
        if (!hasInlineBody(step)) {
            const shown = this.expandedIterations(step.id);
            return shown ? {kind: "cards", ...shown} : null;
        }
        const body = bodyLayout(step.steps!);
        const declared = (): ExpandedView => ({kind: "lanes", hidden: 0, body, lanes: [{
            key: "declared", live: false, states: {},
            title: step.forEach ? "× each of " + (step.forEach.items || "items") : "inline body",
            tip: step.forEach ? "One run of this body per item of " + (step.forEach.items || "items") : "The child workflow, written in line",
        }]});
        if (!this.hasStateOverlay()) return declared();
        if (step.forEach) {
            const shown = this.expandedIterations(step.id);
            if (!shown) return declared();
            return {kind: "lanes", body, hidden: shown.hidden, lanes: shown.items.map(item => ({
                key: "item-" + item.index, live: true, index: item.index,
                title: item.itemLabel || "item " + item.index,
                state: item.state, childProcessId: item.childProcessId, states: item.body ?? {},
                tip: iterationTip(item),
            }))};
        }
        if (!ov?.childProcessId) return declared();
        return {kind: "lanes", body, hidden: 0, lanes: [{
            key: "run", live: true, title: "child run", state: ov.state, childProcessId: ov.childProcessId,
            states: ov.body ?? {}, tip: "Double-click to open the child process",
        }]};
    }

    /** The iterations an expanded node draws (and how many it leaves out), or null when it is not expanded. */
    private expandedIterations(id: string): {items: IterationItem[]; hidden: number} | null {
        if (!this.expanded.has(id)) return null;
        const items = this.overlayData[id]?.iterations?.items ?? [];
        if (items.length === 0) return null;
        const total = Math.max(this.overlayData[id]?.iterations?.total ?? items.length, items.length);
        const shown = items.slice(0, MAX_EXPANDED_ITERATIONS);
        return {items: shown, hidden: total - shown.length};
    }

    private currentExpansionSignature(): string {
        return [...this.expanded].sort().map(id => {
            const sz = this.sizeOfStepById(id);
            return `${id}:${sz.w}x${sz.h}`;
        }).join("|");
    }

    private sizeOfStepById(id: string) {
        const step = (this.wf.steps ?? []).find(s => s.id === id);
        return step ? this.sizeOfStep(step) : {w: 0, h: 0};
    }

    /**
     * Double click, process view only — a definition, in the editor or with live counts on it, has
     * no single run to open, so there the gesture does what it always did (nothing).
     *
     * <p>On a forEach it opens the node into its iterations, or closes it again; that comes first
     * even for a forEach over PROCESS, whose node has no one child to go to — each iteration has its
     * own, opened by double clicking that iteration. On a plain PROCESS step it opens the child run.
     */
    private onNodeDblClick(e: MouseEvent, id: string) {
        const step = (this.wf.steps ?? []).find(s => s.id === id);
        if (!step) return;
        // In the editor, an ACTION with code behind it opens that code — "go to implementation".
        if (!this.hasStateOverlay() && (this.implementationsOf(step)?.length ?? 0) > 0) {
            e.stopPropagation();
            this.goToImplementation(id, false);
            return;
        }
        // An inline PROCESS body opens in line, wherever there is nothing to edit — a run, or a
        // definition shown read-only. Its node has no one child to go to: each lane opens its own.
        // In the editor the gesture stays as it was; the body shows there as the node's badge.
        if (hasInlineBody(step)) {
            e.stopPropagation();
            if (this.hasStateOverlay() || this.readOnly) this.toggleExpanded(id);
            else this.enterBody(id);
            return;
        }
        if (!this.hasStateOverlay()) return;
        const ov = this.overlayData[id];
        if (!ov) return;
        if (step.forEach) {
            if (this.expanded.has(id) || (ov.iterations?.items?.length ?? 0) > 0) {
                e.stopPropagation();
                this.toggleExpanded(id);
            }
            return;
        }
        if (step.type === "PROCESS" && ov.childProcessId) {
            e.stopPropagation();
            this.openProcess(ov.childProcessId, id);
        }
    }

    private onLaneDblClick(e: MouseEvent, stepId: string, lane: BodyLane) {
        e.stopPropagation();
        if (lane.childProcessId) this.openProcess(lane.childProcessId, stepId, lane.index);
    }

    private onIterationDblClick(e: MouseEvent, stepId: string, item: IterationItem) {
        // Never the node's own double click underneath: that would collapse what was just opened.
        e.stopPropagation();
        if (item.childProcessId) this.openProcess(item.childProcessId, stepId, item.index);
    }

    /**
     * Asks the host to show a child run. The component cannot navigate itself — it does not know
     * where it is mounted, or whether there is anywhere to go (an IDE webview may have nowhere) — so
     * it says what it wants and the host decides; a host that does not listen loses nothing.
     */
    private openProcess(processId: string, stepId: string, itemIndex?: number) {
        this.dispatchEvent(new CustomEvent("ec-open-process", {
            detail: {processId, stepId, ...(itemIndex === undefined ? {} : {itemIndex})},
            bubbles: true, composed: true,
        }));
    }

    // ── Editing an inline PROCESS body ───────────────────────────────────────

    /** The whole definition: the body being edited put back into its PROCESS step, level by level. */
    private composeRoot(): WorkflowDefinition {
        let child: WorkflowDefinition = this.wf;
        for (let i = (this.bodyFrames?.length ?? 0) - 1; i >= 0; i--) {
            const frame = this.bodyFrames[i];
            const steps = child.steps ?? [];
            frame.wf = {...frame.wf, steps: (frame.wf.steps ?? []).map(s => s.id === frame.stepId ? {...s, steps} : s)};
            child = frame.wf;
        }
        return child;
    }

    /**
     * The body to show for an incoming definition while one is open: the frames are re-pointed at it,
     * and when the path no longer leads to an inline body (the host replaced the file, the step was
     * renamed away) every body is closed and the definition is shown as it is.
     */
    private reopenBodiesIn(root: WorkflowDefinition): WorkflowDefinition {
        let level = root;
        const levels: WorkflowDefinition[] = [];
        for (const frame of this.bodyFrames) {
            const step = (level.steps ?? []).find(s => s.id === frame.stepId);
            if (!step || !hasInlineBody(step)) {
                this.closeAllBodies(root);
                return root;
            }
            levels.push(level);
            level = {name: step.name || step.id, steps: step.steps!};
        }
        levels.forEach((wf, i) => this.bodyFrames[i].wf = wf);
        return level;
    }

    /** Swaps the inline body of `stepId` in as the graph being edited (double click, or the panel's Edit ▸). */
    private enterBody(stepId: string) {
        const step = (this.wf.steps ?? []).find(s => s.id === stepId);
        if (!step || !hasInlineBody(step)) return;
        this.bodyFrames = [...this.bodyFrames, {
            stepId, wf: this.wf, positions: this.positions, elkPositioned: this.elkPositioned,
            expanded: this.expanded, beforeExpansion: this.beforeExpansion,
            zoomK: this.zoomK, panX: this.panX, panY: this.panY, viewTouched: this.viewTouched,
            selectedId: this.selectedId,
            overlayData: this.overlayData,
        }];
        this.bodyPath = this.bodyFrames.map(f => f.stepId);
        this.wf = {name: step.name || step.id, steps: step.steps!};
        this.overlayData = {};
        this.expanded = new Set();
        this.beforeExpansion = null;
        this.selectedId = null;
        this.selectedEdge = null;
        this.positions = {};
        this.elkPositioned = new Set();
        this.layoutReady = false;
        this.didInitialFit = false;
        this.viewTouched = false;
        void this.runElkLayout();
    }

    /** Back out of the innermost `levels` bodies, to where each was opened from — positions, zoom and selection as they were. */
    private leaveBody(levels = 1) {
        if ((this.bodyFrames?.length ?? 0) === 0) return;
        const root = this.composeRoot();
        let frame: BodyFrame | undefined;
        for (let i = 0; i < levels && (this.bodyFrames?.length ?? 0); i++) frame = this.bodyFrames.pop();
        this.bodyFrames = [...this.bodyFrames];
        this.bodyPath = this.bodyFrames.map(f => f.stepId);
        const f = frame!;
        // The level we are back on, with the edits made below it: composeRoot synced every frame.
        this.wf = (this.bodyFrames?.length ?? 0) ? f.wf : root;
        this.positions = f.positions;
        this.elkPositioned = f.elkPositioned;
        this.expanded = f.expanded;
        this.beforeExpansion = f.beforeExpansion;
        this.zoomK = f.zoomK; this.panX = f.panX; this.panY = f.panY; this.viewTouched = f.viewTouched;
        this.selectedId = f.selectedId;
        this.selectedEdge = null;
        this.overlayData = f.overlayData;
        this.layoutReady = true;
        // A body that changed size (its badge, an expanded view of it) keeps its place; ELK only
        // places what has no position yet.
        void this.runElkLayout();
    }

    private closeAllBodies(root?: WorkflowDefinition) {
        if ((this.bodyFrames?.length ?? 0) === 0) return;
        const outer = this.bodyFrames[0];
        this.bodyFrames = [];
        this.bodyPath = [];
        this.wf = root ?? outer.wf;
        this.positions = outer.positions;
        this.elkPositioned = outer.elkPositioned;
        this.expanded = outer.expanded;
        this.beforeExpansion = outer.beforeExpansion;
        this.zoomK = outer.zoomK; this.panX = outer.panX; this.panY = outer.panY; this.viewTouched = outer.viewTouched;
        this.selectedId = null;
        this.selectedEdge = null;
        this.overlayData = outer.overlayData;
    }

    /** Switches a PROCESS between naming its child and writing it in line; the side switched away from is kept for this session. */
    private setProcessKind(step: WorkflowStep, kind: "named" | "inline") {
        if (kind === (hasInlineBody(step) ? "inline" : "named")) return;
        const stash = this.processKindStash.get(step.id) ?? {};
        if (kind === "inline") {
            this.processKindStash.set(step.id, {...stash, childWorkflowDefinitionId: step.childWorkflowDefinitionId});
            this.updateStep(step.id, {childWorkflowDefinitionId: undefined, steps: stash.steps?.length ? stash.steps : starterBody()});
        } else {
            this.processKindStash.set(step.id, {...stash, steps: step.steps});
            this.updateStep(step.id, {steps: undefined, childWorkflowDefinitionId: stash.childWorkflowDefinitionId});
        }
    }
    private processKindStash = new Map<string, {steps?: WorkflowStep[]; childWorkflowDefinitionId?: string}>();

    private toggleExpanded(id: string) {
        const next = new Set(this.expanded);
        if (next.has(id)) next.delete(id); else next.add(id);
        if (this.expanded.size === 0 && next.size > 0) {
            this.beforeExpansion = {positions: {...this.positions}, elkPositioned: new Set(this.elkPositioned)};
        }
        const anchor = this.positions[id];
        this.expanded = next;
        if (next.size === 0 && this.beforeExpansion) {
            // The last one closed: back to the arrangement from before, untouched.
            this.positions = this.beforeExpansion.positions;
            this.elkPositioned = this.beforeExpansion.elkPositioned;
            this.beforeExpansion = null;
            this.expansionSignature = "";
            this.keepOnScreen(id, anchor);
            return;
        }
        void this.layoutForExpansion(id, anchor);
    }

    /**
     * A fresh layout with the expanded frames at their real size, so the graph makes room for them
     * rather than drawing them over their neighbours. Manual and declared positions are set aside
     * for it (they come back on collapse); they were placed for boxes of another size.
     */
    private async layoutForExpansion(anchorId?: string, anchor?: NodePos) {
        this.expansionSignature = this.currentExpansionSignature();
        // Every position recomputed (none pinned), but the old ones stay on screen until it lands.
        this.elkPositioned = new Set();
        await this.runElkLayout();
        if (anchorId) this.keepOnScreen(anchorId, anchor);
    }

    /** Pans so the node that was double clicked stays where the pointer left it. */
    private keepOnScreen(id: string, before?: NodePos) {
        const after = this.positions[id];
        if (!before || !after) return;
        this.panX -= (after.x - before.x) * this.zoomK;
        this.panY -= (after.y - before.y) * this.zoomK;
    }

    /** The expanded frame of a forEach: title, then one card per iteration on a fan in and out. */
    private renderExpandedShape(step: WorkflowStep, shown: {items: IterationItem[]; hidden: number},
                                w: number, h: number, st: {fill: string; stroke: string; symbol: string}) {
        const badge = badgeOf(step);
        const badgeText = badge.length > NODE_BADGE_CHARS ? badge.slice(0, NODE_BADGE_CHARS - 1) + "…" : badge;
        const cw = w - 2 * EXP_SIDE;
        const rowY = (i: number) => EXP_HEAD + i * (ITER_H + ITER_GAP);
        const midY = h / 2;
        const fan = (y: number) => svg`
            <path class="iter-fan" d="M 0 ${midY} C ${EXP_SIDE * 0.7} ${midY}, ${EXP_SIDE * 0.3} ${y}, ${EXP_SIDE} ${y}"/>
            <path class="iter-fan" d="M ${w - EXP_SIDE} ${y} C ${w - EXP_SIDE * 0.3} ${y}, ${w - EXP_SIDE * 0.7} ${midY}, ${w} ${midY}"/>`;
        const cards = shown.items.map((item, i) => {
            const y = rowY(i);
            const state = (item.state ?? "NOT_STARTED").toLowerCase();
            const mark = ITERATION_MARKS[item.state ?? ""] ?? "";
            const tip = iterationTip(item);
            const name = item.itemLabel || `item ${item.index}`;
            const shownName = name.length > 28 ? name.slice(0, 27) + "…" : name;
            return svg`
                ${fan(y + ITER_H / 2)}
                <g class="iter-node st-${state} ${item.childProcessId ? "has-child" : ""}" data-iteration="${item.index}"
                   transform="translate(${EXP_SIDE}, ${y})"
                   @dblclick="${(e: MouseEvent) => this.onIterationDblClick(e, step.id, item)}">
                    <title>${tip}</title>
                    <rect width="${cw}" height="${ITER_H}" rx="6"/>
                    <text class="iter-label" x="9" y="${ITER_H / 2 + 4}">${shownName}</text>
                    ${item.childProcessId ? svg`<text class="iter-child" x="${cw - 26}" y="${ITER_H / 2 + 4}" text-anchor="middle">↗</text>` : nothing}
                    <text class="iter-mark" x="${cw - 10}" y="${ITER_H / 2 + 4}" text-anchor="middle">${mark}</text>
                </g>`;
        });
        const more = shown.hidden > 0 ? svg`
            ${fan(rowY(shown.items.length) + ITER_H / 2)}
            <g class="iter-more" transform="translate(${EXP_SIDE}, ${rowY(shown.items.length)})">
                <title>The Steps tab lists every iteration.</title>
                <rect width="${cw}" height="${ITER_H}" rx="6"/>
                <text x="${cw / 2}" y="${ITER_H / 2 + 4}" text-anchor="middle">+${shown.hidden} more</text>
            </g>` : nothing;
        return svg`
            <text class="node-badge" x="2" y="-7">${badgeText}</text>
            <rect class="node-shape node-expanded" width="${w}" height="${h}" rx="12"
                  fill="${st.fill}" stroke="${st.stroke}" stroke-width="1.4" style="--ec-tint: ${st.stroke}"/>
            <g class="node-symbol" transform="translate(${w - 23}, 9)"
               fill="none" stroke="${st.stroke}" stroke-width="1.1" style="--ec-tint: ${st.stroke}"
               stroke-linejoin="round">${SYMBOLS[st.symbol] ?? svg``}</g>
            <text class="node-title" x="${TITLE_X}" y="20">${this.cardTitle(step, w, false)}</text>
            <text class="node-id" x="14" y="34">${step.id} · double-click to collapse</text>
            ${cards}
            ${more}`;
    }

    /**
     * The expanded frame of an inline PROCESS body: title, then one lane per run — its label and
     * state in the header, the body's steps inside coloured by how they stand in that run — on the
     * same fan in and out as the iteration cards. A lane not live (a definition, or no run yet) draws
     * the body once with no state.
     */
    private renderLanesShape(step: WorkflowStep, view: {lanes: BodyLane[]; hidden: number; body: BodyLayout},
                             w: number, h: number, st: {fill: string; stroke: string; symbol: string}) {
        const badge = badgeOf(step);
        const badgeText = badge.length > NODE_BADGE_CHARS ? badge.slice(0, NODE_BADGE_CHARS - 1) + "…" : badge;
        const lw = w - 2 * EXP_SIDE;
        const lh = laneSize(view.body).h;
        const laneY = (i: number) => EXP_HEAD + i * (lh + LANE_GAP);
        const midY = h / 2;
        const fan = (y: number) => svg`
            <path class="iter-fan" d="M 0 ${midY} C ${EXP_SIDE * 0.7} ${midY}, ${EXP_SIDE * 0.3} ${y}, ${EXP_SIDE} ${y}"/>
            <path class="iter-fan" d="M ${w - EXP_SIDE} ${y} C ${w - EXP_SIDE * 0.3} ${y}, ${w - EXP_SIDE * 0.7} ${midY}, ${w} ${midY}"/>`;
        // Centred in the lane's width when the frame is wider than the body (a short body, a long title).
        const bodyX = LANE_PAD_X + Math.max(0, (lw - laneSize(view.body).w) / 2);
        const at = new Map(view.body.nodes.map(n => [n.step.id, {
            x: bodyX + n.col * (BODY_W + BODY_COL_GAP),
            y: LANE_HEAD + n.row * (BODY_H + BODY_ROW_GAP),
        }]));
        const lanes = view.lanes.map((lane, i) => {
            const y = laneY(i);
            const laneState = lane.live ? (lane.state ?? "NOT_STARTED").toLowerCase() : "declared";
            const mark = lane.live ? (ITERATION_MARKS[lane.state ?? ""] ?? "") : "";
            const title = lane.title.length > 34 ? lane.title.slice(0, 33) + "…" : lane.title;
            const edges = view.body.edges.map(e => {
                const a = at.get(e.from), b = at.get(e.to);
                if (!a || !b) return nothing;
                const x1 = a.x + BODY_W, y1 = a.y + BODY_H / 2, x2 = b.x, y2 = b.y + BODY_H / 2;
                const mx = (x1 + x2) / 2;
                return svg`<path class="body-edge" d="M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2 - 3} ${y2}"/>
                           <path class="body-arrow" d="M ${x2 - 6} ${y2 - 3} L ${x2} ${y2} L ${x2 - 6} ${y2 + 3} Z"/>`;
            });
            const nodes = view.body.nodes.map(n => {
                const p = at.get(n.step.id)!;
                const s = lane.live ? lane.states[n.step.id] : undefined;
                const cls = lane.live ? (s ?? "NOT_STARTED").toLowerCase() : "declared";
                const name = n.step.name || n.step.id;
                const shown = name.length > BODY_LABEL_CHARS ? name.slice(0, BODY_LABEL_CHARS - 1) + "…" : name;
                const tint = styleOf(n.step.type).stroke;
                return svg`
                    <g class="iter-node body-node st-${cls}" transform="translate(${p.x}, ${p.y})" style="--ec-tint: ${tint}">
                        <title>${name} (${n.step.id}) · ${n.step.type}${lane.live ? " — " + (s ?? "not reached") : ""}</title>
                        <rect width="${BODY_W}" height="${BODY_H}" rx="6"/>
                        <text class="iter-label" x="8" y="${BODY_H / 2 + 4}">${shown}</text>
                        ${lane.live && s ? svg`<text class="iter-mark" x="${BODY_W - 9}" y="${BODY_H / 2 + 4}" text-anchor="middle">${ITERATION_MARKS[s] ?? ""}</text>` : nothing}
                    </g>`;
            });
            return svg`
                ${fan(y + lh / 2)}
                <g class="body-lane st-${laneState} ${lane.childProcessId ? "has-child" : ""}" data-lane="${lane.key}"
                   transform="translate(${EXP_SIDE}, ${y})">
                    <rect class="lane-box" width="${lw}" height="${lh}" rx="8"/>
                    <g class="lane-head" @dblclick="${(e: MouseEvent) => this.onLaneDblClick(e, step.id, lane)}">
                        <title>${lane.tip}</title>
                        <rect class="lane-head-hit" width="${lw}" height="${LANE_HEAD - 2}" rx="8"/>
                        <text class="lane-title" x="10" y="15">${title}</text>
                        ${lane.childProcessId ? svg`<text class="iter-child" x="${lw - 26}" y="15" text-anchor="middle">↗</text>` : nothing}
                        <text class="lane-mark" x="${lw - 10}" y="15" text-anchor="middle">${mark}</text>
                    </g>
                    ${edges}
                    ${nodes}
                </g>`;
        });
        const more = view.hidden > 0 ? svg`
            ${fan(laneY(view.lanes.length) + ITER_H / 2)}
            <g class="iter-more" transform="translate(${EXP_SIDE}, ${laneY(view.lanes.length)})">
                <title>The Steps tab lists every iteration.</title>
                <rect width="${lw}" height="${ITER_H}" rx="6"/>
                <text x="${lw / 2}" y="${ITER_H / 2 + 4}" text-anchor="middle">+${view.hidden} more</text>
            </g>` : nothing;
        return svg`
            <text class="node-badge" x="2" y="-7">${badgeText}</text>
            <rect class="node-shape node-expanded" width="${w}" height="${h}" rx="12"
                  fill="${st.fill}" stroke="${st.stroke}" stroke-width="1.4" style="--ec-tint: ${st.stroke}"/>
            <g class="node-symbol" transform="translate(${w - 23}, 9)"
               fill="none" stroke="${st.stroke}" stroke-width="1.1" style="--ec-tint: ${st.stroke}"
               stroke-linejoin="round">${SYMBOLS[st.symbol] ?? svg``}</g>
            <text class="node-title" x="${TITLE_X}" y="20">${this.cardTitle(step, w, false)}</text>
            <text class="node-id" x="14" y="34">${step.id}${step.forEach ? " · ×" + (this.overlayData[step.id]?.iterations?.total ?? "N") : ""} · double-click to collapse</text>
            ${lanes}
            ${more}`;
    }

    // ── Canvas size ───────────────────────────────────────────────────────────

    private canvasSize() {
        let w = 600, h = 400;
        for (const s of this.viewSteps()) {
            const p = this.positions[s.id];
            if (!p) continue;
            const sz = this.sizeOfStep(s);
            w = Math.max(w, p.x + sz.w + PAD);
            h = Math.max(h, p.y + sz.h + PAD);
        }
        return {w, h};
    }

    /** Tight bounding box of all laid-out nodes (scene coords), padded. Null if empty. */
    private graphBounds(pad = 60): {minX: number; minY: number; w: number; h: number} | null {
        const steps = this.viewSteps().filter(s => this.positions[s.id]);
        if (steps.length === 0) return null;
        let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
        for (const s of steps) {
            const p = this.positions[s.id], sz = this.sizeOfStep(s);
            minX = Math.min(minX, p.x); minY = Math.min(minY, p.y);
            maxX = Math.max(maxX, p.x + sz.w); maxY = Math.max(maxY, p.y + sz.h + 18); // +caption
        }
        return {minX: minX - pad, minY: minY - pad, w: maxX - minX + 2 * pad, h: maxY - minY + 2 * pad};
    }

    private clampZoom(k: number) { return Math.max(0.1, Math.min(2.5, k)); }

    /**
     * Scale + centre the whole graph so it all fits inside the visible canvas area — and clear of
     * the minimap. Fitted to the whole canvas first; when that puts a node under the minimap (at
     * 1280×720 the right-most END sat beneath it), fitted again beside it or above it, whichever
     * keeps the graph larger. A collapsed minimap is a small button and is cleared the same way.
     */
    private fitToView = () => {
        const b = this.graphBounds();
        if (!b || this.viewW === 0 || this.viewH === 0) return;
        const fitIn = (w: number, h: number) => {
            const raw = Math.min(Math.max(1, w) / b.w, Math.max(1, h) / b.h);
            // Embedded, start from the standard size (1:1) and only shrink to fit — never enlarge past
            // natural size to fill an empty panel. Expanded (fullscreen), the point is to use the whole
            // screen, so scale up to fill too. Either way, centre it in the area given.
            const k = this.clampZoom(this.fullscreen ? raw : Math.min(1, raw));
            return {k, panX: (w - k * b.w) / 2 - k * b.minX, panY: (h - k * b.h) / 2 - k * b.minY};
        };
        let fit = fitIn(this.viewW, this.viewH);
        const mini = this.minimapRect(b);
        if (mini && this.nodeUnder(mini, fit.k, fit.panX, fit.panY)) {
            const gap = 2 * MINIMAP_MARGIN;
            const beside = fitIn(this.viewW - mini.w - gap, this.viewH);
            const above = fitIn(this.viewW, this.viewH - mini.h - gap);
            fit = beside.k >= above.k ? beside : above;
        }
        this.zoomK = fit.k;
        this.panX = fit.panX;
        this.panY = fit.panY;
        this.viewTouched = false;
    };

    /** The minimap's box on screen (canvas coords, margin included), or null when none is drawn. */
    private minimapRect(b = this.graphBounds()): {x: number; y: number; w: number; h: number} | null {
        if (!b || !this.showsMinimap()) return null;
        const size = this.minimapCollapsed ? {w: MINIMAP_BUTTON, h: MINIMAP_BUTTON} : minimapSize(b);
        const w = size.w + 2, h = size.h + 2;   // + its border
        return {x: this.viewW - MINIMAP_MARGIN - w, y: this.viewH - MINIMAP_MARGIN - h, w, h};
    }

    /** Whether any node (caption included) lands on {@code r} at zoom {@code k} and pan. */
    private nodeUnder(r: {x: number; y: number; w: number; h: number}, k: number, panX: number, panY: number): boolean {
        const slack = 6;
        return this.viewSteps().some(s => {
            const p = this.positions[s.id];
            if (!p) return false;
            const sz = this.sizeOfStep(s);
            const x1 = p.x * k + panX, y1 = p.y * k + panY;
            const x2 = (p.x + sz.w) * k + panX, y2 = (p.y + sz.h + 18) * k + panY;
            return x2 > r.x - slack && x1 < r.x + r.w + slack && y2 > r.y - slack && y1 < r.y + r.h + slack;
        });
    }

    /**
     * The whole graph as a standalone SVG document: everything at 1:1 regardless of the current
     * pan and zoom, on white, in the light palette whatever the host theme is.
     *
     * <p><b>Always light.</b> An exported drawing gets pasted into a document, a ticket or a slide,
     * and those are white; a dark-theme export arrives as a black rectangle with the caption
     * unreadable against the page. Light is this component's default palette — dark is the `dark`
     * attribute mapping onto Lumo — so the export takes the attribute off, reads the styles back,
     * and puts it where it was.
     *
     * <p><b>Paint is inlined, not linked.</b> Every resolved paint property is written onto the
     * elements themselves rather than shipping the stylesheet alongside. The CSS lives in a shadow
     * root and leans on custom properties the host page supplies; neither of those survives the
     * file being opened anywhere else, and a drawing whose colours depend on where it is opened is
     * not an export.
     *
     * <p><b>Only what the graph is, not what the pointer is doing to it.</b> Selection, the
     * link-drawing highlights, the token animation's dimming and the focus dimming are stripped
     * before the styles are read, transitions and animations are switched off while they are (or
     * the read would catch a colour half way through changing), and hover cards, native tooltips,
     * hit targets and the full-length guard overlays are left out of the file.
     */
    exportSvg(): string {
        const src = this.svgEl;
        const b = this.graphBounds();
        if (!src || !b) return "";

        const wasDark = this.hasAttribute("dark");
        if (wasDark) this.removeAttribute("dark");
        this.setAttribute("exporting", "");
        // Interactive classes come off for the read and go back on afterwards. Lit never sees it:
        // nothing between here and the finally block yields to a render.
        const stripped: [Element, string][] = [];
        for (const el of Array.from(src.querySelectorAll<SVGElement>("*"))) {
            for (const c of EXPORT_STRIP_CLASSES) {
                if (el.classList.contains(c)) {
                    el.classList.remove(c);
                    stripped.push([el, c]);
                }
            }
        }
        let out: string;
        try {
            const clone = src.cloneNode(true) as SVGSVGElement;
            // cloneNode preserves document order, so the two walks stay aligned element for
            // element. Reading the computed style is what flushes the palette change above.
            const from = [src, ...Array.from(src.querySelectorAll<SVGElement>("*"))];
            const to = [clone, ...Array.from(clone.querySelectorAll<SVGElement>("*"))];
            for (let i = 0; i < from.length && i < to.length; i++) {
                const cs = getComputedStyle(from[i]);
                let inline = "";
                for (const prop of EXPORT_PAINT_PROPS) {
                    const v = cs.getPropertyValue(prop);
                    if (v) inline += `${prop}:${plainColours(v)};`;
                }
                // Only a hidden element needs its display spelled out; everything else displays.
                if (cs.display === "none") inline += "display:none;";
                if (inline) to[i].setAttribute("style", inline);
                // text-transform is CSS, not SVG: viewers outside a browser ignore it, so the
                // uppercase caption is written in uppercase instead.
                if (cs.textTransform === "uppercase" && to[i].localName === "text") {
                    to[i].textContent = (to[i].textContent ?? "").toUpperCase();
                }
            }

            // Anything that only means something while the graph is live on screen: a token
            // mid-flight and the pings it leaves, a link being dragged, the invisible hit targets
            // laid over the edges, a chip's hover glow and its full-length hover form, and the
            // native tooltips — a file is not hovered.
            clone.querySelectorAll(
                ".flow-token, .flow-pulse, .link-draft, .edge-hit, .guard-halo, .guard-full, title"
            ).forEach(n => n.remove());
            // Lit's part markers, and the classes — the stylesheet they pointed at is not coming.
            const comments: Node[] = [];
            const walker = document.createTreeWalker(clone, NodeFilter.SHOW_COMMENT);
            while (walker.nextNode()) comments.push(walker.currentNode);
            comments.forEach(n => n.parentNode?.removeChild(n));
            clone.removeAttribute("class");
            clone.querySelectorAll("[class]").forEach(n => n.removeAttribute("class"));

            // The viewBox is the graph's own bounds, so the export is the whole graph rather than
            // whatever happened to be framed when the button was pressed.
            const scene = clone.querySelector("g.scene");
            if (scene) scene.setAttribute("transform", "translate(0,0) scale(1)");
            clone.setAttribute("xmlns", "http://www.w3.org/2000/svg");
            clone.setAttribute("xmlns:xlink", "http://www.w3.org/1999/xlink");
            clone.setAttribute("viewBox", `${b.minX} ${b.minY} ${b.w} ${b.h}`);
            clone.setAttribute("width", String(Math.round(b.w)));
            clone.setAttribute("height", String(Math.round(b.h)));

            // An explicit white ground, not a transparent one: transparent reads as white in a
            // browser and as black in a dark viewer, which is the bug this whole method avoids.
            const bg = document.createElementNS("http://www.w3.org/2000/svg", "rect");
            bg.setAttribute("x", String(b.minX));
            bg.setAttribute("y", String(b.minY));
            bg.setAttribute("width", String(b.w));
            bg.setAttribute("height", String(b.h));
            bg.setAttribute("fill", "#ffffff");
            clone.insertBefore(bg, clone.firstChild);

            out = '<?xml version="1.0" encoding="UTF-8"?>\n' + new XMLSerializer().serializeToString(clone);
        } finally {
            for (const [el, c] of stripped) el.classList.add(c);
            this.removeAttribute("exporting");
            if (wasDark) this.setAttribute("dark", "");
        }
        return out;
    }

    /**
     * Export the graph: hand it to the host through the cancelable {@code ec-export-svg} event,
     * or, when no host takes it, download it. For a host's own "Export" command — the same path
     * the toolbar button takes.
     */
    requestExport(): void {
        this.exportGraph();
    }

    /** Filename for an export: the definition's own id, or its name, or a last resort. */
    private exportFileName(): string {
        const base = (this.wf?.id || this.wf?.name || "workflow").trim();
        return (base.replace(/[^\w.-]+/g, "-").replace(/^-+|-+$/g, "") || "workflow") + ".svg";
    }

    private exportGraph = () => {
        const svg = this.exportSvg();
        if (!svg) return;
        const name = this.exportFileName();
        // The host gets first refusal. Inside an IDE the anchor below cannot work — VSCode's
        // webview CSP blocks the blob and JCEF has no download handler — so the extension listens
        // for this, calls preventDefault and writes the file through the IDE's own save dialog.
        // In a browser nothing listens, the event stands, and the anchor does the work.
        const wanted = this.dispatchEvent(new CustomEvent("ec-export-svg", {
            detail: {name, svg}, bubbles: true, composed: true, cancelable: true,
        }));
        if (!wanted) return;
        const url = URL.createObjectURL(new Blob([svg], {type: "image/svg+xml;charset=utf-8"}));
        const a = document.createElement("a");
        a.href = url;
        a.download = name;
        a.click();
        setTimeout(() => URL.revokeObjectURL(url), 10_000);
    };

    /**
     * Zoom by a factor about the centre of the visible canvas, as the keyboard and the − / + buttons do
     * (the wheel zooms about the cursor instead). Public so hosts can bind their own shortcuts: in
     * IntelliJ, Cmd/Ctrl + / − are the IDE's expand/collapse and would never reach the page.
     */
    zoomBy(factor: number) {
        const cx = this.viewW / 2, cy = this.viewH / 2;
        const newK = this.clampZoom(this.zoomK * factor);
        const sx = (cx - this.panX) / this.zoomK, sy = (cy - this.panY) / this.zoomK;
        this.panX = cx - sx * newK; this.panY = cy - sy * newK;
        this.zoomK = newK;
        this.viewTouched = true;
    }
    zoomIn() { this.zoomBy(1.2); }
    zoomOut() { this.zoomBy(1 / 1.2); }
    /** Fit the whole graph in view (Cmd/Ctrl 0 and the fit button). */
    zoomToFit() { this.fitToView(); }

    private onWheel = (e: WheelEvent) => {
        e.preventDefault();
        if (!this.svgEl) return;
        const rect = this.svgEl.getBoundingClientRect();
        const cx = e.clientX - rect.left, cy = e.clientY - rect.top;
        const newK = this.clampZoom(this.zoomK * Math.exp(-e.deltaY * 0.0015));
        // keep the scene point under the cursor fixed while zooming
        const sx = (cx - this.panX) / this.zoomK, sy = (cy - this.panY) / this.zoomK;
        this.panX = cx - sx * newK; this.panY = cy - sy * newK;
        this.zoomK = newK;
        this.viewTouched = true;
    };

    private onCanvasMouseDown = (e: MouseEvent) => {
        // Any click in the canvas — on a node, on a link, on nothing — takes keyboard focus, which
        // is what makes Delete work on whatever that click selects. Runs before the guards below
        // because a click that starts a node drag has to focus too.
        (this.renderRoot as unknown as ParentNode)
            .querySelector<HTMLElement>(".root")?.focus({preventScroll: true});
        // Palette link mode: a press on the empty canvas (nodes stop theirs) leaves it.
        if (this.paletteLink && !this.linkingFrom && e.button === 0) { this.cancelPaletteLink(); return; }
        if (this.draggingId || this.linkingFrom || e.button !== 0 || e.shiftKey || e.altKey
                || e.ctrlKey || e.metaKey) return; // node drag / link / focus click
        this.panning = true; this.panMoved = false;
        this.panStart = {x: e.clientX, y: e.clientY, panX: this.panX, panY: this.panY};
        window.addEventListener("mousemove", this.onPanMove);
        window.addEventListener("mouseup", this.onPanUp);
    };
    private onPanMove = (e: MouseEvent) => {
        if (!this.panning) return;
        const dx = e.clientX - this.panStart.x, dy = e.clientY - this.panStart.y;
        if (Math.abs(dx) + Math.abs(dy) > 3) { this.panMoved = true; this.viewTouched = true; }
        this.panX = this.panStart.panX + dx; this.panY = this.panStart.panY + dy;
    };
    private onPanUp = () => {
        this.panning = false;
        window.removeEventListener("mousemove", this.onPanMove);
        window.removeEventListener("mouseup", this.onPanUp);
        if (!this.panMoved && !this.nodePressed) {            // a plain click clears the selection
            this.selectedId = null;
            this.selectedEdge = null;
            this.pinnedId = null;
            this.clearFocus();
        }
        this.nodePressed = false;
    };

    /** Bring a step into view (recentred) when it is outside the viewport or too close to its edge. */
    private revealStep(id: string) {
        const box = this.boxForId(id);
        if (!box || !(this.viewW > 0 && this.viewH > 0)) return;
        const x = this.panX + this.zoomK * box.x, y = this.panY + this.zoomK * box.y;
        const mx = this.zoomK * box.w / 2 + 24, my = this.zoomK * box.h / 2 + 24;
        if (x < mx || y < my || x > this.viewW - mx || y > this.viewH - my) this.centerOn(box.x, box.y);
    }

    /** Recentre the viewport on a scene point (used by minimap click/drag). */
    private centerOn(sceneX: number, sceneY: number) {
        this.panX = this.viewW / 2 - this.zoomK * sceneX;
        this.panY = this.viewH / 2 - this.zoomK * sceneY;
        this.viewTouched = true;
    }

    /** Center-plus-size box of a step (by id), honouring its per-type shape size. */
    private boxForId(id: string): Box | null {
        const pos = this.positions[id];
        const step = this.viewStep(id);
        if (!pos || !step) return null;
        const {w, h} = this.sizeOfStep(step);
        return {x: pos.x + w / 2, y: pos.y + h / 2, w, h};
    }

    /** Orthogonal route between two steps that steers around every other node. */
    private routeBetween(fromId: string, toId: string, spread = 0): Pt[] | null {
        const a = this.boxForId(fromId), b = this.boxForId(toId);
        if (!a || !b) return null;
        const obstacles: Box[] = [];
        for (const s of this.viewSteps()) {
            if (s.id === fromId || s.id === toId) continue;
            const box = this.boxForId(s.id);
            if (box) obstacles.push(box);
        }
        return routeAvoiding(a, b, obstacles, spread);
    }

    /**
     * All edges with node-avoiding routes AND distributed endpoints: edges sharing a side of a
     * node attach at distinct points along that side, so parallel lines never overlap. Sequence
     * edges first, compensation last. The routes are also cached (by "from->to") for the token.
     */
    private computeEdges(): {key: string; from: string; to: string; comp: boolean; timeout: boolean; loop?: boolean; pts: Pt[]}[] {
        const steps = this.viewSteps();
        const targets = compTargets(steps);
        const timeouts = timeoutRoutes(steps);
        const raw: {from: string; to: string; comp: boolean; timeout: boolean; loop?: boolean}[] = [];
        for (const s of steps) {
            for (const {stepId: f} of flowLinksOf(s, targets, timeouts)) {
                if (this.boxForId(f) && this.boxForId(s.id)) raw.push({from: f, to: s.id, comp: false, timeout: false});
            }
        }
        for (const s of steps) {
            if (s.compensable && s.compensationStepId && this.boxForId(s.id) && this.boxForId(s.compensationStepId)) {
                raw.push({from: s.id, to: s.compensationStepId, comp: true, timeout: false});
            }
            // A collapsed group's members' compensations: their rollback lines leave from the card.
            for (const to of s.groupCompensationStepIds ?? []) {
                if (this.boxForId(s.id) && this.boxForId(to)) raw.push({from: s.id, to, comp: true, timeout: false});
            }
        }
        // A compensation's fallback (onErrorStepId): drawn as a rollback line too — it runs in its place.
        for (const s of steps) {
            if (s.onErrorStepId && s.onErrorStepId !== s.id && this.boxForId(s.id) && this.boxForId(s.onErrorStepId)) {
                raw.push({from: s.id, to: s.onErrorStepId, comp: true, timeout: false});
            }
        }
        for (const s of steps) {
            for (const to of timeoutTargets(s)) {
                if (this.boxForId(s.id) && this.boxForId(to)) raw.push({from: s.id, to, comp: false, timeout: true});
            }
            // A collapsed group's other route (onTimeout, when it has onError too): the same kind of line.
            for (const to of s.groupRouteStepIds ?? []) {
                if (!timeoutTargets(s).includes(to) && this.boxForId(s.id) && this.boxForId(to)) raw.push({from: s.id, to, comp: false, timeout: true});
            }
        }
        // A loopBack is a back-edge, drawn from the step back to the one the loop returns to — not a
        // precondition, so it is a kind of its own, routed last, with its condition on a chip.
        for (const s of steps) {
            if (s.loopBack?.to && this.boxForId(s.id) && this.boxForId(s.loopBack.to)) {
                raw.push({from: s.id, to: s.loopBack.to, comp: false, timeout: false, loop: true});
            }
        }

        const sideOf = (b: Box, px: number, py: number): Side => {
            const dx = px - b.x, dy = py - b.y;
            return Math.abs(dx) >= Math.abs(dy) ? (dx >= 0 ? "R" : "L") : (dy >= 0 ? "B" : "T");
        };
        const sides: [Side, Side][] = raw.map(e => {
            const A = this.boxForId(e.from)!, B = this.boxForId(e.to)!;
            return [sideOf(A, B.x, B.y), sideOf(B, A.x, A.y)];
        });

        // Group the endpoints landing on each (node, side) so they can be spread along it.
        const groups = new Map<string, {edge: number; role: 0 | 1; perp: number}[]>();
        raw.forEach((e, idx) => {
            const A = this.boxForId(e.from)!, B = this.boxForId(e.to)!;
            const [sS, tS] = sides[idx];
            const g1 = `${e.from}|${sS}`, g2 = `${e.to}|${tS}`;
            (groups.get(g1) ?? groups.set(g1, []).get(g1)!).push({edge: idx, role: 0, perp: (sS === "L" || sS === "R") ? B.y : B.x});
            (groups.get(g2) ?? groups.set(g2, []).get(g2)!).push({edge: idx, role: 1, perp: (tS === "L" || tS === "R") ? A.y : A.x});
        });
        const attach: [Pt, Pt][] = raw.map(() => [{x: 0, y: 0}, {x: 0, y: 0}]);
        for (const [k, members] of groups) {
            const sd = k.slice(k.lastIndexOf("|") + 1) as Side;
            const nodeId = k.slice(0, k.lastIndexOf("|"));
            const box = this.boxForId(nodeId)!;
            const type = this.viewStep(nodeId)!.type;
            members.sort((a, b) => a.perp - b.perp);
            const n = members.length;
            members.forEach((m, i) => {
                const f = n <= 1 ? 0.5 : 0.28 + 0.44 * (i / (n - 1)); // spread across the middle of the side
                const pt: Pt = sd === "R" ? {x: box.x + box.w / 2, y: box.y - box.h / 2 + box.h * f}
                    : sd === "L" ? {x: box.x - box.w / 2, y: box.y - box.h / 2 + box.h * f}
                    : sd === "T" ? {x: box.x - box.w / 2 + box.w * f, y: box.y - box.h / 2}
                    : {x: box.x - box.w / 2 + box.w * f, y: box.y + box.h / 2};
                // Pull the point onto the real outline (circle/diamond) so no white gap remains.
                attach[m.edge][m.role] = snapToShape(box.x, box.y, type, pt, sd);
            });
        }

        // Route one edge at a time, letting each avoid overlapping the lines already placed
        // (sequence edges first, compensation last — so comp lines yield to the normal flow).
        const priorSegs: [Pt, Pt][] = [];
        return raw.map((e, idx) => {
            const [sS, tS] = sides[idx];
            const obstacles: Box[] = [];
            for (const s of steps) {
                if (s.id === e.from || s.id === e.to) continue;
                const box = this.boxForId(s.id);
                if (box) obstacles.push(box);
            }
            const pts = routeThrough(attach[idx][0], sS, attach[idx][1], tS, obstacles, priorSegs);
            for (let i = 0; i < pts.length - 1; i++) priorSegs.push([pts[i], pts[i + 1]]);
            // A distinct key per kind so an on-timeout edge to the same target as a precondition
            // does not collide with it in the cache or the DOM.
            const key = e.loop ? `${e.from}~l~${e.to}` : e.timeout ? `${e.from}~t~${e.to}` : `${e.from}->${e.to}`;
            return {key, from: e.from, to: e.to, comp: e.comp, timeout: e.timeout, loop: e.loop, pts};
        });
    }

    // ── Token-flow animation (path by path) ─────────────────────────────────────

    /**
     * The polyline a token walks for a path (list of step ids): the edge routes joined end to
     * end. The token stays ON the edges — while it crosses a node it is hidden (`hidden` ranges),
     * since the node's own ping already marks the passage. `marks` gives the distance at which
     * the token reaches each node (for the ping).
     */
    private pathGeometry(ids: string[]): {pts: Pt[]; marks: {id: string; d: number}[]; hidden: {from: number; to: number}[]; segs: {to: string; startD: number; len: number}[]} | null {
        const boxes = ids.map(id => this.boxForId(id));
        if (boxes.some(b => !b)) return null;
        if (ids.length < 2) {
            return {pts: [{x: boxes[0]!.x, y: boxes[0]!.y}], marks: [{id: ids[0], d: 0}], hidden: [], segs: []};
        }
        const edges: Pt[][] = [];
        for (let i = 1; i < ids.length; i++) {
            // Reuse the exact distributed route the edge was drawn with, so the token walks the
            // painted line (not a re-derived box-center one that could diverge / overlap).
            const e = this.edgeCache.get(`${ids[i - 1]}->${ids[i]}`) ?? this.routeBetween(ids[i - 1], ids[i], 0);
            if (!e) return null;
            edges.push(e);
        }

        const pts: Pt[] = [...edges[0]];
        const marks = [{id: ids[0], d: 0}];
        const hidden: {from: number; to: number}[] = [];
        // Where each edge's own route begins along the path, and its length — so a guard chip
        // (placed at fraction 0.38 of an edge) can be located as a distance along the path.
        const segs = [{to: ids[1], startD: 0, len: polylineLength(edges[0])}];
        for (let j = 1; j < edges.length; j++) {
            const d0 = polylineLength(pts);   // at node j's entry border (end of the previous edge)
            pts.push(edges[j][0]);            // node j's exit border (start of this edge)
            const d1 = polylineLength(pts);
            hidden.push({from: d0, to: d1});  // straight span across node j → token hidden here
            marks.push({id: ids[j], d: d0});  // ping node j as the token reaches it
            pts.push(...edges[j].slice(1));
            segs.push({to: ids[j + 1], startD: d1, len: polylineLength(edges[j])});
        }
        marks.push({id: ids[ids.length - 1], d: polylineLength(pts)}); // sink node arrival
        return {pts, marks, hidden, segs};
    }

    private isEdgeSelected(edge: {from: string; to: string; comp: boolean; timeout: boolean}) {
        const s = this.selectedEdge;
        return !!s && s.from === edge.from && s.to === edge.to && s.comp === edge.comp && s.timeout === edge.timeout;
    }

    /** Selecting a connection deselects the step, and the other way round: one thing at a time. */
    private onEdgeClick(e: MouseEvent, edge: {from: string; to: string; comp: boolean; timeout: boolean}) {
        e.stopPropagation();
        if (this.readOnly) return;
        this.selectedId = null;
        this.selectedEdge = this.isEdgeSelected(edge)
            ? null
            : {from: edge.from, to: edge.to, comp: edge.comp, timeout: edge.timeout};
    }

    private onNodeClick(e: MouseEvent, id: string) {
        e.stopPropagation();
        this.nodePressed = false;
        if (this.swallowNodeClick) { this.swallowNodeClick = false; return; }
        // In a monitoring view a click pins the step's card open (and a second click unpins it):
        // hover only shows it while the pointer is there, and the card is what the click was for.
        if (this.hasStateOverlay() && !e.shiftKey) {
            this.pinnedId = this.pinnedId === id ? null : id;
            this.cancelHoverHide();
        }
        this.dispatchEvent(new CustomEvent("ec-step-selected", {
            detail: {stepId: id}, bubbles: true, composed: true,
        }));
        this.selectedEdge = null;                              // one thing selected at a time
        if (e.shiftKey) return;                                // shift is line drawing, not focus
        this.selectedId = id;
        // Paused means paused. Focusing belongs to the simulation — it picks the paths the token
        // will take and lights them while the rest of the graph falls back — so on a graph whose
        // flow the operator has stopped, a click selects the node and the picture stays neutral.
        // Lighting up on click read as the animation starting itself again, because that lighting
        // is the animation's. Any focus left over from before the pause goes with it, rather than
        // sitting there pointing at a node that is no longer the selected one.
        if (!this.flowOn) {
            if (this.focusMode !== "auto") this.clearFocus();
            return;
        }
        if (e.altKey) { this.focusNextPath(id); return; }      // one path through the node, cycling
        // Plain click: filter to what's connected to it (its ancestors + descendants), dimming
        // the rest.
        this.focusReachable(id);
    }

    /** Root→sink paths passing through a node (falls back to all paths if none). */
    private pathsThrough(id: string): string[][] {
        const through = this.flowPaths.filter(p => p.includes(id));
        return through.length ? through : this.flowPaths;
    }

    /**
     * Re-derives the paths the animation and the focus work over, after any change to the graph.
     *
     * <p>A focus on a node that is still there survives the edit — losing it every time a field is
     * typed into would be its own annoyance — and one on a node that has just been deleted falls
     * back to animating everything. The path index is taken modulo the new length so the token
     * carries on from a path that exists rather than pointing past the end of the list.
     */
    private refreshFlowPaths() {
        this.flowPaths = allPaths(this.viewSteps());
        const focusStillThere = this.focusNodeId != null
            && (this.wf.steps ?? []).some(s => s.id === this.focusNodeId);
        if (this.focusMode !== "auto" && focusStillThere) {
            this.activePaths = this.pathsThrough(this.focusNodeId!);
        } else {
            this.focusMode = "auto";
            this.focusNodeId = null;
            this.activePaths = this.flowPaths;
        }
        const paths = this.activePaths.length ? this.activePaths : this.flowPaths;
        this.flowPathIndex = paths.length ? this.flowPathIndex % paths.length : 0;
        this.pulsedThisPath = new Set();
    }

    /**
     * Selecting a node changes what the simulation would animate; it does not decide whether it
     * animates. A paused simulation stays paused — the pause is the operator's, and having a click
     * on a node undo it made the play/pause button look broken.
     */
    private focusReachable(id: string) {
        this.focusMode = "reachable";
        this.focusNodeId = id;
        this.activePaths = this.pathsThrough(id);
        if (this.flowOn && !this.isMonitoring()) this.restartFlow(); // never wakes it, only re-aims it
        this.requestUpdate();
    }

    private focusNextPath(id: string) {
        const through = this.pathsThrough(id);
        if (this.focusMode === "path" && this.focusNodeId === id) {
            this.flowPathIndex = (this.flowPathIndex + 1) % through.length; // next path through it
        } else {
            this.focusMode = "path";
            this.focusNodeId = id;
            this.flowPathIndex = 0;
        }
        this.activePaths = through;
        this.pulsedThisPath = new Set();
        if (this.flowOn && !this.isMonitoring()) {
            this.flowStartTs = performance.now(); // restart the token from this path's beginning
        }
        this.requestUpdate();
    }

    private clearFocus() {
        this.focusMode = "auto";
        this.focusNodeId = null;
        this.activePaths = this.flowPaths;
        this.restartFlow();
        this.requestUpdate();
    }

    /**
     * The focused sub-graph — the nodes and edge keys to keep lit — or null in 'auto' focus, where
     * nothing is dimmed. 'reachable' (plain click) keeps every path through the clicked node,
     * 'path' (alt+click) only the one currently selected. Computed at render time and painted as a
     * class, so the dimming also holds in a process (monitoring) view, where the token animation —
     * which dims the same way while it runs — is switched off.
     */
    private focusSets(): {nodes: Set<string>; edges: Set<string>} | null {
        if (this.focusMode === "auto") return null;
        const paths = this.activePaths.length ? this.activePaths : this.flowPaths;
        if (paths.length === 0) return null;
        const universe = this.focusMode === "path" ? [paths[this.flowPathIndex % paths.length]] : paths;
        const nodes = new Set<string>(), edges = new Set<string>();
        for (const p of universe) {
            for (let i = 0; i < p.length; i++) {
                nodes.add(p[i]);
                if (i > 0) edges.add(`${p[i - 1]}->${p[i]}`);
            }
        }
        return {nodes, edges};
    }

    /** Restart the animation at the first active path (used when the focus set changes). */
    private restartFlow() {
        this.flowPathIndex = 0;
        this.flowStartTs = performance.now();
        this.pulsedThisPath = new Set();
    }

    private startFlow() {
        if (this.flowRaf) return;
        this.flowStartTs = performance.now();
        this.pulsedThisPath = new Set();
        const tick = (now: number) => {
            if (!this.flowOn) { this.flowRaf = 0; return; }
            this.stepFlow(now);
            this.flowRaf = requestAnimationFrame(tick);
        };
        this.flowRaf = requestAnimationFrame(tick);
    }

    private stopFlow() {
        if (this.flowRaf) cancelAnimationFrame(this.flowRaf);
        this.flowRaf = 0;
        this.pulseAt = {};
        this.pulseColor = {};
        this.pulseCount = {};
        this.pulsedThisPath = new Set();
        const root = this.renderRoot as unknown as ParentNode;
        root.querySelectorAll?.("[data-pulse]").forEach(el => (el as SVGElement).setAttribute("opacity", "0"));
        root.querySelectorAll?.("[data-edge]").forEach(el => el.classList.remove("dim", "active"));
        root.querySelectorAll?.(".node").forEach(el => el.classList.remove("dim"));
        const token = root.querySelector?.(".flow-token") as SVGElement | null;
        if (token) { token.style.opacity = "0"; token.style.fill = ""; }
    }

    /**
     * One animation frame: a single token walks the current path from its root to its sink; the
     * other edges dim, each node pings as the token reaches it, and when the path finishes the
     * next path takes over (looping). Runs off the Lit render path via direct SVG mutation.
     */
    private stepFlow(now: number) {
        const root = this.renderRoot as unknown as ParentNode;
        const token = root.querySelector?.(".flow-token") as SVGCircleElement | null;
        const paths = this.activePaths.length ? this.activePaths : this.flowPaths;
        if (!token || paths.length === 0) { if (token) token.style.opacity = "0"; return; }

        const idx = this.flowPathIndex % paths.length;
        const path = paths[idx];
        const geo = this.pathGeometry(path);
        if (!geo) return;
        const len = polylineLength(geo.pts) || 1;
        const speed = this.flowSpeed; // px per second (viewbar slider)
        const pausePx = 55;        // brief gap between paths
        const DWELL_MS = 1800;     // a long-running node holds the token this long…
        const PING_MS = 600;       // …re-pinging at this cadence (≈3 pulses) to signal "this takes a while"

        const byId = new Map(this.viewSteps().map(s => [s.id, s] as const));
        // Long-running steps — the token pauses on them and the node pulses several times: only the
        // types that wait by nature, USER_TASK (a human is in the loop) and WAIT_FOR_MESSAGE / TIMER.
        // A big `timeout` is NOT one of these: it is a deadline, not a wait — a normal ACTION with a
        // 30s timeout should ping once, like any other step, not three times as if it were slow.
        const SLOW_TYPES = new Set<StepType>(["USER_TASK", "WAIT_FOR_MESSAGE", "TIMER"]);
        // An AND-join synchronises: it waits for ALL its incoming branches. Treat it as a dwell
        // node so the token pauses there and we can light up the branches it is waiting for.
        const isAndJoin = (id: string) => {
            const s = byId.get(id);
            return !!s && s.type === "JOIN" && s.joinType !== "XOR" && preconditionsOf(s).length > 1;
        };
        const isSlow = (id: string) => {
            const s = byId.get(id);
            return !!s && (SLOW_TYPES.has(s.type) || isAndJoin(id));
        };
        // How many times a step tries — a step with `retries: N` runs up to N+1 times, simulating N
        // failures before it succeeds. That is the retry animation: N red pings then one normal.
        const attemptsOf = (id: string) => Math.max(0, byId.get(id)?.retries ?? 0) + 1;
        // A node holds the token (the animation lingers there): a retrying step for one ping per
        // attempt, a slow step for a single, longer dwell. Everything else just passes through.
        const dwellMsOf = (id: string) => {
            if (attemptsOf(id) > 1) return attemptsOf(id) * PING_MS;   // one ping per attempt
            if (isSlow(id)) return DWELL_MS;                           // a single, lingering ping
            return 0;
        };
        const dwells = (id: string) => dwellMsOf(id) > 0;

        const stops = geo.marks;
        let schedMs = (len / speed) * 1000;
        for (const m of stops) if (dwells(m.id)) schedMs += dwellMsOf(m.id);
        const pauseMs = (pausePx / speed) * 1000;
        const elapsed = now - this.flowStartTs;

        if (elapsed >= schedMs + pauseMs) {
            // In 'path' focus we loop the chosen path; otherwise advance to the next one.
            if (this.focusMode !== "path") this.flowPathIndex = (idx + 1) % paths.length;
            this.flowStartTs = now;
            this.pulsedThisPath = new Set();
            this.flowPrevPosD = 0;
            return;
        }

        // Walk the polyline at constant speed, holding at each long-running node for DWELL_MS.
        // posD is the token's distance along the path; dwellId is the node it currently sits in.
        let acc = 0, prevD = 0, posD = len;
        let dwellId: string | null = null;
        for (const m of stops) {
            const segMs = ((m.d - prevD) / speed) * 1000;
            if (elapsed < acc + segMs) { posD = prevD + (segMs <= 0 ? 0 : (elapsed - acc) / segMs) * (m.d - prevD); break; }
            acc += segMs;
            if (dwells(m.id)) {
                const dm = dwellMsOf(m.id);
                if (elapsed < acc + dm) { posD = m.d; dwellId = m.id; break; }
                acc += dm;
            }
            prevD = m.d;
            posD = m.d;
        }

        // Position the token; hide it while it crosses (or dwells inside) a node, and during the
        // brief inter-path pause.
        const clamped = Math.min(posD, len);
        const p = polylinePointAt(geo.pts, clamped / len);
        token.setAttribute("cx", String(p.x));
        token.setAttribute("cy", String(p.y));
        const crossingNode = geo.hidden.some(hr => clamped >= hr.from && clamped <= hr.to);
        token.style.opacity = (elapsed <= schedMs && !crossingNode && !dwellId) ? "1" : "0";

        // On an error/compensation path (its last edge is a compensation edge), the failing
        // compensable node ultimately fails — every attempt reds. The compensation step is the
        // (successful) recovery, so it — and the token — keep their normal colour.
        const errorNodes = new Set<string>();
        // Nodes whose next hop on this path is their on-timeout branch: they end by timing out.
        const timeoutNodes = new Set<string>();
        for (let i = 1; i < path.length; i++) {
            const s = byId.get(path[i - 1]);
            if (s && s.compensable && s.compensationStepId === path[i]) errorNodes.add(path[i - 1]);
            if (s && timeoutTargets(s).includes(path[i])) timeoutNodes.add(path[i - 1]);
        }

        // Fire attempt `n` (1-based) of a node's ping, choosing its colour. A retrying step's failed
        // attempts (all but the last) ping red; the last attempt is the outcome: red if it ultimately
        // fails into a compensation, amber if it times out into an on-timeout branch, else normal.
        const firePing = (id: string, n: number) => {
            this.pulseAt[id] = now;
            this.pulseCount[id] = n;
            const attempts = attemptsOf(id);
            let color = "";
            if (attempts > 1 && n < attempts) color = "#dc2626";   // a failing retry attempt
            else if (errorNodes.has(id)) color = "#dc2626";         // last attempt fails → compensation
            else if (timeoutNodes.has(id)) color = "#d97706";       // last attempt times out → on-timeout
            this.pulseColor[id] = color;
        };

        // Ping each node as the token reaches it — the first attempt.
        for (const m of stops) {
            if (posD >= m.d && !this.pulsedThisPath.has(m.id)) {
                firePing(m.id, 1);
                this.pulsedThisPath.add(m.id);
            }
        }

        // As the token reaches the middle of a guarded edge, pop its precondition chip once —
        // a one-shot pulse (via the Web Animations API, so it replays cleanly each pass).
        for (const seg of geo.segs) {
            const s = byId.get(seg.to);
            if (!s?.preconditionExpression) continue;
            const gd = seg.startD + 0.38 * seg.len;     // where the chip sits (renderGuard uses 0.38)
            if (this.flowPrevPosD < gd && posD >= gd) {
                const q = `.guard[data-guard="${seg.to}"]`;
                (root.querySelector(`${q} .guard-chip`) as SVGGElement | null)?.animate?.(
                    [{transform: "scale(1.22)"}, {transform: "scale(1.6)", offset: 0.4}, {transform: "scale(1.22)"}],
                    {duration: 520, easing: "ease-out"});
                (root.querySelector(`${q} .guard-halo`) as SVGElement | null)?.animate?.(
                    [{opacity: "0.38"}, {opacity: "0.8", offset: 0.4}, {opacity: "0.38"}],
                    {duration: 520, easing: "ease-out"});
            }
        }
        this.flowPrevPosD = posD;
        // A retrying node re-pings once per PING_MS while the token dwells — the next attempt, red
        // until the last. A slow (non-retrying) node dwells but pings only once: it is slow, not
        // failing, so the token just lingers there.
        if (dwellId && attemptsOf(dwellId) > 1 && now - (this.pulseAt[dwellId] ?? 0) >= PING_MS) {
            const n = (this.pulseCount[dwellId] ?? 1) + 1;
            if (n <= attemptsOf(dwellId)) firePing(dwellId, n);
        }

        // The currently-animated path's edges (brightest) and, in a focus mode, the "universe"
        // to keep un-dimmed (the reachable sub-graph, or just the chosen path). In auto mode
        // there is no universe, so everything but the animated path dims.
        const activeEdges = new Set<string>();
        for (let i = 1; i < path.length; i++) {
            activeEdges.add(`${path[i - 1]}->${path[i]}`);
            // Light the on-timeout edge (its own key) when this hop is the on-timeout branch.
            const hop = byId.get(path[i - 1]);
            if (hop && timeoutTargets(hop).includes(path[i])) activeEdges.add(`${path[i - 1]}~t~${path[i]}`);
        }
        // While the token synchronises at an AND-join, light up ALL its incoming branches (and keep
        // their source nodes lit) — a visual "waiting for every branch to complete".
        const syncNodes = new Set<string>();
        if (dwellId && isAndJoin(dwellId)) {
            for (const pre of preconditionsOf(byId.get(dwellId)!)) {
                activeEdges.add(`${pre}->${dwellId}`);
                syncNodes.add(pre);
            }
        }
        let unionEdges: Set<string> | null = null;
        let focusNodes: Set<string> | null = null;
        if (this.focusMode !== "auto") {
            unionEdges = new Set();
            focusNodes = new Set();
            const universe = this.focusMode === "path" ? [path] : paths;
            for (const pth of universe) {
                for (let i = 0; i < pth.length; i++) {
                    focusNodes.add(pth[i]);
                    if (i > 0) unionEdges.add(`${pth[i - 1]}->${pth[i]}`);
                }
            }
        }

        // Sequence AND compensation edges (both carry data-edge): the animated path is 'active',
        // and anything outside the focus universe (or, in auto mode, off the current path) dims.
        root.querySelectorAll?.("[data-edge]").forEach(el => {
            const key = (el as SVGElement).dataset.edge ?? "";
            const isActive = activeEdges.has(key);
            const dim = unionEdges ? (!unionEdges.has(key) && !isActive) : !isActive;
            el.classList.toggle("active", isActive);
            el.classList.toggle("dim", dim);
        });

        // Dim nodes that don't take part in the animated path (mirroring the edges), and render
        // the node pings. In a focus mode the whole focus universe stays lit; in auto mode only
        // the current path's nodes stay lit.
        const pathNodes = new Set(path);
        for (const s of this.viewSteps()) {
            const g = root.querySelector?.(`.node[data-node="${s.id}"]`) as SVGGElement | null;
            const onPath = pathNodes.has(s.id) || syncNodes.has(s.id);
            const dim = focusNodes ? (!focusNodes.has(s.id) && !onPath) : !onPath;
            if (g) g.classList.toggle("dim", dim);
            const ring = root.querySelector?.(`[data-pulse="${s.id}"]`) as SVGCircleElement | null;
            if (!ring) continue;
            const t0 = this.pulseAt[s.id];
            const dt = t0 ? (now - t0) / 1000 : Infinity;
            // A node trembles briefly while a red ping is fresh — a failed attempt (retry) or a
            // failure that triggers compensation (CSS @keyframes ec-shake).
            if (g) g.classList.toggle("err", this.pulseColor[s.id] === "#dc2626" && dt < 0.5);
            if (dt > 0.6) { ring.setAttribute("opacity", "0"); continue; }
            const k = dt / 0.6;
            const base = Math.max(this.sizeOfStep(s).w, this.sizeOfStep(s).h) / 2;
            ring.style.fill = this.pulseColor[s.id] || "";  // red on error nodes, else default
            ring.setAttribute("r", String(base + k * 16));
            ring.setAttribute("opacity", String((1 - k) * 0.45));
        }
    }

    // ── Render ────────────────────────────────────────────────────────────────

    /** The rubber-band line drawn from the source node to the cursor while ctrl+dragging a link. */
    private renderLinkDraft() {
        if (!this.linkingFrom || !this.linkCursor) return nothing;
        const b = this.boxForId(this.linkingFrom);
        if (!b) return nothing;
        const start = borderTowards(b, this.linkCursor.x, this.linkCursor.y);
        return svg`<line class="link-draft ${this.linkingKind === "compensation" ? "comp" : this.linkingKind === "timeout" ? "timeout" : this.linkingKind === "loop" ? "loop" : ""}" x1="${start.x}" y1="${start.y}"
                         x2="${this.linkCursor.x}" y2="${this.linkCursor.y}"/>`;
    }

    /** Whether the graph is big enough to have a minimap at all (collapsed or not). */
    private showsMinimap(): boolean {
        return (this.wf.steps ?? []).length >= 2 && this.viewW > 0 && !!this.graphBounds();
    }

    /** Collapses or restores the minimap, remembered per browser (best effort: storage may be off). */
    private toggleMinimap(collapsed: boolean) {
        this.minimapCollapsed = collapsed;
        try { window.localStorage.setItem(MINIMAP_COLLAPSED_KEY, collapsed ? "1" : "0"); } catch { /* not remembered */ }
    }

    /**
     * A modux-style minimap: the whole graph in miniature with the current viewport framed. It can
     * be collapsed to a small button (and the fit clears whichever of the two is drawn).
     */
    private renderMinimap() {
        const b = this.graphBounds();
        if (!b || !this.showsMinimap()) return nothing;
        if (this.minimapCollapsed) {
            return html`
                <button class="minimap-open" title="Show the minimap"
                        @mousedown="${(e: MouseEvent) => e.stopPropagation()}"
                        @click="${(e: MouseEvent) => { e.stopPropagation(); this.toggleMinimap(false); }}">${iconMinimap}</button>`;
        }
        const {w: mw, h: mh, scale} = minimapSize(b);
        // The scene rectangle currently visible on screen, in scene coords.
        const vx = -this.panX / this.zoomK, vy = -this.panY / this.zoomK;
        const vw = this.viewW / this.zoomK, vh = this.viewH / this.zoomK;
        const scrub = (e: MouseEvent) => {
            const box = (e.currentTarget as Element).getBoundingClientRect();
            this.centerOn(b.minX + (e.clientX - box.left) / scale, b.minY + (e.clientY - box.top) / scale);
        };
        return html`
            <div class="minimap" style="width:${mw}px;height:${mh}px"
                 title="Minimap — click or drag to navigate"
                 @mousedown="${(e: MouseEvent) => { e.stopPropagation(); this.miniDrag = true; scrub(e); }}"
                 @mousemove="${(e: MouseEvent) => { if (this.miniDrag) scrub(e); }}"
                 @mouseup="${() => { this.miniDrag = false; }}"
                 @mouseleave="${() => { this.miniDrag = false; }}">
                <svg viewBox="0 0 ${b.w} ${b.h}" width="${mw}" height="${mh}">
                    ${this.viewSteps().map(s => {
                        const p = this.positions[s.id];
                        if (!p) return nothing;
                        const sz = this.sizeOfStep(s), st = styleOf(s.type);
                        return svg`<rect class="mini-node" x="${p.x - b.minX}" y="${p.y - b.minY}" width="${sz.w}" height="${sz.h}"
                                         rx="4" fill="${st.fill}" stroke="${st.stroke}" stroke-width="2" style="--ec-tint: ${st.stroke}"/>`;
                    })}
                    <rect class="mini-view" x="${vx - b.minX}" y="${vy - b.minY}" width="${vw}" height="${vh}"/>
                </svg>
                <button class="minimap-close" title="Hide the minimap"
                        @mousedown="${(e: MouseEvent) => e.stopPropagation()}"
                        @click="${(e: MouseEvent) => { e.stopPropagation(); this.toggleMinimap(true); }}">×</button>
            </div>`;
    }

    /** True when a monitoring overlay is present — the graph is a live monitor, not a simulator. */
    private isMonitoring() { return Object.keys(this.overlayData).length > 0; }

    /**
     * True only when the overlay carries per-step execution *state* (a single-process view, where
     * dimming the not-yet-visited parts is meaningful). A definition view attaches a counts-only
     * overlay (how many live processes sit on each step) with no state — there is no single
     * execution to trace, so nothing should be dimmed: the whole graph stays active by default.
     */
    private hasStateOverlay() {
        return Object.values(this.overlayData).some(o => !!o?.state);
    }

    /** In a monitoring overlay, a step is "visited" once the process has reached it (any state
     *  other than not-yet-started PENDING). Used to dim the parts the process hasn't passed. */
    private isVisited(id: string): boolean {
        if (isGroupNodeId(id)) return this.groupMembers(groupIdOf(id)).some(m => this.isVisited(m.id));
        const ov = this.overlayData[id];
        const st = ov?.state;
        if (!st || st === "PENDING") return false;
        // Cancelled before it ever started (the flow went another way, or the process ended first):
        // the process never passed through it, so it is dimmed with the rest of what did not run.
        if (st === "CANCELLED" && !ov.startedAt && ov.order == null && !ov.cancelledPass) return false;
        return true;
    }

    /**
     * True when this step ran as a compensation — it is some compensable step's
     * {@link WorkflowStep.compensationStepId} and this process actually reached it.
     *
     * <p>Worth its own colour because the state alone misreads: a compensation that completes is
     * `COMPLETED`, drawn in the same green as the work it just undid, so a rolled-back process
     * looked like a successful one with a few extra green boxes. Amber says the step did its job
     * and the job was undoing something.
     *
     * <p>A compensation the process never needed keeps its ordinary look — this is about what ran,
     * not about what the definition declares.
     */
    private ranAsCompensation(id: string): boolean {
        const st = this.overlayData[id]?.state;
        if (!st || st === "PENDING" || st === "CANCELLED") return false;
        return this.compensationTargets().has(id);
    }

    /** {@link compTargets} for the current definition, computed once per graph rather than per node. */
    private compensationTargets(): Set<string> {
        const steps = this.wf.steps ?? [];
        if (this.compTargetsFor !== steps) {
            this.compTargetsCache = compTargets(steps);
            this.compTargetsFor = steps;
        }
        return this.compTargetsCache;
    }

    /** True when the overlay carries per-step heat histograms — i.e. this is a definition view that
     *  can offer the stopped/waiting heatmap. The single-process monitoring view ships no heat. */
    private hasHeatData() {
        return Object.values(this.overlayData).some(o => Array.isArray(o?.heat));
    }

    /** A step's stopped/waiting task count within the last `heatDays` days: the sum of the histogram
     *  buckets `[0, heatDays)`. */
    private heatValue(id: string): number {
        const heat = this.overlayData[id]?.heat;
        if (!heat) return 0;
        let sum = 0;
        const n = Math.min(this.heatDays, heat.length);
        for (let i = 0; i < n; i++) sum += heat[i] ?? 0;
        return sum;
    }

    /** Tint intensity (0–100) for a node's heat, relative to the hottest node in the current window.
     *  A mild gamma + a floor keep any non-zero step visibly warm rather than washed out. */
    private heatIntensity(id: string): number {
        const v = this.heatValue(id);
        if (v <= 0 || this.heatMax <= 0) return 0;
        return Math.round(18 + 82 * Math.pow(v / this.heatMax, 0.7));
    }

    /** Floating view/animation controls (bottom-left, clear of the toolbar and the minimap). */
    private renderViewbar() {
        // In a monitoring view the token simulation is off, so only the zoom controls are shown.
        const sim = this.isMonitoring() ? nothing : html`
            <button class="vbtn" title="${this.flowOn ? "Pause token flow" : "Play token flow"}"
                    @click="${() => { this.flowOn = !this.flowOn; }}">${this.flowOn ? "⏸" : "▶"}</button>
            <input class="vspeed" type="range" min="80" max="520" step="10"
                   title="Animation speed" .value="${String(this.flowSpeed)}"
                   @input="${(e: Event) => { this.flowSpeed = Number((e.target as HTMLInputElement).value); }}"/>`;
        // Definition view: a heatmap of where stopped/waiting tasks pile up, with a last-N-days
        // window. Both operate client-side on the per-step heat histograms already in the overlay.
        const heat = !(this.heatmap || this.hasHeatData()) ? nothing : html`
            <button class="vbtn ${this.heatmapOn ? "on" : ""}" title="Toggle stopped/waiting heatmap"
                    @click="${() => { this.heatmapOn = !this.heatmapOn; }}">🔥</button>
            ${this.heatmapOn ? html`
                <input class="vspeed" type="range" min="1" max="90" step="1"
                       title="Show tasks from the last ${this.heatDays} day(s)"
                       .value="${String(this.heatDays)}"
                       @input="${(e: Event) => { this.heatDays = Number((e.target as HTMLInputElement).value); }}"/>
                <span class="vlabel" title="Heatmap window">${this.heatDays}d</span>
            ` : nothing}`;
        return html`
            <div class="viewbar" @mousedown="${(e: MouseEvent) => e.stopPropagation()}">
                ${sim}
                ${heat}
                <button class="vbtn" title="Zoom out (⌘− / Ctrl−)" aria-label="Zoom out" @click="${() => this.zoomOut()}">−</button>
                <button class="vbtn" title="Zoom in (⌘+ / Ctrl+)" aria-label="Zoom in" @click="${() => this.zoomIn()}">+</button>
                <button class="vbtn" title="Fit graph to view (⌘0 / Ctrl0)" @click="${() => this.fitToView()}">${iconFit}</button>
                <button class="vbtn" title="Export the graph as SVG (light, on white)"
                        @click="${this.exportGraph}">${iconDownload}</button>
                ${this.noExpand ? nothing : html`
                    <button class="vbtn" title="${this.fullscreen ? "Collapse" : "Expand"}"
                            @click="${() => this.toggleFullscreen()}">${this.fullscreen ? "✕" : "⤢"}</button>`}
            </div>`;
    }

    render() {
        if (!this.layoutReady) {
            return html`<div class="loading">Computing layout…</div>`;
        }

        const steps = this.viewSteps();
        this.focusPaint = this.focusSets(); // read by renderEdges / renderNode / renderGuard below
        // Relative tint scale for the heatmap: the hottest node in the current window is the max.
        this.heatMax = this.heatmapOn && this.hasHeatData()
            ? steps.reduce((m, s) => Math.max(m, this.heatValue(s.id)), 0)
            : 0;

        return html`
            <!-- tabindex so the graph can hold keyboard focus: Delete has to reach it, and inside
                 an IDE webview nothing else is going to hand it the key. Focus is taken on a click
                 in the canvas rather than on load, so opening a file never steals it. -->
            <div class="root ${this.fullscreen ? "fullscreen" : ""}"
                 tabindex="0" @keydown="${this.onKeyDown}">
                ${this.readOnly ? nothing : this.renderToolbar()}
                ${this.showMeta && (this.bodyFrames?.length ?? 0) === 0 ? this.renderMeta() : ""}
                ${this.layoutError ? html`<div class="error">⚠ ${this.layoutError}</div>` : ""}
                <div class="workspace">
                    ${this.readOnly ? nothing : this.renderPalette()}
                    <div class="canvas-wrap">
                        ${this.renderBodyCrumbs()}
                        ${this.renderViewbar()}
                        ${this.paletteLink && !this.readOnly ? html`<div class="link-hint ${(this.bodyFrames?.length ?? 0) ? "below-crumbs" : ""}" role="status">${this.linkHint()}</div>` : nothing}
                        <svg width="100%" height="100%" class="canvas ${this.panning ? "panning" : ""} ${this.paletteLink && !this.readOnly ? "linking" : ""}"
                             @mousedown="${this.onCanvasMouseDown}">
                            <defs>
                                <!-- The arrowhead is what tells you which way a line runs. Filled
                                     via CSS rather than context-stroke (which JCEF does not render),
                                     so the head shows in both the VSCode webview and IntelliJ: a
                                     sequence line gets the edge colour, a compensation line red. -->
                                <marker id="ec-arrow" markerWidth="15" markerHeight="15"
                                        refX="12" refY="5" orient="auto" markerUnits="userSpaceOnUse">
                                    <path d="M0,0 L0,10 L13,5 z"/>
                                </marker>
                                <marker id="ec-arrow-comp" markerWidth="15" markerHeight="15"
                                        refX="12" refY="5" orient="auto" markerUnits="userSpaceOnUse">
                                    <path d="M0,0 L0,10 L13,5 z"/>
                                </marker>
                                <marker id="ec-arrow-timeout" markerWidth="15" markerHeight="15"
                                        refX="12" refY="5" orient="auto" markerUnits="userSpaceOnUse">
                                    <path d="M0,0 L0,10 L13,5 z"/>
                                </marker>
                                <marker id="ec-arrow-loop" markerWidth="15" markerHeight="15"
                                        refX="12" refY="5" orient="auto" markerUnits="userSpaceOnUse">
                                    <path d="M0,0 L0,10 L13,5 z"/>
                                </marker>
                                <filter id="ec-shadow" x="-20%" y="-20%" width="140%" height="150%">
                                    <feDropShadow dx="0" dy="1" stdDeviation="1.2" flood-color="#0f172a"
                                                  flood-opacity="0.10"/>
                                </filter>
                            </defs>
                            <g class="scene" transform="translate(${this.panX},${this.panY}) scale(${this.zoomK})">
                                ${this.renderGroupFrames()}
                                ${this.renderEdges()}
                                ${this.renderGroupRouteEdges()}
                                ${steps.map(s => isGroupNodeId(s.id) ? this.renderGroupNode(s) : this.renderNode(s))}
                                ${this.renderGuards(steps)}
                                ${this.renderLinkDraft()}
                                ${this.flowOn ? svg`<circle class="flow-token" r="5.5" cx="-100" cy="-100"/>` : nothing}
                            </g>
                        </svg>
                        ${this.renderMinimap()}
                        ${this.renderOverlayTooltip()}
                    </div>
                    ${this.selectedId && !this.readOnly ? this.renderPanel() : ""}
                    ${this.selectedEdge && !this.readOnly ? this.renderEdgePanel() : ""}
                </div>
                ${this.palettePlacing && this.paletteGhost ? html`
                    <div class="palette-ghost" style="left:${this.paletteGhost.x}px; top:${this.paletteGhost.y}px">
                        ${this.paletteHoverNode ? "＋ connect " : "＋ "}${this.palettePlacing}
                    </div>` : nothing}
            </div>
        `;
    }

    /** Where the graph is while an inline body is being edited: the definition › each PROCESS › …, each one a way back. */
    private renderBodyCrumbs() {
        if ((this.bodyFrames?.length ?? 0) === 0) return nothing;
        const names = this.bodyFrames.map((f, i) => {
            const step = (f.wf.steps ?? []).find(s => s.id === f.stepId);
            return {label: i === 0 ? (f.wf.name || "workflow") : "", step: step?.name || f.stepId};
        });
        const depth = (this.bodyFrames?.length ?? 0);
        return html`
            <div class="body-crumbs" role="navigation" aria-label="Inline body path">
                <button class="crumb" title="Back to the workflow" @click="${() => this.leaveBody(depth)}">${names[0].label}</button>
                ${names.map((n, i) => html`<span class="crumb-sep">›</span>${i === depth - 1
                    ? html`<span class="crumb current" title="Editing the inline body of ${n.step}">${n.step} <em>(inline body)</em></span>`
                    : html`<button class="crumb" @click="${() => this.leaveBody(depth - 1 - i)}">${n.step}</button>`}`)}
                <button class="crumb-back nbtn" title="Back (Esc)" @click="${() => this.leaveBody()}">↩ Back</button>
            </div>`;
    }

    /**
     * The palette's sections as they are shown now: with a search, only the matching items, only the
     * sections that have one, all unfolded; without one, every item, each section folded or not as
     * the reader left it.
     */
    private visiblePaletteSections(): {id: string; label: string; collapsed: boolean;
            items: ({kind: "step"; type: StepType} | {kind: "link"; link: LinkKind})[]}[] {
        const q = this.paletteQuery.trim();
        const sections = [
            ...PALETTE_SECTIONS.map(sec => ({id: sec.id, label: sec.label,
                items: sec.types.filter(t => paletteItemMatches(q, t, t)).map(t => ({kind: "step" as const, type: t}))})),
            {id: RELATIONS_SECTION.id, label: RELATIONS_SECTION.label,
                items: RELATIONS.filter(r => paletteItemMatches(q, r.kind, r.label)).map(r => ({kind: "link" as const, link: r.kind}))},
        ];
        return q
            ? sections.filter(sec => sec.items.length).map(sec => ({...sec, collapsed: false}))
            : sections.map(sec => ({...sec, collapsed: this.paletteCollapsed.has(sec.id)}));
    }

    /** Folds a palette section away, or opens it again; remembered for the next editor. */
    private togglePaletteSection(id: string) {
        const next = new Set(this.paletteCollapsed);
        if (next.has(id)) next.delete(id); else next.add(id);
        this.paletteCollapsed = next;
        try { window.localStorage.setItem(PALETTE_COLLAPSED_KEY, JSON.stringify([...next])); } catch { /* not remembered */ }
    }

    private onPaletteSearchInput(e: Event) {
        this.paletteQuery = (e.target as HTMLInputElement).value;
    }

    /**
     * Keys in the search box. Escape clears it (and, already empty, hands focus back to the graph);
     * Enter picks the first match when that is a relation — the palette's only click-to-pick item:
     * step types are added by dragging them onto the canvas, which a key cannot stand in for.
     */
    private onPaletteSearchKeyDown(e: KeyboardEvent) {
        if (e.key === "Escape") {
            e.preventDefault();
            e.stopPropagation();
            if (this.paletteQuery) this.paletteQuery = "";
            else this.focusRoot();
            return;
        }
        if (e.key === "Enter") {
            e.preventDefault();
            if (!this.paletteQuery.trim()) return;
            const first = this.visiblePaletteSections()[0]?.items[0];
            if (first?.kind === "link" && this.paletteLink !== first.link) this.pickPaletteLink(first.link);
        }
    }

    /** Puts the caret in the palette's search box ("/" in the graph), selecting what is typed there. */
    private focusPaletteSearch() {
        const input = (this.renderRoot as unknown as ParentNode)
            .querySelector<HTMLInputElement>(".palette-search input");
        input?.focus({preventScroll: true});
        input?.select();
    }

    private focusRoot() {
        (this.renderRoot as unknown as ParentNode)
            .querySelector<HTMLElement>(".root")?.focus({preventScroll: true});
    }

    /**
     * The left rail: a search box, then the step types in themed sections and the relations — pick
     * one, then a source step and its target (the modifier drags do the same without the palette).
     * Each section folds under its header; chips sit in two columns (one in a narrow editor).
     */
    private renderPalette() {
        const sections = this.visiblePaletteSections();
        const filtering = this.paletteQuery.trim() !== "";
        return html`
            <div class="palette" aria-label="Step palette">
                <div class="palette-search">
                    <input type="search" placeholder="Search steps  /" aria-label="Search the palette"
                           spellcheck="false" autocomplete="off"
                           .value="${this.paletteQuery}"
                           @input="${this.onPaletteSearchInput}"
                           @keydown="${this.onPaletteSearchKeyDown}">
                </div>
                ${filtering && !sections.length ? html`<div class="palette-empty" role="status">No matches</div>` : nothing}
                ${sections.map(sec => html`
                    <div class="palette-section" data-section="${sec.id}">
                        <button class="palette-title palette-header" type="button"
                                aria-expanded="${sec.collapsed ? "false" : "true"}"
                                ?disabled="${filtering}"
                                title="${filtering ? sec.label : (sec.collapsed ? "Show" : "Hide") + " " + sec.label}"
                                @click="${() => this.togglePaletteSection(sec.id)}">
                            <span class="palette-chevron" aria-hidden="true">${sec.collapsed ? "▸" : "▾"}</span>${sec.label}
                        </button>
                        ${sec.collapsed ? nothing : html`
                            <div class="palette-grid">
                                ${sec.items.map(item => item.kind === "step" ? this.renderPaletteStep(item.type) : this.renderPaletteLink(item.link))}
                            </div>`}
                    </div>`)}
            </div>
        `;
    }

    private renderPaletteStep(t: StepType) {
        return html`
            <div class="palette-item" data-type="${t}"
                 title="${t} — drag onto the canvas to add one (drop on a node to connect it)"
                 @mousedown="${(e: MouseEvent) => this.startPaletteDrag(e, t)}">
                ${paletteIcon(t)}
                <span class="palette-label">${t.split("_").map((part, i) => i ? html`_<wbr>${part}` : part)}</span>
            </div>`;
    }

    private renderPaletteLink(kind: LinkKind) {
        const r = relationOf(kind);
        return html`
            <div class="palette-item palette-link ${this.paletteLink === r.kind ? "active" : ""}"
                 role="button" aria-pressed="${this.paletteLink === r.kind ? "true" : "false"}" data-link="${r.kind}"
                 title="${r.label} — or ${r.shortcut}. Click it, then a source step (${r.from}), then the target."
                 @mousedown="${(e: MouseEvent) => this.togglePaletteLink(e, r.kind)}">
                ${relationIcon(r.kind)}
                <span class="palette-label">${r.label}</span>
            </div>`;
    }

    /** The canvas hint while a palette relation is picked: what to click next, or why a step cannot start it. */
    private linkHint(): string {
        const kind = this.paletteLink;
        if (!kind) return "";
        const r = relationOf(kind);
        if (this.linkingFrom) return `${r.label} from ${this.linkingFrom}: now click the target step · Esc cancels`;
        const hovered = this.hoverId ? this.wf.steps.find(s => s.id === this.hoverId) : undefined;
        if (hovered && !canStartLink(kind, hovered.type)) {
            return `A ${hovered.type} step cannot start a ${r.label.toLowerCase()} link — it starts from ${r.from}`;
        }
        return `${r.label}: click the source step (${r.from}), then the target — or drag between them · Esc or a click on the empty canvas cancels`;
    }

    /**
     * The panel for a selected connection: edit the condition (guard) that gates arriving at the
     * target step by THIS route. Compensation links carry no condition — they are rollback wiring,
     * not flow — so that case only says so.
     */
    private renderEdgePanel() {
        const edge = this.selectedEdge;
        if (!edge) return "";
        const from = this.wf.steps.find(s => s.id === edge.from);
        const to = this.wf.steps.find(s => s.id === edge.to);
        if (!from || !to) return "";
        return html`
            ${this.propertiesFolded("Connection") ?? html`<div class="properties ${this.propertiesPlace().mode}" style="width: ${this.propertiesPlace().width}px">
                ${this.renderPropertiesResizer()}
                <div class="prop-header">
                    <span>${edge.comp ? "Compensation" : edge.timeout ? "On timeout" : "Connection"}</span>
                    ${this.renderPropertiesFold()}
                    <button class="del-btn" title="Delete connection"
                            @click="${() => this.deleteEdge(edge)}">🗑</button>
                    <button class="close-btn" title="Close"
                            @click="${() => this.selectedEdge = null}">✕</button>
                </div>
                <div class="prop-body">
                    <div class="edge-route">
                        <span class="edge-node">${from.name}</span>
                        <span class="edge-arrow">${edge.timeout ? "⏱→" : "→"}</span>
                        <span class="edge-node">${to.name}</span>
                    </div>
                    ${edge.comp ? html`
                        <p class="edge-note">A compensation link: it wires ${from.name}'s rollback,
                            not flow, so it carries no condition.</p>
                    ` : edge.timeout ? html`
                        <p class="edge-note">An on-timeout branch: if <strong>${from.name}</strong> does
                            not finish within its timeout, the flow routes here instead of failing the
                            process (retries, if any, are tried first).</p>
                        <div class="field">
                            <label class="field-label">Timeout (ms)</label>
                            <input class="inp" type="number" min="0" .value="${String(from.timeout ?? 0)}"
                                   @change="${(e: Event) => this.updateStep(from.id, {timeout: Number((e.target as HTMLInputElement).value)})}"/>
                        </div>
                    ` : html`
                        <div class="field">
                            <label class="field-label">Precondition — take this route only when…</label>
                            <textarea class="inp" rows="3"
                                      placeholder="JEXL, e.g. status == 'vip'. Leave blank for the default/else branch."
                                      .value="${guardOf(to, from.id) ?? ""}"
                                      @change="${(e: Event) => this.setGuard(to, from.id, (e.target as HTMLTextAreaElement).value)}"></textarea>
                        </div>
                        ${from.type === "CHOICE" ? html`
                            <p class="edge-note">This is a CHOICE branch. At runtime the branches are
                                tried from the longest condition to the shortest, and the first that
                                holds is taken — exclusively. A blank condition is the default (else),
                                taken only when no other holds.</p>` : nothing}
                    `}
                </div>
            </div>`}
        `;
    }

    /**
     * Declares the workflow active, disabled or archived — one of three, never two at once.
     *
     * <p>Each state writes exactly the flag it means and clears the other, so the file says one
     * thing: `disabled: true`, or `archived: true`, or neither. Both at once would not be wrong to
     * the engine, which refuses new instances on either, but it is two answers to one question.
     */
    private setDeclaredState(state: "ACTIVE" | "DISABLED" | "ARCHIVED") {
        this.updateWf({
            status: state === "ACTIVE" ? undefined : state,
            disabled: undefined,    // the older spelling; one answer per question
            archived: undefined,
        });
    }

    /** What the definition declares about itself, for the badge. */
    private declaredState(): "ACTIVE" | "DISABLED" | "ARCHIVED" {
        if (this.wf.archived || this.wf.status === "ARCHIVED") return "ARCHIVED";
        if (this.wf.disabled || this.wf.status === "DISABLED") return "DISABLED";
        return "ACTIVE";
    }

    /* eslint-disable-next-line */

    private renderToolbar() {
        const status = this.declaredState();
        return html`
            <div class="toolbar">
                <span class="wf-name">${(this.bodyFrames?.length ?? 0) ? this.bodyFrames[0].wf.name : this.wf.name}</span>
                ${(this.bodyFrames?.length ?? 0) ? nothing : html`<span class="badge badge-${status.toLowerCase()}">${status}</span>`}
                <div style="flex:1"></div>
                ${this.hostExecution && !this.readOnly ? html`
                    <button class="nbtn run-workflow" ?disabled="${this.hostExecutionStopping}" title="Run this workflow on the configured test engine"
                            @click="${() => this.requestWorkflowExecution()}">
                        <span aria-hidden="true">▶</span> Run workflow
                    </button>` : nothing}
                ${this.hostLocalRun && !this.readOnly ? html`
                    <button class="nbtn run-local" title="Run this workflow on this machine with the EventConductor runner, like a main"
                            @click="${() => this.requestLocalRun(false)}">
                        <span aria-hidden="true">▷</span> Run locally
                    </button>
                    <button class="nbtn debug-local" title="Debug this workflow on this machine: node breakpoints, step through, variables"
                            @click="${() => this.requestLocalRun(true)}">
                        <span aria-hidden="true">●</span> Debug locally
                    </button>` : nothing}
                ${this.hostExecution && this.hostExecutionActive ? html`
                    <button class="nbtn" title="Cancel the execution shown here and its child workflows on the engine"
                            ?disabled="${this.hostExecutionStopping}" @click="${() => this.requestWorkflowStop()}">
                        <span aria-hidden="true">■</span> ${this.hostExecutionStopping ? "Stopping…" : "Stop execution"}
                    </button>` : nothing}
                <button class="nbtn" title="Re-run ELK layout"
                        @click="${() => this.relayout()}">
                    ${iconSitemap}
                    Re-layout
                </button>
                ${!this.readOnly && (this.bodyFrames?.length ?? 0) === 0 ? html`
                    <button class="nbtn" @click="${() => this.showMeta = !this.showMeta}">
                        ${iconCog}
                        Settings
                    </button>
                ` : nothing}
                ${!this.readOnly ? html`
                    <button class="nbtn ${this.showHelp ? "on" : ""}" title="Editing gestures"
                            @click="${() => this.showHelp = !this.showHelp}">
                        <span class="help-q">?</span>
                        Help
                    </button>
                ` : nothing}
            </div>
            ${this.showHelp && !this.readOnly ? this.renderHelp() : nothing}
        `;
    }

    /** A small legend of the editor's mouse/keyboard gestures — they are otherwise undiscoverable. */
    private renderHelp() {
        const row = (keys: string, what: string) => html`
            <div class="help-row"><span class="help-keys">${keys}</span><span>${what}</span></div>`;
        return html`
            <div class="help-popover">
                <div class="help-head">
                    <span>Editing gestures</span>
                    <button class="close-btn" title="Close" @click="${() => this.showHelp = false}">✕</button>
                </div>
                ${row("Drag from palette", "add a step where you drop it")}
                ${row("Drop onto a node", "add the step connected as its successor")}
                ${row("Shift + drag", "draw a precondition line (node → node)")}
                ${row("Alt + drag", "draw a compensation line (from a task step)")}
                ${row("Shift + Alt + drag", "draw an on-timeout line (from a task step)")}
                ${row("Relations in palette", "pick one, click the source step, then the target · Esc cancels")}
                ${row("Click a line", "edit that link's precondition")}
                ${row("Delete", "remove the selected step or line")}
                ${row("Drag a node", "move it · drag the canvas to pan · wheel to zoom")}
                ${row("Double-click inline PROCESS", "edit its body in place of the graph · Esc goes back")}
                ${Array.isArray(this.breakpoints) ? row("Dot left of a node · F9", "toggle a breakpoint on the step (selected step for F9)") : nothing}
            </div>
        `;
    }

    private renderMeta() {
        const wf = this.wf;
        return html`
            <div class="meta-panel">
                <div class="meta-grid">
                    <label>Name</label>
                    <input class="inp" .value="${wf.name}"
                           @change="${(e: Event) => this.updateWf({name: (e.target as HTMLInputElement).value})}"/>
                    <label>Description</label>
                    <textarea class="inp" rows="2" .value="${wf.description ?? ""}"
                              @change="${(e: Event) => this.updateWf({description: (e.target as HTMLTextAreaElement).value})}"></textarea>
                    <label>Status</label>
                    <!-- One cell, or the two-column grid below it shifts by one and everything
                         after this row lands under the wrong heading. Three states, not two
                         independent flags: a workflow cannot be disabled and archived at once. -->
                    <div class="meta-choice">
                        ${([
                            ["ACTIVE", "Active", "Accepts new instances."],
                            ["DISABLED", "Disabled", "No new instances, cron included. The runtime cannot enable a workflow its definition disables."],
                            ["ARCHIVED", "Archived", "Retired: as disabled, and hidden from the listing."],
                        ] as const).map(([value, text, hint]) => html`
                            <label title="${hint}">
                                <input type="radio" name="declared-state" value="${value}"
                                       ?checked="${this.declaredState() === value}"
                                       @change="${() => this.setDeclaredState(value)}"/>
                                <span>${text}</span>
                            </label>`)}
                    </div>
                    <label title="How long a finished process is kept before the engine purges it, counted from its end: an ISO-8601 duration (P30D, PT12H) or 'forever'. Empty: the engine defaults decide.">Retention</label>
                    ${wf.retention !== undefined && typeof wf.retention !== "string" ? html`
                        <span class="inp" title="One retention per terminal status — edit it in the file.">${
                            Object.entries(wf.retention).map(([k, v]) => `${k} ${v}`).join(" · ")}</span>
                    ` : html`
                        <input class="inp" placeholder="engine default (e.g. P30D)" .value="${wf.retention ?? ""}"
                               @change="${(e: Event) => {
                                   const value = (e.target as HTMLInputElement).value.trim();
                                   if (value !== "") {
                                       this.updateWf({retention: value});
                                       return;
                                   }
                                   // Cleared: drop the key (an undefined value is not something a
                                   // YAML writer can put in a file).
                                   const {retention: _dropped, ...rest} = this.wf;
                                   this.wf = rest as WorkflowDefinition;
                                   this.emit();
                               }}"/>
                    `}
                    <label title="The definition's startPolicy: per-key debounce, throttle and singleton of REST/sync starts and of the triggers without one of their own. Edit it in the file.">Start policy</label>
                    <span class="inp" data-start-policy>${wf.startPolicy ? describeStartPolicy(wf.startPolicy) : "none"}</span>
                    <label title="Whether a start may reuse a business key a process of this workflow already holds.">Business key</label>
                    <select class="inp" data-business-key-policy
                            @change="${(e: Event) => {
                                const value = (e.target as HTMLSelectElement).value;
                                if (value !== "unique") {
                                    this.updateWf({businessKeyPolicy: value as WorkflowDefinition["businessKeyPolicy"]});
                                    return;
                                }
                                const {businessKeyPolicy: _dropped, ...rest} = this.wf;
                                this.wf = rest as WorkflowDefinition;
                                this.emit();
                            }}">
                        ${([["unique", "unique — one process per key"],
                            ["allowAfterFinished", "reuse once the run ended"],
                            ["allowAfterFailed", "reuse once the run failed"],
                            ["terminateRunning", "a new start replaces the running one"]] as const).map(([v, t]) => html`
                            <option value="${v}" ?selected="${(wf.businessKeyPolicy ?? "unique") === v}">${t}</option>`)}
                    </select>
                    <label>Limit concurrent</label>
                    <input type="checkbox" ?checked="${wf.limitConcurrentExecutions}"
                           @change="${(e: Event) => this.updateWf({limitConcurrentExecutions: (e.target as HTMLInputElement).checked})}"/>
                    ${wf.limitConcurrentExecutions ? html`
                        <label>Max concurrent</label>
                        <input class="inp" type="number" min="0"
                               .value="${String(wf.maxConcurrentExecutions ?? 0)}"
                               @change="${(e: Event) => this.updateWf({maxConcurrentExecutions: Number((e.target as HTMLInputElement).value)})}"/>
                        <label>Enqueue on limit</label>
                        <input type="checkbox" ?checked="${wf.enqueueOnLimit}"
                               @change="${(e: Event) => this.updateWf({enqueueOnLimit: (e.target as HTMLInputElement).checked})}"/>
                    ` : ""}
                </div>
            </div>
        `;
    }

    /**
     * All edges (sequence + compensation) drawn in one pass, so a later line can bridge (hop
     * over with a small arc) any earlier line it crosses — the classic wiring-diagram look, as
     * in modux. Compensation edges are drawn last so they hop over the sequence flow.
     */
    private renderEdges() {
        const edges = this.computeEdges();
        this.edgeCache = new Map(edges.map(e => [e.key, e.pts])); // token & guards reuse these routes
        let rects: Rect[] | null = null;
        const nodeRects = () => rects ??= this.viewSteps().flatMap(st => {
            const pos = this.positions[st.id];
            if (!pos) return [];
            const {w, h} = this.sizeOfStep(st);
            return [{x: pos.x, y: pos.y, w, h}];
        });
        const prior: [Pt, Pt][] = [];
        const out: unknown[] = [];
        const mon = this.hasStateOverlay();
        for (const e of edges) {
            const d = bridgedPath(e.pts, prior);
            // In a process (state) view, dim edges the process hasn't traversed (either end unvisited).
            const monDim = mon && !(this.isVisited(e.from) && this.isVisited(e.to)) ? "mon-dim" : "";
            const focusDim = this.focusPaint && !this.focusPaint.edges.has(e.key) ? "focus-dim" : "";
            const sel = this.isEdgeSelected(e) ? "sel" : "";
            if (e.loop) {
                // The back-edge: violet, dashed, with the loop's condition and bound on a chip. Not a
                // click target — the loop is edited on its step, not on a line.
                const src = this.viewStep(e.from);
                out.push(svg`<path class="loop-edge ${monDim} ${focusDim}" data-loop="${e.from}" data-edge="${e.key}"
                                   d="${d}" marker-end="url(#ec-arrow-loop)"/>`);
                if (src?.loopBack) out.push(this.renderLoopChip(polylinePointAt(e.pts, 0.5), describeLoopBack(src.loopBack), e.key));
                for (let i = 0; i < e.pts.length - 1; i++) prior.push([e.pts[i], e.pts[i + 1]]);
                continue;
            }
            out.push(e.comp
                ? svg`<path class="comp-edge ${monDim} ${focusDim} ${sel}" data-comp="${e.from}" data-edge="${e.key}"
                             d="${d}" marker-end="url(#ec-arrow-comp)"/>`
                : e.timeout
                ? svg`<path class="timeout-edge ${monDim} ${focusDim} ${sel}" data-timeout="${e.from}" data-edge="${e.key}"
                             d="${d}" marker-end="url(#ec-arrow-timeout)"/>`
                : svg`<path class="edge ${monDim} ${focusDim} ${sel}" data-edge="${e.key}"
                             d="${d}" marker-end="url(#ec-arrow)"/>`);
            // A clock chip with the timeout, mid-route, so the on-timeout branch reads at a glance.
            // Placed clear of the nodes: a short hop into the next layer would otherwise put the chip
            // over the card it leads to.
            if (e.timeout && !isGroupNodeId(e.from)) {
                const src = this.viewStep(e.from);
                const timeoutMs = src?.timeout ?? 0, deadline = !!src?.deadline;
                const at = clearPointOn(e.pts, timeoutChipSize(timeoutChipText(timeoutMs, deadline)), nodeRects());
                out.push(this.renderTimeoutChip(at, timeoutMs, e.key, deadline, monDim));
            }
            // A 1.6px line is not a click target. This invisible one rides on top of the painted
            // route and is the thing the pointer actually hits — drawn after, so it is never
            // buried by the edges that come later.
            if (!this.readOnly) {
                out.push(svg`<path class="edge-hit" data-hit="${e.key}" d="${d}"
                                   @click="${(ev: MouseEvent) => this.onEdgeClick(ev, e)}"/>`);
            }
            for (let i = 0; i < e.pts.length - 1; i++) prior.push([e.pts[i], e.pts[i + 1]]);
        }
        return out;
    }

    /**
     * The conditions on this step's incoming links, each painted on the link it belongs to — and
     * the step's own condition, if it has one, painted on the step.
     *
     * <p>They used to be the same thing drawn the same way: one chip, on the first incoming edge,
     * for an expression that actually gated the step however it was reached. On a step with two
     * inputs that is a lie about which route it applies to. A condition on a link now sits on that
     * link; a condition on the step sits above the step, where it cannot be read as belonging to
     * one of its routes.
     */
    /**
     * Every guard chip on the canvas, placed so they hide as little as possible.
     *
     * <p>One pass for all of them rather than one per step, because placing a chip well is a
     * question about the other chips and about every node — a chip that avoids its own edge's nodes
     * and lands on somebody else's has not avoided anything. The pass carries the rectangles taken
     * so far and hands each chip a spot clear of them.
     *
     * <p>The hovered chip is rendered last so that the expanded form, which is wider than anything
     * placement can guarantee room for, comes out on top: SVG has no z-index, only document order.
     */
    private renderGuards(steps: WorkflowStep[]) {
        const taken: Rect[] = [];
        for (const step of steps) {
            const pos = this.positions[step.id];
            if (!pos) continue;
            const {w, h} = this.sizeOfStep(step);
            taken.push({x: pos.x, y: pos.y, w, h});
            // An event or a gateway writes its name under it: a chip there hides the name of the very
            // step (a CHOICE, most often) its edge leaves from.
            if (isEventType(step.type) || isGatewayType(step.type)) {
                const chars = Math.min(step.name?.length ?? 0, NODE_LABEL_CHARS);
                const cw = Math.max(w, chars * 6.6);
                taken.push({x: pos.x + w / 2 - cw / 2, y: pos.y + h + 3, w: cw, h: 16});
            }
        }
        const chips: {key: string; chip: unknown}[] = [];
        for (const step of steps) {
            for (const chip of this.guardChipsOf(step, taken)) chips.push(chip);
        }
        // Hovered last. Anything else and the expansion opens underneath its neighbours.
        const hovered = this.guardHover;
        chips.sort((a, b) => (a.key === hovered ? 1 : 0) - (b.key === hovered ? 1 : 0));
        return chips.length ? svg`${chips.map(c => c.chip)}` : svg``;
    }

    private guardChipsOf(step: WorkflowStep, taken: Rect[]) {
        const to = this.positions[step.id];
        if (!to) return [];
        const chips: {key: string; chip: unknown}[] = [];

        // Only the links that are drawn: a chip on the undrawn compensation anchor would float
        // over the canvas attached to nothing.
        for (const link of flowLinksOf(step, this.compensationTargets(), timeoutRoutes(this.viewSteps()))) {
            const expr = link.expression?.trim();
            if (!expr) continue;
            const edgeKey = `${link.stepId}->${step.id}`;
            const route = this.edgeCache.get(edgeKey) ?? this.routeBetween(link.stepId, step.id, 0);
            if (!route) continue;
            const size = guardChipSize(expr);
            const at = clearPointOn(route, size, taken);
            taken.push({x: at.x - size.w / 2, y: at.y - size.h / 2, w: size.w, h: size.h});
            chips.push({
                key: edgeKey,
                chip: this.renderGuardChip(at, expr, step.id, edgeKey),
            });
        }

        const stepExpr = step.preconditionExpression?.trim();
        if (stepExpr) {
            const {w} = this.sizeOfStep(step);
            // Above the node, centred on it: this one is about the step, not about a way in.
            const size = guardChipSize(stepExpr);
            const at = clearOf({x: to.x + w / 2, y: to.y - 40}, size, taken,
                [{dx: 0, dy: 0}, {dx: 0, dy: -22}, {dx: 0, dy: -44}, {dx: 0, dy: -66}]);
            taken.push({x: at.x - size.w / 2, y: at.y - size.h / 2, w: size.w, h: size.h});
            chips.push({key: `step:${step.id}`, chip: this.renderGuardChip(at, stepExpr, step.id, "")});
        }
        return chips;
    }

    /**
     * A guard chip: short by default, whole on hover.
     *
     * <p>An expression is as long as its author needed it to be, and drawn in full it can be wider
     * than the nodes it sits between — which is how a chip ends up hiding the very step it is a
     * condition for. So the chip shows the first {@link GUARD_CHIP_CHARS} characters and expands to
     * the whole thing under the pointer, where covering something for as long as the pointer stays
     * is the reader's own doing rather than something the layout inflicted on them.
     *
     * <p>Both forms are rendered and CSS swaps them: their widths differ, and SVG text has no
     * ellipsis, so there is nothing to compute at hover time and no reflow when it happens.
     */
    private renderGuardChip(at: Pt, expr: string, stepId: string, edgeKey: string) {
        const key = edgeKey || `step:${stepId}`;
        const short = guardChipText(expr);
        const {w, h} = guardChipSize(expr);
        const full = expr.length > GUARD_CHIP_CHARS ? expr : "";
        const fullW = full ? Math.max(w, full.length * 6.3 + 22) : w;
        const focusDim = edgeKey && this.focusPaint && !this.focusPaint.edges.has(edgeKey)
            ? "focus-dim" : "";
        return svg`
            <g class="guard ${focusDim} ${full ? "guard-clipped" : ""}" data-guard="${stepId}" data-edge="${edgeKey}"
               transform="translate(${at.x}, ${at.y})"
               @mouseenter="${() => {
                   this.guardHover = key;
               }}"
               @mouseleave="${() => {
                   if (this.guardHover === key) this.guardHover = null;
               }}">
                <rect class="guard-halo" x="${-w / 2 - 4}" y="${-h / 2 - 4}" width="${w + 8}" height="${h + 8}" rx="12"/>
                <g class="guard-chip">
                    <rect x="${-w / 2}" y="${-h / 2}" width="${w}" height="${h}" rx="9.5"/>
                    <text x="0" y="3.6" text-anchor="middle">◇ ${short}</text>
                </g>
                ${full ? svg`
                    <g class="guard-chip guard-full">
                        <rect x="${-fullW / 2}" y="${-h / 2}" width="${fullW}" height="${h}" rx="9.5"/>
                        <text x="0" y="3.6" text-anchor="middle">◇ ${full}</text>
                    </g>` : nothing}
                <title>${expr}</title>
            </g>
        `;
    }

    /** The loop's condition and bound, on its back-edge (or above a repeating step). */
    private renderLoopChip(at: Pt, label: string, edgeKey: string) {
        const text = label.length > LOOP_CHIP_CHARS ? label.slice(0, LOOP_CHIP_CHARS - 1) + "…" : label;
        const w = Math.max(34, text.length * 6.1 + 20);
        const h = 19;
        const focusDim = this.focusPaint && !this.focusPaint.edges.has(edgeKey) ? "focus-dim" : "";
        return svg`
            <g class="loop-chip ${focusDim}" data-loop-chip="${edgeKey}"
               transform="translate(${at.x}, ${at.y})">
                <title>${label}</title>
                <rect x="${-w / 2}" y="${-h / 2}" width="${w}" height="${h}" rx="9.5"/>
                <text x="0" y="3.6" text-anchor="middle">${text}</text>
            </g>
        `;
    }

    /**
     * A "⏱ timeout 30s" chip on the on-timeout edge: says the route is taken when the source runs
     * out of time, and how long it has — or "deadline" for one bounded by a moment, not a duration.
     */
    private renderTimeoutChip(at: Pt, timeoutMs: number, edgeKey: string, deadline = false, monDim = "") {
        const text = timeoutChipText(timeoutMs, deadline);
        const {w, h} = timeoutChipSize(text);
        const focusDim = this.focusPaint && !this.focusPaint.edges.has(edgeKey) ? "focus-dim" : "";
        return svg`
            <g class="timeout-chip ${focusDim} ${monDim}" data-edge="${edgeKey}"
               transform="translate(${at.x}, ${at.y})">
                <rect x="${-w / 2}" y="${-h / 2}" width="${w}" height="${h}" rx="9.5"/>
                <text x="0" y="3.6" text-anchor="middle">${text}</text>
            </g>
        `;
    }

    /** A small violet chip under a task card: what a forEach runs over, or what a repeat waits for. */
    private renderMiBadge(label: string, w: number, h: number, kind: string) {
        const text = label.length > LOOP_CHIP_CHARS ? label.slice(0, LOOP_CHIP_CHARS - 1) + "…" : label;
        // The leading glyph (∥ ⇣ ↻) on its own, at a size where its strokes read as what they are: at
        // 10px bold, "∥" collapsed into a short bar that read as a clipped "I".
        const glyph = /^[∥⇣↻↺]\s/.test(text) ? text.slice(0, 1) : "";
        const rest = glyph ? text.slice(2) : text;
        // Sized for 10px bold with room to spare: 6px a character undercounted wide letters and the
        // text spilled over the pill's ends.
        const cw = Math.max(30, Math.ceil(rest.length * 6.6 + (glyph ? 14 : 0) + 18));
        // A forEach's card is drawn as a stack peeking 8px below it: the chip goes under the stack,
        // not across its edges.
        const y = kind === "mi-foreach" ? h + 12 : h + 4;
        return svg`
            <g class="mi-badge ${kind}" transform="translate(${w / 2 - cw / 2}, ${y})">
                <title>${label}</title>
                <rect width="${cw}" height="18" rx="9"/>
                <text x="${cw / 2}" y="9" dominant-baseline="central" text-anchor="middle">${glyph
                    ? svg`<tspan class="mi-glyph">${glyph}</tspan> ${rest}` : rest}</text>
            </g>`;
    }

    private renderNode(step: WorkflowStep) {
        const pos = this.positions[step.id] ?? {x: PAD, y: PAD};
        const st = styleOf(step.type);
        const {w, h} = this.sizeOfStep(step);
        const sel = this.selectedId === step.id ? "sel" : "";
        const label = step.name.length > NODE_LABEL_CHARS ? step.name.slice(0, NODE_LABEL_CHARS - 1) + "…" : step.name;

        // A radar-ping ring that flashes when a flow token arrives (driven by the rAF loop).
        const pulse = svg`<circle class="flow-pulse" data-pulse="${step.id}"
                                  cx="${w / 2}" cy="${h / 2}" r="${Math.max(w, h) / 2}" opacity="0"/>`;

        let shape = svg``;
        if (isEventType(step.type)) {
            // BPMN event: circle (START thin green, END thick red), name below.
            const kind = step.type === "END" ? "ev-end" : "ev-start";
            // An END that rolls the process back (compensate: true) carries BPMN's compensation
            // marker: two triangles pointing back, "rewind".
            const cx = w / 2, cy = h / 2;
            const rewind = step.type === "END" && step.compensate === true
                ? svg`<path class="ev-compensate" data-compensate-marker="${step.id}"
                            d="M${cx},${cy - 6} L${cx - 8},${cy} L${cx},${cy + 6} Z M${cx + 8},${cy - 6} L${cx},${cy} L${cx + 8},${cy + 6} Z"
                            fill="${st.stroke}" style="--ec-tint: ${st.stroke}"/>`
                : svg``;
            shape = svg`
                <circle class="node-shape ${kind}" cx="${w / 2}" cy="${h / 2}" r="${w / 2 - 3}"
                        fill="${st.fill}" stroke="${st.stroke}" style="--ec-tint: ${st.stroke}"/>
                ${rewind}
                <text class="node-caption" x="${w / 2}" y="${h + 15}" text-anchor="middle">${label}</text>`;
        } else if (isGatewayType(step.type)) {
            // BPMN gateway diamond. Parallel (FORK / AND-JOIN) shows "+", exclusive (XOR-JOIN and
            // CHOICE, the exclusive split) "×".
            const cx = w / 2, cy = h / 2;
            const pts = `${cx},2 ${w - 2},${cy} ${cx},${h - 2} 2,${cy}`;
            const exclusive = (step.type === "JOIN" && step.joinType === "XOR") || step.type === "CHOICE";
            const glyph = exclusive
                ? svg`<path class="gw-plus" d="M${cx - 8},${cy - 8} L${cx + 8},${cy + 8} M${cx + 8},${cy - 8} L${cx - 8},${cy + 8}" stroke="${st.stroke}" style="--ec-tint: ${st.stroke}"/>`
                : svg`<path class="gw-plus" d="M${cx - 9},${cy} H${cx + 9} M${cx},${cy - 9} V${cy + 9}" stroke="${st.stroke}" style="--ec-tint: ${st.stroke}"/>`;
            shape = svg`
                <polygon class="node-shape gateway" points="${pts}" fill="${st.fill}" stroke="${st.stroke}" style="--ec-tint: ${st.stroke}"/>
                ${glyph}
                <text class="node-caption" x="${w / 2}" y="${h + 15}" text-anchor="middle">${label}</text>`;
        } else if (this.expandedView(step)) {
            const view = this.expandedView(step)!;
            shape = view.kind === "cards" ? this.renderExpandedShape(step, view, w, h, st)
                : this.renderLanesShape(step, view, w, h, st);
        } else {
            // BPMN task: rounded card with a corner glyph, an uppercase caption, title + id.
            const title = this.cardTitle(step, w, this.implementationsOf(step) != null);
            const badge = badgeOf(step);
            const badgeText = badge.length > NODE_BADGE_CHARS ? badge.slice(0, NODE_BADGE_CHARS - 1) + "…" : badge;
            // forEach: two cards peeking out behind this one — BPMN's multi-instance, read at a glance.
            const stack = step.forEach ? svg`
                <rect class="node-stack" x="8" y="8" width="${w}" height="${h}" rx="10" stroke="${st.stroke}" opacity=".45"/>
                <rect class="node-stack" x="4" y="4" width="${w}" height="${h}" rx="10" stroke="${st.stroke}" opacity=".7"/>` : nothing;
            shape = svg`
                <text class="node-badge" x="2" y="-7">${badgeText}</text>
                ${stack}
                <rect class="node-shape ${step.type === "CONTINUE_AS_NEW" ? "node-continue" : ""}" width="${w}" height="${h}" rx="10"
                      fill="${st.fill}" stroke="${st.stroke}" stroke-width="${step.type === "CONTINUE_AS_NEW" ? 2.6 : 1.4}"
                      stroke-dasharray="${st.dashed ? "6 4" : "0"}" style="--ec-tint: ${st.stroke}"/>
                <g class="node-symbol" transform="translate(${w - 23}, 9)"
                   fill="none" stroke="${st.stroke}" stroke-width="1.1" style="--ec-tint: ${st.stroke}"
                   stroke-linejoin="round">${SYMBOLS[st.symbol] ?? svg``}</g>
                <text class="node-title" x="${TITLE_X}" y="${h / 2 - 2}">${title}</text>
                <text class="node-id" x="14" y="${h / 2 + 14}">${step.id}</text>
                ${step.forEach ? this.renderMiBadge(describeForEach(step.forEach), w, h, "mi-foreach") : nothing}
                ${step.repeat ? this.renderMiBadge(describeRepeat(step.repeat), w, h, "mi-repeat") : nothing}
                ${step.type === "CONTINUE_AS_NEW" ? this.renderMiBadge("↻ " + describeContinueAsNew(step.continueAsNew), w, h, "mi-continue") : nothing}
                ${step.priority !== undefined && step.priority !== null ? svg`
                    <g class="priority-chip" transform="translate(${w - 34}, ${h - 9})">
                        <title>Priority ${step.priority} (0–100, higher first; default 50)</title>
                        <rect width="28" height="14" rx="7"/>
                        <text x="14" y="10.5" text-anchor="middle">P${step.priority}</text>
                    </g>` : nothing}`;
        }

        // Read-only monitoring overlay: state tint / active highlight + a live process-count badge.
        const ov = this.overlayData[step.id];
        const heatOn = this.heatmapOn && this.hasHeatData();
        const heatPct = heatOn ? this.heatIntensity(step.id) : 0;
        // A step that ran as a compensation is coloured for what it did, not for how it ended:
        // 'ov-undone' comes after the state class so amber wins over the state's own colour.
        const undone = this.ranAsCompensation(step.id) ? "ov-undone" : "";
        // A step a DYNAMIC step added at runtime — not one the definition declared. Marked with a
        // dashed accent border (the class) and a small ⚡ corner badge (below), so an operator can
        // tell what the running process grew from what its author wrote.
        const injected = ov?.injected ? "ov-injected" : "";
        const ovCls = ov ? `${ov.active ? "ov-active" : ""} ${ov.state ? "ov-" + ov.state.toLowerCase() : ""} ${undone} ${injected}` : "";
        // With the heatmap on the badge narrows to the tasks inside the chosen last-N-days window.
        const count = heatOn ? this.heatValue(step.id) : (ov?.count ?? 0);
        const badge = count > 0 ? svg`
            <g class="ov-count" transform="translate(${w - 5}, 5)">
                <circle r="10"/>
                <text text-anchor="middle" dy="3.6">${count > 99 ? "99+" : count}</text>
            </g>` : nothing;

        // Processes stopped here: RUNNING, nothing left to run, this the last step they finished.
        // Its own badge, below the live one and in its own colour, because the two mean opposite
        // things — one is work in progress, the other is work that has quietly ended. A stall was
        // previously on no node at all, since the overlay is built from live step executions and a
        // stopped process has none.
        const stopped = ov?.stopped ?? 0;
        const stoppedBadge = stopped > 0 ? svg`
            <g class="ov-stopped" transform="translate(${w - 5}, 29)">
                <circle r="10"/>
                <text text-anchor="middle" dy="3.6">${stopped > 99 ? "99+" : stopped}</text>
                <title>${stopped} process${stopped === 1 ? "" : "es"} stopped here: running, with no step left to run. Usually a branch below this one that no guard matched.</title>
            </g>` : nothing;

        // A big check on executed (COMPLETED) steps, bottom-right corner — reads clearly. On a
        // compensation it turns into an undo arrow: a green tick there would say the work stands.
        const done = ov?.state === "COMPLETED" ? svg`
            <g class="ov-done" transform="translate(${w - 6}, ${h - 6})">
                <circle r="12"/>
                ${undone
                    ? svg`<path class="ov-undo" d="M -5.5 -1 A 5.5 5.5 0 1 1 -3.2 4.2 M -5.5 -4.5 L -5.5 -1 L -2 -1"/>`
                    : svg`<path class="ov-check" d="M -6 0.5 L -1.5 5 L 6 -4.5"/>`}
            </g>` : nothing;

        // A cross on failed (ERROR) steps, in the same corner as the check — so a failure gets its
        // own badge that reads as clearly as a success, not just the node's red border.
        const failed = ov?.state === "ERROR" ? svg`
            <g class="ov-fail" transform="translate(${w - 6}, ${h - 6})">
                <circle r="12"/>
                <path class="ov-cross" d="M -4.2 -4.2 L 4.2 4.2 M 4.2 -4.2 L -4.2 4.2"/>
            </g>` : nothing;

        // A grey no-entry badge on cancelled steps, same corner — so a cancelled step reads as
        // deliberately stopped, distinct from a success (check) or a failure (cross).
        const cancelled = ov?.state === "CANCELLED" ? svg`
            <g class="ov-cancel" transform="translate(${w - 6}, ${h - 6})">
                <circle r="12"/>
                <path class="ov-bar" d="M -4.6 0 L 4.6 0"/>
            </g>` : nothing;

        // A step that ran on an earlier pass of a loop and whose later pass was cancelled: it keeps
        // the tick of the run that happened, and a small grey bar beside it says the next one did not.
        const cancelledPass = ov?.cancelledPass && ov.state === "COMPLETED" ? svg`
            <g class="ov-cancel ov-cancel-pass" transform="translate(${w - 30}, ${h - 4})">
                <title>Run ${ov.cancelledPass} was cancelled</title>
                <circle r="8"/>
                <path class="ov-bar" d="M -3.4 0 L 3.4 0"/>
            </g>` : nothing;

        // An amber clock on timed-out steps: a timeout is not a plain error — the step ran out of
        // time rather than failing outright — so it gets its own badge and colour in that corner.
        const timedOut = ov?.state === "TIMEOUT" ? svg`
            <g class="ov-timedout" transform="translate(${w - 6}, ${h - 6})">
                <circle r="12"/>
                <circle class="ov-clock-face" r="6.5"/>
                <path class="ov-clock-hands" d="M 0 0 L 0 -4 M 0 0 L 3 1.5"/>
            </g>` : nothing;

        // The step's place in the order this process ran, bottom-left — the one corner the other
        // badges leave alone.
        //
        // The tick says a step ran; this says when, which is the question a finished process
        // usually raises. The shape alone cannot answer it: branches drawn side by side ran in some
        // order, and a step drawn between two others may have run before both. A step that never
        // started has no number, so an unnumbered node reads as one that has not had its turn.
        const order = ov?.order ? svg`
            <g class="ov-order" transform="translate(6, ${h - 6})">
                <circle r="10"/>
                <text text-anchor="middle" dy="3.4">${ov.order}</text>
            </g>` : nothing;

        // A forEach in a process view: "3/5" iterations completed (red when one failed); a looped step:
        // "×3", the times it ran. Top edge, centred — clear of every corner badge.
        const it = ov?.iterations;
        const iterLabel = it ? `${it.completed}/${it.total}` : (ov?.runs && ov.runs > 1 ? `×${ov.runs}` : "");
        // Right-aligned rather than centred, clear of the count badge in the corner: centred, it sat on
        // the caption above the card ("INLINE · 3 STEPS") and hid half of it.
        const iterHalf = (iterLabel.length * 6.8 + 16) / 2;
        const iterationsBadge = iterLabel ? svg`
            <g class="ov-iterations" transform="translate(${Math.max(w / 2, w - 18 - iterHalf)}, -2)">
                <title>${it ? `${it.completed} of ${it.total} iterations completed, ${it.active} in flight, ${it.failed} failed`
                    : `Ran ${ov!.runs} times`}</title>
                <rect x="${-(iterLabel.length * 3.4 + 8)}" y="-8" width="${iterLabel.length * 6.8 + 16}" height="16" rx="8"
                      style="${it && it.failed > 0 ? "fill:#dc2626" : ""}"/>
                <text text-anchor="middle" dy="3.6">${iterLabel}</text>
            </g>` : nothing;

        // A runtime-injected step wears a ⚡ badge in its top-left corner (clear of the count badge
        // top-right and the done/fail badge bottom-right).
        const injectedBadge = ov?.injected ? svg`
            <g class="ov-injected-badge" transform="translate(6, 6)">
                <circle r="9"/>
                <path class="ov-spark" d="M 1 -5 L -3 1 H 0 L -1 5 L 4 -1 H 1 Z"/>
            </g>` : nothing;

        // A START that domain events fire wears an amber ⚡ in its top-right corner; hovering it
        // lists the event types (the hover card says it too).
        const startTriggers = step.type === "START" ? (this.wf.triggers ?? []) : [];
        const triggerBadge = startTriggers.length ? svg`
            <g class="trigger-badge" transform="translate(${w - 5}, 5)">
                <title>Started by ${startTriggers.map(describeTrigger).join(", ")}</title>
                <circle r="8"/>
                <path class="trigger-spark" d="M 1 -5 L -3 1 H 0 L -1 5 L 4 -1 H 1 Z"/>
            </g>` : nothing;

        const linkCls = `${(this.linkHoverId === step.id || this.paletteHoverNode === step.id) ? "link-target" : ""} ${this.linkingFrom === step.id ? "link-source" : ""}`
            + (this.paletteLink && !this.linkingFrom && !this.readOnly
                ? (canStartLink(this.paletteLink, step.type) ? " link-allowed" : " link-denied") : "");
        // An expanded forEach is never dimmed: it was opened to be read, and its iterations carry
        // their own states (the container may still read PENDING while they run).
        const debugStopped = !!this.debugStoppedStepId && this.debugStoppedStepId === step.id;
        const monDim = this.hasStateOverlay() && !this.isVisited(step.id) && !this.expandedView(step) && !debugStopped ? "mon-dim" : "";
        // Node breakpoints (only when a host sets `breakpoints`): a gutter dot left of the card's top-left
        // corner, as an IDE's gutter sits left of a line. Its own press and click, so it never drags or selects.
        const bpOn = Array.isArray(this.breakpoints);
        const hasBp = bpOn && this.breakpoints!.includes(step.id);
        const bpGutter = bpOn ? svg`
            <g class="bp-gutter ${hasBp ? "bp-on" : ""}" data-breakpoint="${step.id}" transform="translate(-11, 11)"
               @mousedown="${(e: MouseEvent) => { e.stopPropagation(); e.preventDefault(); }}"
               @click="${(e: MouseEvent) => { e.stopPropagation(); this.toggleBreakpoint(step.id); }}"
               @dblclick="${(e: MouseEvent) => e.stopPropagation()}">
                <title>${hasBp ? `Remove the breakpoint on '${step.id}'` : `Stop before '${step.id}' runs (breakpoint)`} · F9</title>
                <circle class="bp-hit" r="9"/>
                <circle class="bp-dot" r="5.5"/>
            </g>` : nothing;
        const debugPointer = debugStopped ? svg`
            <g class="debug-pointer" transform="translate(-11, 11)" pointer-events="none">
                <path d="M -7 -5 L 1 -5 L 7 0 L 1 5 L -7 5 Z"/>
            </g>` : nothing;
        // The code behind an ACTION (only when a host sets `implementations`): a `</>` badge left of the type glyph,
        // solid when there is code, muted when there is none. Its own press and click, like the breakpoint dot.
        const impls = this.implementationsOf(step);
        const implW = this.sizeOfStep(step).w;
        const implBadge = impls ? svg`
            <g class="impl-badge ${impls.length ? "impl-found" : "impl-none"}" data-implementation="${step.id}"
               transform="translate(${implW - 46}, 8)"
               @mousedown="${(e: MouseEvent) => { e.stopPropagation(); e.preventDefault(); }}"
               @click="${(e: MouseEvent) => { e.stopPropagation(); this.goToImplementation(step.id, true); }}"
               @dblclick="${(e: MouseEvent) => e.stopPropagation()}">
                <title>${impls.length === 1 ? `Go to ${impls[0].label} (${impls[0].kind}) · double-click the node`
                    : impls.length > 1 ? `${impls.length} implementations: list them in the properties panel`
                    : `No code found for '${step.task || step.id}': create an implementation…`}</title>
                <rect width="19" height="13" rx="3.5"/>
                <text x="9.5" y="9.6" text-anchor="middle">&lt;/&gt;</text>
            </g>` : nothing;
        const focusDim = this.focusPaint && !this.focusPaint.nodes.has(step.id) ? "focus-dim" : "";
        return svg`
            <g class="node ${sel} ${ovCls} ${linkCls} ${monDim} ${focusDim} ${heatOn ? "heat-on" : ""} ${debugStopped ? "debug-stopped" : ""} ${hasBp ? "has-breakpoint" : ""}"
               style="${heatOn ? `--heat:${heatPct}` : ""}" data-node="${step.id}" transform="translate(${pos.x},${pos.y})"
               @mousedown="${(e: MouseEvent) => this.onNodeMouseDown(e, step.id)}"
               @click="${(e: MouseEvent) => this.onNodeClick(e, step.id)}"
               @dblclick="${(e: MouseEvent) => this.onNodeDblClick(e, step.id)}"
               @mouseenter="${() => this.onNodeHover(step.id)}"
               @mouseleave="${() => this.onNodeHover(null)}">
                ${pulse}
                <g class="node-inner" data-inner="${step.id}">${shape}</g>
                ${badge}${stoppedBadge}
                ${order}
                ${done}
                ${failed}
                ${cancelled}
                ${cancelledPass}
                ${timedOut}
                ${injectedBadge}
                ${triggerBadge}
                ${iterationsBadge}
                ${bpGutter}
                ${debugPointer}
                ${implBadge}
            </g>
        `;
    }

    /**
     * The pointer entered (id) or left (null) a node. Every view tracks it now: a monitoring view
     * shows its diagnostic card, any other view the name card ({@link renderNameTip}) — a step's
     * name is cut to fit its card, so the hover is where the whole of it can be read.
     */
    private onNodeHover(id: string | null) {
        if (id !== null) {
            this.cancelHoverHide();
            this.hoverId = id;
        } else {
            // Do not drop the card the instant the node is left: the pointer may be on its way onto
            // the card itself (to scroll the variables). Give it a moment; the card cancels this.
            this.scheduleHoverHide();
        }
    }

    /** Keep the hover card open — called when the pointer is over the node or the card itself. */
    private cancelHoverHide() {
        if (this.hoverHideTimer !== undefined) {
            clearTimeout(this.hoverHideTimer);
            this.hoverHideTimer = undefined;
        }
    }

    /** Close the hover card shortly, unless {@link cancelHoverHide} intervenes first. */
    private scheduleHoverHide() {
        this.cancelHoverHide();
        this.hoverHideTimer = setTimeout(() => {
            this.hoverId = null;
            this.hoverHideTimer = undefined;
        }, 140);
    }

    /**
     * The diagnostic hover card for a monitored step: the consolidated "why it is here", the last
     * error, and the detail (retries, awaited message/key, deadlines, worker, variables) an operator
     * needs to answer it without opening the code. Positioned in screen space so it stays legible at
     * any zoom, and hoverable in its own right so a long variable list can be scrolled and read —
     * moving onto it keeps it open (see {@link cancelHoverHide}).
     */
    private renderOverlayTooltip() {
        const id = this.hoverId ?? this.pinnedId;
        if (!id) return nothing;
        // Not while a gesture is under way: a card trailing a dragged node, or sitting over the
        // node a line is being drawn to, is in the way of the very thing the pointer is doing. A
        // press that has not moved is not a pan yet — it is the click that pins the card.
        if (this.draggingId || this.linkingFrom || (this.panning && this.panMoved) || this.palettePlacing) return nothing;
        const ov = this.overlayData[id];
        const step = this.wf.steps.find(s => s.id === id);
        const pos = this.positions[id];
        if (!pos || !step) return nothing;
        // Monitoring view with something to say about this step -> the diagnostic card. A step the
        // run has not reached has no overlay entry, and it still gets its name card.
        if (!ov || !this.hasStateOverlay()) return this.renderNameTip(step, pos);
        const {h} = step ? this.sizeOfStep(step) : sizeOf("ACTION");
        const left = this.panX + pos.x * this.zoomK;
        const top = this.panY + (pos.y + h) * this.zoomK + 8;
        const fmt = (s?: string) => s ? s.replace("T", " ").slice(0, 16) : "";
        const chip = ov.state
            ? html`<span class="tip-chip tip-${ov.state.toLowerCase()}">${ov.state}</span>` : nothing;
        // Says what the amber means, so the colour does not have to be learned from the docs.
        const undoneChip = this.ranAsCompensation(id)
            ? html`<span class="tip-chip tip-undone">COMPENSATION</span>` : nothing;
        const cancelledPassChip = ov.cancelledPass
            ? html`<span class="tip-chip tip-cancelled">RUN ${ov.cancelledPass} CANCELLED</span>` : nothing;
        const row = (k: string, v?: string | null) => v == null || v === ""
            ? nothing : html`<div class="tip-row"><span class="tip-k">${k}</span><span class="tip-v">${v}</span></div>`;
        const attempt = ov.attempt != null
            ? (ov.maxRetries ? `${ov.attempt}/${ov.maxRetries}` : `${ov.attempt}`) : null;
        return html`
            <div class="ov-tip" style="left:${left}px; top:${top}px;"
                 @mouseenter="${() => this.cancelHoverHide()}"
                 @mouseleave="${() => this.scheduleHoverHide()}">
                <div class="tip-head"><span class="tip-name">${step.name || id}</span>${chip}${undoneChip}${cancelledPassChip}</div>
                <div class="tip-sub">${id} · ${step.type}</div>
                ${ov.reason ? html`<div class="tip-reason">${ov.reason}</div>` : nothing}
                ${ov.error ? html`<div class="tip-errmsg">${ov.error}</div>` : nothing}
                ${row("Form", ov.form)}
                ${row("Assignee", ov.assignee)}
                ${row("Offered to", ov.candidates)}
                ${row("Attempt", attempt)}
                ${row("Awaiting", ov.awaitingMessage)}
                ${row("Key", ov.correlationKey)}
                ${row("Due", fmt(ov.deadlineAt))}
                ${row("Started", fmt(ov.startedAt))}
                ${row("Worker", ov.worker)}
                ${ov.variables && ov.variables.length ? html`
                    <div class="tip-vars">
                        ${ov.variables.map(v => html`
                            <div class="tip-row"><span class="tip-k">${v.name}</span><span class="tip-v">${v.value}</span></div>`)}
                    </div>` : nothing}
            </div>`;
    }

    /**
     * The hover card outside a monitoring view: the step's whole name, which the node itself cuts
     * at {@link NODE_LABEL_CHARS} characters, its id and type, and the caption above the card when
     * that was cut too.
     *
     * <p>A drawn card rather than an SVG {@code <title>}: a native tooltip takes a second to come
     * up, ignores the theme, and inside JCEF is drawn by the OS wherever it pleases. This one uses
     * the same tokens as the rest of the component, so it is light or dark with it, and it takes
     * no pointer events — it can never be the thing a click, a drag or a hover lands on.
     */
    private renderNameTip(step: WorkflowStep, pos: NodePos) {
        const {w, h} = this.sizeOfStep(step);
        const round = isEventType(step.type) || isGatewayType(step.type);
        // Centred on the node, but kept inside the canvas: the card is at most 320px wide.
        const centre = this.panX + (pos.x + w / 2) * this.zoomK;
        const left = this.viewW > 340 ? Math.max(168, Math.min(this.viewW - 168, centre)) : centre;
        // Above the node, clear of the caption a task card carries over its top edge — or below
        // it, clear of the caption an event or gateway carries under it, when there is no room
        // above (a node along the top of the canvas).
        const above = this.panY + (pos.y - (round ? 0 : 16)) * this.zoomK - 6;
        const below = above < 72;
        const top = below ? this.panY + (pos.y + h + (round ? 20 : 0)) * this.zoomK + 6 : above;
        const badge = round ? "" : badgeOf(step);
        return html`
            <div class="name-tip ${below ? "below" : ""}" role="tooltip" style="left:${left}px; top:${top}px;">
                <div class="tip-name">${step.name || step.id}</div>
                <div class="tip-sub">${step.id} · ${step.type}</div>
                ${badge.length > NODE_BADGE_CHARS ? html`<div class="tip-badge">${badge}</div>` : nothing}
                ${step.type === "START" && this.wf.triggers?.length ? html`<div class="tip-badge">⚡ Started by
                    ${this.wf.triggers.map(describeTrigger).join(", ")}</div>` : nothing}
                ${step.type === "START" && this.wf.startPolicy ? html`<div class="tip-badge">⛭ Start policy:
                    ${describeStartPolicy(this.wf.startPolicy)}</div>` : nothing}
                ${step.type === "CONTINUE_AS_NEW" ? html`<div class="tip-badge">↻ Ends this run and continues as a new one:
                    ${describeContinueAsNew(step.continueAsNew)}</div>` : nothing}
                ${step.priority !== undefined && step.priority !== null ? html`<div class="tip-badge">Priority ${step.priority}</div>` : nothing}
            </div>`;
    }

    /** A deliberate agent selection/reset removes legacy per-workflow capability overrides. */
    private useAgentCatalogueConfiguration(step: WorkflowStep, ref = step.agent?.ref ?? "") {
        const agent: NonNullable<WorkflowStep["agent"]> = {...(step.agent ?? {outputVariable: "assessment"}), ref};
        delete agent.mcp;
        delete agent.rag;
        delete agent.peers;
        this.updateStep(step.id, {agent});
    }

    /**
     * ACTION, USER_TASK, RULE, PROCESS: the step's `input` (name → template: what it receives, and only that)
     * and `output` (name → expression over what it returned: what reaches the process, and only that). Empty
     * tables mean the step gets every process variable and writes everything it returns, as always.
     */
    private renderIoMapping(step: WorkflowStep, ro: boolean, field: (label: string, body: unknown) => unknown) {
        const listId = "ec-io-vars-" + step.id;
        const table = (name: "input" | "output", keyHint: string, valueHint: string) => {
            const map = (step[name] ?? {}) as Record<string, unknown>;
            const write = (next: Record<string, unknown> | undefined) => this.updateStep(step.id, {[name]: next} as Partial<WorkflowStep>);
            const value = (text: string) => name === "input" ? parseMappingValue(text) : text;
            return html`<div class="map-table" data-io="${name}">
                ${Object.entries(map).map(([key, current]) => {
                    let inputEl: HTMLInputElement | null = null;
                    const problem = name === "output" ? outputExpressionProblem(current) : "";
                    const setValue = (text: string) => {
                        const next = withSetEntry(map, key, key, "");
                        write({...(next ?? {}), [key]: value(text)});
                    };
                    return html`<div class="map-row" data-io-row="${name}:${key}">
                        <input class="inp map-key" ?readonly="${ro}" .value="${key}" list="${name === "output" ? listId : nothing}"
                               @change="${ro ? nothing : (e: Event) => write(withSetEntry(map, key, (e.target as HTMLInputElement).value, displayValue(current)))}"/>
                        <span class="map-arrow">${name === "output" ? "←" : "="}</span>
                        <input class="inp" ?readonly="${ro}" .value="${displayValue(current)}" placeholder="${valueHint}"
                               ${ref(el => { inputEl = el as HTMLInputElement; })}
                               @change="${ro ? nothing : (e: Event) => setValue((e.target as HTMLInputElement).value)}"/>
                        ${name === "input" ? this.variablePicker(ro, () => inputEl, setValue) : nothing}
                        ${!ro ? html`<button type="button" class="map-del" title="Remove"
                            @click="${() => write(withSetEntry(map, key, "", ""))}">✕</button>` : nothing}
                        ${problem ? html`<small class="field-problem">${key}: ${problem}</small>` : nothing}
                    </div>`;
                })}
                ${!ro ? html`<div class="map-row"><input class="inp map-key" placeholder="${keyHint}" data-io-new="${name}"
                        list="${name === "output" ? listId : nothing}"
                        @change="${(e: Event) => {
                            const input = e.target as HTMLInputElement;
                            const key = input.value.trim();
                            input.value = "";
                            if (key) write(withSetEntry(map, null, key, name === "input" ? "${" + key + "}" : key));
                        }}"/></div>` : nothing}
                ${ro && !Object.keys(map).length ? html`<small class="map-help">None.</small>` : nothing}
            </div>`;
        };
        const receives = step.type === "PROCESS" ? "the child process" : step.type === "USER_TASK" ? "the form"
            : step.type === "RULE" ? "the rule" : "the worker";
        return html`
            ${this.variablesDatalist(listId)}
            ${field("Input", html`${table("input", "new input", "${booking.total}")}
                <small class="map-help">${step.input ? "Only these reach " + receives + "." : "Empty: " + receives + " gets every process variable."}
                    A value that is just \${…} keeps its type.</small>`)}
            ${field("Output → process variables", html`${table("output", "new variable", "result.id")}
                <small class="map-help">${step.output ? "Only these are written, each ← an expression over what the step returned (result)."
                    : "Empty: everything the step returns is written" + (step.type === "PROCESS" ? " (its output variables)." : ".")}</small>
                ${step.output && step.outputVariables?.length ? html`<small class="field-problem">Output and output variables are two
                    ways to say the same thing: keep one.</small>` : nothing}`)}`;
    }

    /** A field's datalist of the variables a value can be built from (see knownVariables). */
    private variablesDatalist(id: string) {
        return html`<datalist id="${id}">${knownVariables(this.wf as never).map(v => html`<option value="${v}"></option>`)}</datalist>`;
    }

    /** "＋ variable": inserts `${name}` into the value at the caret of `input`, then hands the new text on. */
    private variablePicker(ro: boolean, current: () => HTMLInputElement | null, onText: (text: string) => void) {
        if (ro) return nothing;
        const vars = knownVariables(this.wf as never);
        return html`<select class="var-pick" title="Insert a process variable"
                @change="${(e: Event) => {
                    const select = e.target as HTMLSelectElement;
                    const name = select.value;
                    select.value = "";
                    if (!name) return;
                    const input = current();
                    const text = input?.value ?? "";
                    onText(insertVariable(text, name, input?.selectionStart ?? null));
                }}">
            <option value="" selected>＋ var</option>
            ${vars.map(v => html`<option value="${v}">${v}</option>`)}
            <optgroup label="Context">${CONTEXT_NAMES.map(v => html`<option value="${v}">${v}</option>`)}</optgroup>
        </select>`;
    }

    /**
     * HTTP_CALL: a connector operation's mapping — which operation, the credential, each declared input (a
     * template over the process variables) and where each output goes. A step without an operation is a plain
     * HTTP call: it is shown as it is, and choosing an operation turns it into a connector step.
     */
    private renderHttpMapping(step: WorkflowStep, ro: boolean, field: (label: string, body: unknown) => unknown) {
        const http = step.http ?? {};
        const found = findOperation(this.connectorCatalogue, http.operation);
        const connectors = latestConnectors(this.connectorCatalogue);
        const plain = (http.method || "GET") + " " + (http.connection ? http.connection + (http.path || "") : (http.url || ""));
        const setHttp = (patch: Record<string, unknown>) => {
            const next: Record<string, unknown> = {...http, ...patch};
            for (const [k, v] of Object.entries(next)) if (v === undefined) delete next[k];
            this.updateStep(step.id, {http: next as WorkflowStep["http"]});
        };
        const chooseOperation = (ref: string) => {
            if (!ref) return;
            if (ref === PLAIN_HTTP) {
                // Back to a plain call: the operation's inputs and its output mapping (output name, not JEXL) go.
                setHttp({operation: undefined, operationTitle: undefined, input: undefined, output: undefined});
                return;
            }
            const chosen = findOperation(this.connectorCatalogue, ref);
            const keep: Record<string, unknown> = {};
            for (const [k, v] of Object.entries(http.input ?? {})) if (chosen && k in chosen.operation.input) keep[k] = v;
            // The request is the operation's from now on: what the old one (or a plain call) said about it goes.
            setHttp({operation: ref, operationTitle: undefined, url: undefined, method: undefined, path: undefined,
                connection: undefined, headers: undefined, query: undefined, body: undefined, bodyTemplate: undefined,
                errorWhen: undefined, errors: undefined, successStatus: undefined,
                input: Object.keys(keep).length ? keep : undefined, output: undefined});
        };
        const credential = typeof http.auth === "object" && http.auth !== null
            ? String((http.auth as Record<string, unknown>).credential ?? "") : "";
        const inputs = inputRows(found?.operation ?? null, http.input);
        const missing = missingRequired(found?.operation ?? null, http.input);
        const outputs = outputRows(found?.operation ?? null, http.output);
        const listId = "ec-vars-" + step.id;
        const selectedRef = found ? found.connector.id + "/" + found.operation.name : (http.operation ?? "");
        return html`
            ${connectors.length || http.operation ? field("Connector operation", html`
                ${connectors.length && !ro ? html`<select class="inp" data-operation-select="${step.id}"
                        @change="${(e: Event) => chooseOperation((e.target as HTMLSelectElement).value)}">
                    <option value="${PLAIN_HTTP}" ?selected="${!http.operation}">Plain HTTP call (no connector)</option>
                    ${http.operation && !found ? html`<option value="" selected disabled>${http.operation}</option>` : nothing}
                    ${connectors.map(c => html`<optgroup label="${c.title ?? c.id}">
                        ${c.operations.map(op => html`<option value="${c.id}/${op.name}"
                            ?selected="${selectedRef === c.id + "/" + op.name}">${op.title ?? op.name} — ${c.id}/${op.name}</option>`)}
                    </optgroup>`)}
                </select>` : html`<input class="inp" readonly title="Edit the http block in the YAML"
                        .value="${http.operation ? (http.operationTitle ? http.operationTitle + " — " : "") + http.operation : plain}"/>`}
                ${http.operation && !found && this.connectorCatalogue.length
                    ? html`<small class="field-problem">${http.operation} is not in the connector catalogue.</small>` : nothing}
                ${!ro && this.connectorCatalogueError
                    ? html`<small role="status">${this.connectorCatalogueError}</small>
                        <button type="button" @click="${() => this.loadConnectorCatalogue()}">Reload connectors</button>` : nothing}
                ${found?.operation.description ? html`<small class="map-help">${found.operation.description}</small>` : nothing}`) : nothing}
            ${!http.operation ? this.renderPlainHttpFields(step, ro, field) : nothing}
            ${http.operation ? html`
                ${field("Credential", html`<input class="inp" ?readonly="${ro}" data-credential="${step.id}"
                    placeholder="${found?.connector.authTypes?.length ? "a stored " + found.connector.authTypes.join(" / ") + " credential" : "stored credential name"}"
                    .value="${credential}"
                    @change="${ro ? nothing : (e: Event) => {
                        const name = (e.target as HTMLInputElement).value.trim();
                        const auth = typeof http.auth === "object" && http.auth !== null ? {...(http.auth as Record<string, unknown>)} : {};
                        if (name) auth.credential = name; else delete auth.credential;
                        setHttp({auth: Object.keys(auth).length ? auth : undefined});
                    }}"/>`)}
                <div class="field">
                    <label class="field-label">Inputs</label>
                    ${this.variablesDatalist(listId)}
                    <div class="map-table">
                        ${inputs.length ? inputs.map(row => {
                            let inputEl: HTMLInputElement | null = null;
                            const write = (text: string) => setHttp({input: withInput(http.input, row.name, text, row.field.type)});
                            return html`<div class="map-row ${row.declared ? "" : "unknown"}" data-input-row="${row.name}">
                                <span class="map-name" title="${row.field.description ?? (row.declared ? "" : "Not an input of this operation")}">
                                    ${row.name}${row.field.required ? html`<span class="req">*</span>` : nothing}
                                    ${row.field.type ? html`<span class="map-type">${row.field.type}</span>` : nothing}
                                </span>
                                <input class="inp map-value" ?readonly="${ro}" data-input="${row.name}"
                                       placeholder="${row.field.default !== undefined ? "default: " + JSON.stringify(row.field.default) : row.field.description ?? ""}"
                                       .value="${row.value}"
                                       ${ref(el => { inputEl = el as HTMLInputElement; })}
                                       @change="${ro ? nothing : (e: Event) => write((e.target as HTMLInputElement).value)}"/>
                                ${this.variablePicker(ro, () => inputEl, write)}
                                ${!row.declared && !ro ? html`<button type="button" class="map-del" title="Remove"
                                    @click="${() => write("")}">✕</button>` : nothing}
                            </div>`;
                        }) : html`<small class="map-help">${found ? "This operation takes no inputs." : "Inputs appear once the connector catalogue is loaded."}</small>`}
                    </div>
                    ${missing.length ? html`<small class="field-problem">Required: ${missing.join(", ")}</small>` : nothing}
                </div>
                ${outputs.length ? html`<div class="field">
                    <label class="field-label">Outputs → process variables</label>
                    <div class="map-table">
                        ${outputs.map(row => html`<div class="map-row" data-output-row="${row.name}">
                            <span class="map-name" title="${row.field.description ?? ""}">${row.name}
                                ${row.field.type ? html`<span class="map-type">${row.field.type}</span>` : nothing}</span>
                            <span class="map-arrow">→</span>
                            <input class="inp" ?readonly="${ro}" list="${listId}" data-output="${row.name}"
                                   placeholder="${row.name}" .value="${row.variable}"
                                   @change="${ro ? nothing : (e: Event) => setHttp({output: withOutput(http.output, row.name, (e.target as HTMLInputElement).value, row.field.from)})}"/>
                        </div>`)}
                    </div>
                    <small class="map-help">Empty: written under the output's own name.</small>
                </div>` : nothing}` : nothing}`;
    }

    /**
     * HTTP_CALL without a connector operation: the request itself — method, a connection and path or a URL,
     * query and headers, the body, where the response goes, which statuses complete it and when one fails.
     * Every value is a template over the process variables; the output's are JEXL over {status, headers, body}.
     */
    private renderPlainHttpFields(step: WorkflowStep, ro: boolean, field: (label: string, body: unknown) => unknown) {
        const http = step.http ?? {};
        const listId = "ec-vars-" + step.id;
        const problems = this.httpFieldProblems[step.id] ?? {};
        const setProblem = (name: string, message: string) => {
            const next = {...(this.httpFieldProblems[step.id] ?? {})};
            if (message) next[name] = message; else delete next[name];
            this.httpFieldProblems = {...this.httpFieldProblems, [step.id]: next};
        };
        const setHttp = (patch: Record<string, unknown>) => {
            const next: Record<string, unknown> = {...http, ...patch};
            for (const [k, v] of Object.entries(next)) if (v === undefined || v === "") delete next[k];
            this.updateStep(step.id, {http: next as WorkflowStep["http"]});
        };
        const text = (name: string, value: unknown, placeholder: string, title = "") => {
            let inputEl: HTMLInputElement | null = null;
            const write = (typed: string) => setHttp({[name]: typed.trim() === "" ? undefined : typed});
            return html`<div class="map-row"><input class="inp" ?readonly="${ro}" data-http="${name}" placeholder="${placeholder}"
                    title="${title}" .value="${typeof value === "string" ? value : ""}"
                    ${ref(el => { inputEl = el as HTMLInputElement; })}
                    @change="${ro ? nothing : (e: Event) => write((e.target as HTMLInputElement).value)}"/>
                ${this.variablePicker(ro, () => inputEl, write)}</div>`;
        };
        const table = (name: "query" | "headers" | "output", keyHint: string, valueHint: string) => {
            const map = (http[name] ?? {}) as Record<string, unknown>;
            const write = (next: Record<string, unknown> | undefined) => setHttp({[name]: next});
            return html`<div class="map-table">
                ${Object.entries(map).map(([key, value]) => html`<div class="map-row" data-http-row="${name}:${key}">
                    <input class="inp map-key" ?readonly="${ro}" .value="${key}" list="${name === "output" ? listId : nothing}"
                           @change="${ro ? nothing : (e: Event) => write(withSetEntry(map, key, (e.target as HTMLInputElement).value, String(value ?? "")))}"/>
                    <span class="map-arrow">${name === "output" ? "←" : "="}</span>
                    <input class="inp" ?readonly="${ro}" .value="${String(value ?? "")}" placeholder="${valueHint}"
                           @change="${ro ? nothing : (e: Event) => write(withSetEntry(map, key, key, (e.target as HTMLInputElement).value))}"/>
                    ${!ro ? html`<button type="button" class="map-del" title="Remove"
                        @click="${() => write(withSetEntry(map, key, "", ""))}">✕</button>` : nothing}
                </div>`)}
                ${!ro ? html`<div class="map-row"><input class="inp map-key" placeholder="${keyHint}" data-http-new="${name}"
                        list="${name === "output" ? listId : nothing}"
                        @change="${(e: Event) => {
                            const input = e.target as HTMLInputElement;
                            const key = input.value.trim();
                            input.value = "";
                            if (key) write(withSetEntry(map, null, key, ""));
                        }}"/></div>` : nothing}
                ${ro && !Object.keys(map).length ? html`<small class="map-help">None.</small>` : nothing}
            </div>`;
        };
        const method = (http.method || "GET").toUpperCase();
        const credential = typeof http.auth === "object" && http.auth !== null
            ? String((http.auth as Record<string, unknown>).credential ?? "") : "";
        const inlineAuth = typeof http.auth === "string"
            || (typeof http.auth === "object" && http.auth !== null && Object.keys(http.auth as object).some(k => k !== "credential"));
        return html`
            ${this.variablesDatalist(listId)}
            ${field("Method", html`<select class="inp" ?disabled="${ro}" data-http="method"
                    @change="${ro ? nothing : (e: Event) => {
                        const value = (e.target as HTMLSelectElement).value;
                        setHttp({method: value === "GET" ? undefined : value});
                    }}">
                ${HTTP_METHODS.map(m => html`<option value="${m}" ?selected="${m === method}">${m}</option>`)}
            </select>`)}
            ${http.connection || http.path || !http.url ? html`
                ${field("Connection", html`${text("connection", http.connection, "a configured connection (workflow.http.connections.<name>)",
                    "Base URL, credentials and timeouts live in configuration")}`)}
                ${field("Path", text("path", http.path, "/bookings/${bookingId}"))}` : nothing}
            ${http.url || !http.connection && !http.path ? field("URL", html`${text("url", http.url,
                    "https://api.example.com/items/${id}", "An absolute URL, instead of a connection (workflow.http.allowed-hosts)")}
                ${!http.url && !http.connection && !http.path ? html`<small class="map-help">A connection and a path, or a URL.</small>` : nothing}
                ${http.url && http.connection ? html`<small class="field-problem">Give a connection or a URL, not both.</small>` : nothing}`) : nothing}
            ${field("Query", table("query", "new parameter", "template"))}
            ${field("Headers", table("headers", "new header", "template — never secrets"))}
            ${method !== "GET" && method !== "HEAD" || http.body !== undefined || http.bodyTemplate !== undefined
                ? field("Body", html`<textarea class="inp" rows="5" ?readonly="${ro}" data-http="body" spellcheck="false"
                        placeholder='{"guest": "\${guestName}"} — JSON, sent as JSON; or text, sent as is'
                        .value="${httpBodyText(http)}"
                        @change="${ro ? nothing : (e: Event) => {
                            const parsed = parseHttpBody((e.target as HTMLTextAreaElement).value);
                            if ("error" in parsed) { setProblem("body", parsed.error); return; }
                            setProblem("body", "");
                            setHttp(parsed);
                        }}"></textarea>
                    ${problems.body ? html`<small class="field-problem">${problems.body}</small>` : nothing}`) : nothing}
            ${field("Output → process variables", html`${table("output", "new variable", "body.id")}
                <small class="map-help">Each variable ← a JEXL over {status, headers, body}.</small>`)}
            ${field("Success statuses", html`<input class="inp" ?readonly="${ro}" data-http="successStatus" placeholder="any 2xx"
                    .value="${(http.successStatus as number[] | undefined)?.join(", ") ?? ""}"
                    @change="${ro ? nothing : (e: Event) => {
                        const parsed = parseStatuses((e.target as HTMLInputElement).value);
                        if ("error" in parsed) { setProblem("successStatus", parsed.error); return; }
                        setProblem("successStatus", "");
                        setHttp({successStatus: parsed.statuses});
                    }}"/>
                ${problems.successStatus ? html`<small class="field-problem">${problems.successStatus}</small>` : nothing}`)}
            ${field("Error when", html`<input class="inp" ?readonly="${ro}" data-http="errorWhen" placeholder="body.ok == false"
                    .value="${typeof http.errorWhen === "string" ? http.errorWhen : ""}"
                    @change="${ro ? nothing : (e: Event) => setHttp({errorWhen: (e.target as HTMLInputElement).value.trim() || undefined})}"/>`)}
            ${inlineAuth ? field("Auth", html`<input class="inp" readonly title="Edit the auth block in the YAML"
                    .value="${typeof http.auth === "string" ? http.auth : JSON.stringify(http.auth)}"/>`)
                : field("Credential", html`<input class="inp" ?readonly="${ro}" data-http="credential" placeholder="stored credential name (optional)"
                    .value="${credential}"
                    @change="${ro ? nothing : (e: Event) => {
                        const name = (e.target as HTMLInputElement).value.trim();
                        setHttp({auth: name ? {credential: name} : undefined});
                    }}"/>`)}`;
    }

    /** TRANSFORM: each variable it writes and the template that computes it, and the variables it removes. */
    private renderTransformMapping(step: WorkflowStep, ro: boolean, field: (label: string, body: unknown) => unknown) {
        const entries = Object.entries(step.set ?? {});
        const listId = "ec-vars-" + step.id;
        const setSet = (next: Record<string, unknown> | undefined) => this.updateStep(step.id, {set: next});
        return html`
            <div class="field">
                <label class="field-label">Set</label>
                ${this.variablesDatalist(listId)}
                <div class="map-table">
                    ${entries.map(([name, value]) => {
                        let inputEl: HTMLInputElement | null = null;
                        const write = (text: string) => setSet(withSetEntry(step.set, name, name, text));
                        return html`<div class="map-row" data-set-row="${name}">
                            <input class="inp map-key" ?readonly="${ro}" list="${listId}" .value="${name}" data-set-name="${name}"
                                   @change="${ro ? nothing : (e: Event) => setSet(withSetEntry(step.set, name,
                                       (e.target as HTMLInputElement).value, typeof value === "string" ? value : JSON.stringify(value)))}"/>
                            <span class="map-arrow">=</span>
                            <input class="inp map-value" ?readonly="${ro || typeof value !== "string"}" data-set-value="${name}"
                                   title="${typeof value === "string" ? "A template over the process variables" : "A structured value: edit it in the YAML"}"
                                   .value="${typeof value === "string" ? value : JSON.stringify(value)}"
                                   ${ref(el => { inputEl = el as HTMLInputElement; })}
                                   @change="${ro ? nothing : (e: Event) => write((e.target as HTMLInputElement).value)}"/>
                            ${typeof value === "string" ? this.variablePicker(ro, () => inputEl, write) : nothing}
                            ${!ro ? html`<button type="button" class="map-del" title="Remove"
                                @click="${() => setSet(withSetEntry(step.set, name, "", ""))}">✕</button>` : nothing}
                        </div>`;
                    })}
                    ${!ro ? html`<div class="map-row">
                        <input class="inp map-key" list="${listId}" placeholder="new variable" data-set-new
                               @change="${(e: Event) => {
                                   const input = e.target as HTMLInputElement;
                                   const name = input.value.trim();
                                   input.value = "";
                                   if (name) setSet(withSetEntry(step.set, null, name, ""));
                               }}"/>
                    </div>` : nothing}
                </div>
            </div>
            ${field("Unset", html`<input class="inp" ?readonly="${ro}" placeholder="raw, tmp" .value="${(step.unset ?? []).join(", ")}"
                @change="${ro ? nothing : (e: Event) => {
                    const names = (e.target as HTMLInputElement).value.split(",").map(n => n.trim()).filter(Boolean);
                    this.updateStep(step.id, {unset: names.length ? names : undefined});
                }}"/>`)}`;
    }

    /**
     * Timeout and Retries, on the step types they apply to ({@link TIME_BOUND_STEP_TYPES}); on another type only
     * when the step already carries one, with a note that it has no effect there.
     */
    private renderTimeoutAndRetries(step: WorkflowStep, ro: boolean, field: (label: string, body: unknown) => unknown) {
        if (!showsTimeoutAndRetries(step)) return nothing;
        return html`
            ${field("Timeout (ms)", html`
                <input class="inp" type="number" min="0" ?readonly="${ro}"
                       .value="${String(step.timeout ?? 0)}"
                       @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {timeout: Number((e.target as HTMLInputElement).value)})}"/>`)}
            ${field("Retries", html`
                <input class="inp" type="number" min="0" ?readonly="${ro || step.type === "AGENT"}"
                       title="${step.type === "AGENT" ? "Agent failures are final. Restart the process explicitly for a new invocation." : ""}"
                       .value="${String(step.retries ?? 0)}"
                       @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {retries: Number((e.target as HTMLInputElement).value)})}"/>`)}
            ${!TIME_BOUND_STEP_TYPES.has(step.type) ? html`<div class="field-problem" data-no-effect="${step.id}">Timeout and retries have no effect on a ${step.type} step.</div>` : nothing}
        `;
    }

    /** The ACTION's Implementation field: what the host found, Go to each, Create implementation… (see the class comment). */
    private renderImplementationField(step: WorkflowStep, field: (label: string, body: unknown) => unknown) {
        const list = this.implementationsOf(step);
        if (!list) return nothing;
        return field("Implementation", html`
            <div class="impl-list" data-implementations="${step.id}">
                ${list.length ? list.map(entry => html`
                    <div class="impl-row ${entry.weak ? "impl-weak" : ""}"
                         title="${entry.weak ? "A weaker match: the id appears as a string literal" : entry.kind}">
                        <span class="impl-label">${entry.label}</span>
                        <span class="impl-kind">${entry.kind}</span>
                        <button class="impl-go" title="Open ${entry.label}"
                                @click="${() => this.openImplementation(step.id, entry.ref)}">Go to</button>
                    </div>`)
                    : html`<div class="impl-none-found">None found for '${step.task || step.id}'</div>`}
                <button class="impl-create" title="Write a handler for this step (and register it)"
                        @click="${() => this.createImplementation(step.id)}">Create implementation…</button>
            </div>`);
    }

    /** Nothing selected: the next panel in a narrow pane starts folded again. */
    protected override willUpdate(changed: Map<PropertyKey, unknown>) {
        super.willUpdate(changed);
        if (!this.selectedId && !this.selectedEdge) this.overlayPropertiesOpen = false;
    }

    /** Where the properties panel goes in the workspace as last measured (docked beside the canvas, or over it). */
    private propertiesPlace() {
        return propertiesPlacement(this.workspaceWidth, paletteWidthFor(this.workspaceWidth), this.propertiesWidth);
    }

    /**
     * In a pane too narrow to dock the panel, folded: a tab on the workspace's right edge that unfolds it — the canvas
     * keeps its whole width. Null when the panel is to be drawn (docked, or the overlay unfolded).
     */
    private propertiesFolded(title: string) {
        if (this.propertiesPlace().mode !== "overlay" || this.overlayPropertiesOpen) return null;
        return html`<button class="prop-tab" title="Show the ${title.toLowerCase()} (over the canvas)"
                @click="${() => this.overlayPropertiesOpen = true}">‹ ${title}</button>`;
    }

    /** The overlay's fold button (folds it back to its tab, the step stays selected); docked panels have none. */
    private renderPropertiesFold() {
        if (this.propertiesPlace().mode !== "overlay") return nothing;
        return html`<button class="fold-btn" title="Fold the panel away (the canvas gets its whole width back)"
                @click="${() => this.overlayPropertiesOpen = false}">›</button>`;
    }

    /**
     * The handle on the properties panel's left edge: drag it to make the panel wider or narrower (kept within
     * {@link clampPropertiesWidth}, remembered in localStorage), double-click it to go back to the default.
     */
    private renderPropertiesResizer() {
        const workspaceWidth = () => (this.renderRoot?.querySelector?.(".workspace") as HTMLElement | null)?.clientWidth;
        const set = (width: number, remember: boolean) => {
            this.propertiesWidth = clampPropertiesWidth(width, workspaceWidth());
            if (remember) {
                try { window.localStorage.setItem(PROPERTIES_WIDTH_KEY, String(this.propertiesWidth)); } catch { /* not remembered */ }
            }
        };
        return html`<div class="prop-resizer" role="separator" aria-orientation="vertical"
                aria-label="Resize the properties panel" title="Drag to resize · double-click for the default width"
                @dblclick="${() => set(PROPERTIES_DEFAULT_WIDTH, true)}"
                @pointerdown="${(e: PointerEvent) => {
                    if (e.button !== 0) return;
                    e.preventDefault();
                    const handle = e.currentTarget as HTMLElement;
                    const startX = e.clientX;
                    const startWidth = this.propertiesWidth;
                    handle.setPointerCapture?.(e.pointerId);
                    handle.classList.add("dragging");
                    const move = (m: PointerEvent) => set(startWidth + (startX - m.clientX), false);
                    const up = (u: PointerEvent) => {
                        handle.removeEventListener("pointermove", move);
                        handle.removeEventListener("pointerup", up);
                        handle.removeEventListener("pointercancel", up);
                        handle.classList.remove("dragging");
                        set(startWidth + (startX - u.clientX), true);
                    };
                    handle.addEventListener("pointermove", move);
                    handle.addEventListener("pointerup", up);
                    handle.addEventListener("pointercancel", up);
                }}"></div>`;
    }

    private renderPanel() {
        const step = this.wf.steps.find(s => s.id === this.selectedId);
        if (!step) return "";
        const ro = this.readOnly;
        const catalogueAgent = this.agentCatalogue.find(agent => agent.id === step.agent?.ref);
        const hasAgentCapabilityOverrides = (["mcp", "rag", "peers"] as const)
            .some(capability => step.agent?.[capability] != null);

        const field = (label: string, body: unknown) => html`
            <div class="field">
                <label class="field-label">${label}</label>
                ${body}
            </div>
        `;

        return html`
            ${this.propertiesFolded("Step properties") ?? html`<div class="properties ${this.propertiesPlace().mode}" style="width: ${this.propertiesPlace().width}px">
                ${this.renderPropertiesResizer()}
                <div class="prop-header">
                    <span>Step Properties</span>
                    ${this.renderPropertiesFold()}
                    ${!ro ? html`<button class="del-btn" title="Delete step"
                            @click="${() => this.deleteStep(step.id)}">🗑</button>` : nothing}
                    <button class="close-btn" title="Close properties"
                            @click="${() => this.selectedId = null}">✕</button>
                </div>
                <div class="prop-body">
                    ${field("ID", html`<input class="inp" readonly .value="${step.id}"/>`)}
                    ${field("Name", html`<input class="inp" ?readonly="${ro}" .value="${step.name}"
                        @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {name: (e.target as HTMLInputElement).value})}"/>`)}
                    ${field("Type", html`
                        <!-- The type is fixed at creation: drop a palette item to choose it, and
                             change it afterwards only by editing the YAML. A live re-type would leave
                             type-specific fields (topic, formId, guards…) dangling or silently dropped. -->
                        <input class="inp" readonly .value="${step.type}"
                               title="Set when the step is created; edit the YAML to change it"/>`)}
                    ${field("Description", html`<textarea class="inp" rows="2" ?readonly="${ro}"
                        .value="${step.description ?? ""}"
                        @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {description: (e.target as HTMLTextAreaElement).value})}"></textarea>`)}
                    ${step.type === "JOIN" ? field("Join type", html`
                        <select class="inp" ?disabled="${ro}"
                                @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {joinType: (e.target as HTMLSelectElement).value as "AND" | "XOR"})}">
                            <option value="AND" ?selected="${(step.joinType ?? "AND") === "AND"}">AND — wait for all</option>
                            <option value="XOR" ?selected="${step.joinType === "XOR"}">XOR — any one</option>
                        </select>`) : nothing}
                    ${step.type === "JOIN" && (step.joinType === "XOR" || step.compensateLosers) ? field("Compensate losers", html`
                        <input type="checkbox" ?disabled="${ro}" data-compensate-losers="${step.id}"
                               title="Once the join goes on with the first branch, cancel the others and compensate what they had completed (a cleanup beside the flow, not a rollback)"
                               ?checked="${step.compensateLosers === true}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {compensateLosers: (e.target as HTMLInputElement).checked || undefined})}"/>`) : nothing}
                    ${branchCleanupProblem(step) ? html`<div class="field-problem bc-problem">${branchCleanupProblem(step)}</div>` : nothing}
                    ${step.type === "END" ? field("Compensate abandoned", html`
                        <input type="checkbox" ?disabled="${ro}" data-compensate-abandoned="${step.id}"
                               title="Reaching this END also compensates what the branches it cuts short had completed (a cleanup: the process still completes)"
                               ?checked="${step.compensateAbandoned === true}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {compensateAbandoned: (e.target as HTMLInputElement).checked || undefined})}"/>`) : nothing}
                    ${step.type === "END" ? field("Compensate (roll back)", html`
                        <input type="checkbox" ?disabled="${ro}" data-compensate="${step.id}"
                               title="Reaching this END rolls the process back on purpose: what is in flight is cancelled and every completed compensable step is compensated, newest first. The process ends COMPENSATED. For a business decision to undo — the guest cancelled"
                               ?checked="${step.compensate === true}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {compensate: (e.target as HTMLInputElement).checked || undefined})}"/>`) : nothing}
                    <!-- Conditions live on connections, not on the step: draw a line to add an
                         incoming link, select a line to set its precondition (the Connection panel),
                         press Delete to remove it. The legacy step-level condition is not edited
                         here — only through the YAML. -->

                    ${this.renderTimeoutAndRetries(step, ro, field)}
                    <!-- Compensation is wired on the graph, not here: alt+drag from a compensable
                         step (ACTION / PROCESS / WAIT_FOR_MESSAGE / DYNAMIC) to the step that undoes
                         it; select the dashed line and press Delete to remove it. -->
                    ${step.type === "ACTION" ? field("Task contract", html`
                        <input class="inp" placeholder="reserve-room@2" ?readonly="${ro}"
                               title="The task contract this step runs: <id> or <id>@<version>; a bare id is pinned on import"
                               .value="${step.task ?? ""}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {task: (e.target as HTMLInputElement).value.trim() || undefined})}"/>`) : nothing}
                    ${this.renderImplementationField(step, field)}
                    ${WORKER_STEP_TYPES.has(step.type) ? field("Topic", html`
                        <input class="inp" ?readonly="${ro}"
                               placeholder="${step.type === "HTTP_CALL" ? "http-calls (default)" : step.type === "LLM_CALL" ? "llm-calls (default)" : step.type === "PUBLISH_EVENT" ? "event-publications (default)" : step.task ? "the contract's topic" : "downstream (default)"}"
                               title="The worker destination this step's task is dispatched to"
                               .value="${step.topic ?? ""}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {topic: (e.target as HTMLInputElement).value.trim() || undefined})}"/>`) : nothing}
                    ${step.type === "USER_TASK" ? field("Form ID", html`
                        <input class="inp" ?readonly="${ro}" .value="${step.formId ?? ""}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {formId: (e.target as HTMLInputElement).value || undefined})}"/>`) : ""}
                    ${step.type === "USER_TASK" ? this.renderAssignmentFields(step, ro, field) : nothing}
                    ${step.type === "RULE" ? field("Rule ID", html`
                        <input class="inp" ?readonly="${ro}" .value="${step.ruleId ?? ""}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {ruleId: (e.target as HTMLInputElement).value || undefined})}"/>`) : ""}
                    ${step.type === "WAIT_FOR_MESSAGE" || step.type === "SEND_MESSAGE" ? html`
                        ${field("Message name", html`
                            <input class="inp" ?readonly="${ro}" .value="${step.messageName ?? ""}"
                                   @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {messageName: (e.target as HTMLInputElement).value || undefined})}"/>`)}
                        ${field("Correlation expression", html`
                            <input class="inp" placeholder="businessKey" ?readonly="${ro}"
                                   title="${step.type === "WAIT_FOR_MESSAGE"
                                       ? "JEXL giving the key an incoming message must carry"
                                       : "JEXL giving the key stamped on the outgoing message"}"
                                   .value="${step.correlationExpression ?? ""}"
                                   @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {correlationExpression: (e.target as HTMLInputElement).value.trim() || undefined})}"/>`)}
                    ` : nothing}
                    ${step.type === "WAIT_FOR_MESSAGE" && step.onEvent ? field("Event source", html`
                        <input class="inp" readonly title="Edit the onEvent block in the YAML"
                               .value="${describeEventWait(step.onEvent)}"/>`) : ""}
                    ${step.type === "SEND_MESSAGE" ? field("Message variables", html`
                        <input class="inp" placeholder="bookingId, status" ?readonly="${ro}"
                               title="The process variables the message carries; none are sent implicitly"
                               .value="${(step.messageVariables ?? []).join(", ")}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {messageVariables: parseNameList((e.target as HTMLInputElement).value)})}"/>`) : nothing}
                    ${step.type === "PROCESS" ? html`
                        ${field("Child workflow", html`
                            <select class="inp proc-kind" ?disabled="${ro}"
                                    @change="${ro ? nothing : (e: Event) => this.setProcessKind(step, (e.target as HTMLSelectElement).value as "named" | "inline")}">
                                <option value="named" ?selected="${!hasInlineBody(step)}">a definition, by id</option>
                                <option value="inline" ?selected="${hasInlineBody(step)}">written in line (steps)</option>
                            </select>`)}
                        ${hasInlineBody(step) ? field("Inline body", html`
                            <div class="pair">
                                <input class="inp" readonly .value="${step.steps!.length + " steps"}"/>
                                <button class="nbtn edit-body" title="Edit the body (double-click the node does the same; Esc comes back)"
                                        @click="${() => this.enterBody(step.id)}">${ro ? "Open ▸" : "Edit ▸"}</button>
                            </div>`) : field("Child workflow ID", html`
                            <input class="inp" ?readonly="${ro}" .value="${step.childWorkflowDefinitionId ?? ""}"
                                   @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {childWorkflowDefinitionId: (e.target as HTMLInputElement).value || undefined})}"/>`)}
                        ${field("Output variables", html`
                            <input class="inp" placeholder="total, invoiceId" ?readonly="${ro}"
                                   title="The child's variables copied back into this process when it completes"
                                   .value="${(step.outputVariables ?? []).join(", ")}"
                                   @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {outputVariables: parseNameList((e.target as HTMLInputElement).value)})}"/>`)}
                    ` : nothing}
                    ${step.type === "LOCK" || step.type === "UNLOCK" ? html`
                        ${field("Lock name", html`
                            <input class="inp" placeholder="booking" ?readonly="${ro}"
                                   title="The lock domain; with the key it names the lock"
                                   .value="${step.lockName ?? ""}"
                                   @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {lockName: (e.target as HTMLInputElement).value.trim() || undefined})}"/>`)}
                        ${field("Lock key", html`
                            <input class="inp" placeholder="bookingId" ?readonly="${ro}"
                                   title="JEXL over the process variables giving the key locked (required)"
                                   .value="${step.lockKey ?? ""}"
                                   @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {lockKey: (e.target as HTMLInputElement).value.trim() || undefined})}"/>`)}
                    ` : nothing}
                    ${step.type === "HTTP_CALL" ? this.renderHttpMapping(step, ro, field) : ""}
                    ${MAPPED_STEP_TYPES.includes(step.type) ? this.renderIoMapping(step, ro, field) : ""}
                    ${step.type === "TRANSFORM" ? this.renderTransformMapping(step, ro, field) : ""}
                    ${step.type === "AGENT" ? html`
                        ${field("Published agent", html`<select class="inp" ?disabled="${ro || !this.agentCatalogue.length}"
                            @change="${ro ? nothing : (e: Event) => {
                                const ref = (e.target as HTMLSelectElement).value;
                                if (ref !== step.agent?.ref) this.useAgentCatalogueConfiguration(step, ref);
                            }}">
                            <option value="" disabled ?selected="${!step.agent?.ref}">Select a published agent</option>
                            ${step.agent?.ref && !catalogueAgent ? html`<option value="${step.agent.ref}" selected>${step.agent.ref} (catalogue metadata unavailable)</option>` : nothing}
                            ${this.agentCatalogue.map(a => html`<option value="${a.id}" ?selected="${a.id === step.agent?.ref}">${a.name || a.id} — ${a.id}</option>`)}
                            </select>
                            ${!ro && this.agentCatalogueError ? html`<small role="status">${this.agentCatalogueError}. Catalogue validation runs on import.</small>
                                <button type="button" @click="${() => this.loadAgentCatalogue()}">Reload catalogue</button>` : nothing}`)}
                        ${field("Task prompt", html`<textarea class="inp" rows="4" ?readonly="${ro}"
                            .value="${step.agent?.taskPrompt ?? ""}" @change="${ro ? nothing : (e: Event) => this.updateStep(step.id,
                                {agent: {...(step.agent ?? {ref: "", outputVariable: "assessment"}), taskPrompt: (e.target as HTMLTextAreaElement).value}})}"></textarea>`)}
                        ${field("Input (JSON template)", html`<textarea class="inp" rows="5" ?readonly="${ro}"
                            .value="${JSON.stringify(step.agent?.input ?? {}, null, 2)}" @change="${ro ? nothing : (e: Event) => {
                                const target = e.target as HTMLTextAreaElement;
                                try { const input = JSON.parse(target.value); target.setCustomValidity(""); this.updateStep(step.id,
                                    {agent: {...(step.agent ?? {ref: "", outputVariable: "assessment"}), input}}); }
                                catch { target.setCustomValidity("Enter valid JSON"); target.reportValidity(); }
                            }}"></textarea>`)}
                        ${(["mcp", "rag", "peers"] as const).map(capability => field(capability === "peers" ? "Peers" : capability.toUpperCase(), html`
                            <textarea class="inp" rows="2" readonly
                                title="Configured in the agent catalogue"
                                .value="${!step.agent?.ref ? "Select a published agent"
                                    : catalogueAgent?.[capability] == null ? "Catalogue metadata unavailable"
                                    : JSON.stringify(catalogueAgent[capability], null, 2)}"></textarea>
                            <small>Configured in the agent catalogue.</small>`))}
                        ${hasAgentCapabilityOverrides ? html`<div class="field">
                            <small role="status">This workflow contains legacy capability overrides that still restrict execution. Use the catalogue configuration or select another agent to remove them.</small>
                            <pre>${JSON.stringify(Object.fromEntries((["mcp", "rag", "peers"] as const)
                                .filter(capability => step.agent?.[capability] != null)
                                .map(capability => [capability, step.agent?.[capability]])), null, 2)}</pre>
                            ${!ro ? html`<button type="button"
                                @click="${() => this.useAgentCatalogueConfiguration(step)}">Use catalogue configuration</button>` : nothing}
                        </div>` : nothing}
                        ${field("Output variable", html`<input class="inp" ?readonly="${ro}" .value="${step.agent?.outputVariable ?? ""}"
                            @change="${ro ? nothing : (e: Event) => this.updateStep(step.id,
                                {agent: {...(step.agent ?? {ref: ""}), outputVariable: (e.target as HTMLInputElement).value}})}"/>`)}
                    ` : nothing}
                    ${step.type === "LLM_CALL" ? field("LLM", html`
                        <input class="inp" readonly title="Edit the llm block in the YAML"
                               .value="${(step.llm?.connection || "") + (step.llm?.model ? " · " + step.llm.model : "")
                                   + (step.llm?.responseSchema ? " → JSON" : "")}"/>`) : ""}
                    ${step.type === "TIMER" ? html`
                        ${field("Duration", html`
                            <input class="inp" placeholder="PT72H, P3D or milliseconds" ?readonly="${ro}"
                                   title="How long to wait from the moment the step starts"
                                   .value="${step.duration === undefined || step.duration === null || step.duration === 0 ? "" : String(step.duration)}"
                                   @change="${ro ? nothing : (e: Event) => {
                                       const text = (e.target as HTMLInputElement).value.trim();
                                       this.updateStep(step.id, {duration: !text ? undefined : /^\d+$/.test(text) ? Number(text) : text});
                                   }}"/>`)}
                        ${field("Until variable", html`
                            <input class="inp" placeholder="checkoutDate" ?readonly="${ro}"
                                   title="A variable holding an ISO date or date-time; takes precedence over the duration"
                                   .value="${step.untilVariable ?? ""}"
                                   @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {untilVariable: (e.target as HTMLInputElement).value.trim() || undefined})}"/>`)}
                        ${step.until ? field("Until", html`
                            <input class="inp" readonly title="Edit the until block in the YAML"
                                   .value="${describeMoment(step.until)}"/>`) : nothing}
                    ` : nothing}
                    ${step.deadline ? field("Deadline", html`
                        <input class="inp" readonly title="Edit the deadline in the YAML"
                               .value="${describeMoment(step.deadline)}"/>`) : ""}
                    ${step.type === "PUBLISH_EVENT" ? field("Event", html`
                        <input class="inp" readonly title="Edit the event block in the YAML"
                               .value="${(step.event?.type || "") + " → " + (step.event?.destination || "")}"/>`) : ""}
                    ${(step.type === "HTTP_CALL" || step.type === "PUBLISH_EVENT") && step.awaitReply ? field("Awaits reply", html`
                        <input class="inp" readonly title="Edit the awaitReply block in the YAML"
                               .value="${describeAwaitReplyFully(step.awaitReply)}"/>`) : ""}
                    ${step.type === "START" && this.wf.triggers?.length ? field("Event triggers", html`
                        <textarea class="inp" rows="${Math.min(4, this.wf.triggers.length)}" readonly
                                  title="Edit the triggers of the definition in the YAML"
                                  .value="${this.wf.triggers.map(t => describeEventSource(t)
                                      + (t.filter ? " · if " + t.filter : "")
                                      + (t.startPolicy ? " · " + describeStartPolicy(t.startPolicy) : "")).join("\n")}"></textarea>`) : ""}
                    ${["ACTION", "HTTP_CALL", "LLM_CALL", "RULE"].includes(step.type) ? field("Priority (0–100)", html`
                        <input class="inp" type="number" min="0" max="100" placeholder="50" ?readonly="${ro}"
                               data-priority="${step.id}" .value="${step.priority === undefined ? "" : String(step.priority)}"
                               @change="${ro ? nothing : (e: Event) => {
                                   const raw = (e.target as HTMLInputElement).value.trim();
                                   const n = Math.round(Number(raw));
                                   this.updateStep(step.id, {priority: raw === "" || isNaN(n) ? undefined : Math.max(0, Math.min(100, n))});
                               }}"/>`) : ""}
                    ${step.type === "CONTINUE_AS_NEW" ? this.renderContinueAsNewFields(step, field) : ""}
                    ${this.renderLoopFields(step, field)}
                    ${step.type === "REPLY" ? field("Reply variables", html`
                        <input class="inp" placeholder="bookingId, status" ?readonly="${ro}"
                               .value="${(step.replyVariables ?? []).join(", ")}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {replyVariables: parseNameList((e.target as HTMLInputElement).value)})}"/>`) : ""}
                    ${step.type === "REPLY" ? field("Reply expression", html`
                        <input class="inp" placeholder="{'id': bookingId}" ?readonly="${ro}"
                               .value="${step.replyExpression ?? ""}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {replyExpression: (e.target as HTMLInputElement).value || undefined})}"/>`) : ""}
                    ${step.type === "REPLY" && step.replyTemplate !== undefined && step.replyTemplate !== null ? field("Reply template", html`
                        <input class="inp" readonly title="Edit the replyTemplate in the YAML"
                               .value="${oneLine(step.replyTemplate)}"/>`) : nothing}
                    ${this.renderAdvancedFields(step, ro, field)}
                </div>
            </div>`}
        `;
    }

    /**
     * A CONTINUE_AS_NEW's block: the version the next run starts from (same, latest) and the variables
     * it carries — empty for all of them, a comma list of names, or name=template pairs (one per line).
     */
    private renderContinueAsNewFields(step: WorkflowStep, field: (label: string, body: unknown) => unknown) {
        const ro = this.readOnly;
        const spec = step.continueAsNew ?? {};
        const set = (patch: Partial<ContinueAsNewSpec>) => {
            const next: ContinueAsNewSpec = {...spec, ...patch};
            if (next.version === undefined || next.version === "same") delete next.version;
            if (next.variables === undefined) delete next.variables;
            this.updateStep(step.id, {continueAsNew: Object.keys(next).length ? next : undefined});
        };
        const vars = spec.variables;
        const varsText = vars === undefined ? "" : Array.isArray(vars) ? vars.join(", ")
            : Object.entries(vars).map(([k, v]) => `${k}=${v}`).join("\n");
        return html`
            ${field("Next run's version", html`
                <select class="inp" ?disabled="${ro}" data-continue-version="${step.id}"
                        @change="${ro ? nothing : (e: Event) => set({version: (e.target as HTMLSelectElement).value as "same" | "latest"})}">
                    <option value="same" ?selected="${spec.version !== "latest"}">same — the version this run runs</option>
                    <option value="latest" ?selected="${spec.version === "latest"}">latest — the definition as it is now</option>
                </select>`)}
            ${field("Carried variables", html`
                <textarea class="inp" rows="3" ?readonly="${ro}" data-continue-variables="${step.id}"
                          placeholder="all variables — or: count, customerId — or one name=\${template} per line"
                          .value="${varsText}"
                          @change="${ro ? nothing : (e: Event) => {
                              const raw = (e.target as HTMLTextAreaElement).value.trim();
                              if (raw === "") { set({variables: undefined}); return; }
                              if (raw.includes("=")) {
                                  const map: Record<string, string> = {};
                                  raw.split("\n").map(l => l.trim()).filter(l => l.includes("=")).forEach(l => {
                                      const i = l.indexOf("=");
                                      map[l.slice(0, i).trim()] = l.slice(i + 1).trim();
                                  });
                                  set({variables: map});
                              } else {
                                  set({variables: raw.split(",").map(v => v.trim()).filter(v => v.length > 0)});
                              }
                          }}"></textarea>`)}`;
    }

    /**
     * The properties panel's loop and multi-instance fields: forEach and repeat on the step types
     * that can carry them, loopBack on any step but START, END and REPLY. A block whose fields are
     * all cleared is dropped from the step.
     */
    private renderLoopFields(step: WorkflowStep, field: (label: string, body: unknown) => unknown) {
        const ro = this.readOnly;
        const repeatable = ["ACTION", "USER_TASK", "PROCESS", "HTTP_CALL", "LLM_CALL", "RULE"].includes(step.type);
        const canLoopBack = canLoopBackFrom(step.type);
        const clean = <T extends object>(o: T): T | undefined => {
            const kept = Object.fromEntries(Object.entries(o).filter(([, v]) => v !== undefined && v !== "" && !(typeof v === "number" && isNaN(v))));
            return Object.keys(kept).length ? kept as T : undefined;
        };
        const setForEach = (patch: Partial<ForEachSpec>) => this.updateStep(step.id, {forEach: clean({...(step.forEach ?? {}), ...patch})});
        const setRepeat = (patch: Partial<RepeatSpec>) => this.updateStep(step.id, {repeat: clean({...(step.repeat ?? {}), ...patch})});
        const setLoopBack = (patch: Partial<LoopBackSpec>) => this.updateStep(step.id, {loopBack: clean({...(step.loopBack ?? {}), ...patch})});
        const text = (value: string | undefined, placeholder: string, onSet: (v: string | undefined) => void, cls = "") => html`
            <input class="inp ${cls}" placeholder="${placeholder}" ?readonly="${ro}" .value="${value ?? ""}"
                   @change="${ro ? nothing : (e: Event) => onSet((e.target as HTMLInputElement).value.trim() || undefined)}"/>`;
        const num = (value: number | undefined, onSet: (v: number | undefined) => void, cls = "") => html`
            <input class="inp ${cls}" type="number" min="1" ?readonly="${ro}" .value="${value === undefined ? "" : String(value)}"
                   @change="${ro ? nothing : (e: Event) => {
                       const raw = (e.target as HTMLInputElement).value;
                       onSet(raw === "" ? undefined : Number(raw));
                   }}"/>`;
        const others = (this.wf.steps ?? []).filter(s => s.id !== step.id).map(s => s.id);
        return html`
            ${repeatable && !step.repeat ? html`
                <div class="loop-section" data-section="forEach">
                    ${field("For each (items)", text(step.forEach?.items, "rooms", v => setForEach({items: v}), "fe-items"))}
                    ${step.forEach ? html`
                        ${field("As / index", html`<div class="pair">
                            ${text(step.forEach.as, "item", v => setForEach({as: v}), "fe-as")}
                            ${text(step.forEach.indexAs, "index", v => setForEach({indexAs: v}), "fe-index")}</div>`)}
                        ${field("Mode", html`
                            <select class="inp fe-mode" ?disabled="${ro}"
                                    @change="${ro ? nothing : (e: Event) => setForEach({mode: (e.target as HTMLSelectElement).value as "parallel" | "sequential"})}">
                                <option value="parallel" ?selected="${step.forEach.mode !== "sequential"}">parallel</option>
                                <option value="sequential" ?selected="${step.forEach.mode === "sequential"}">sequential</option>
                            </select>`)}
                        ${step.forEach.mode !== "sequential" ? field("Max concurrency", num(step.forEach.maxConcurrency, v => setForEach({maxConcurrency: v}), "fe-max")) : nothing}
                        ${field("Output variable", text(step.forEach.output, "results", v => setForEach({output: v}), "fe-output"))}
                        ${field("Output element", text(step.forEach.outputElement, "reservationId", v => setForEach({outputElement: v}), "fe-element"))}
                        ${field("Completion", text(step.forEach.completion, "all | any | condition", v => setForEach({completion: v}), "fe-completion"))}
                        ${field("On iteration failure", html`
                            <select class="inp fe-on-failure" ?disabled="${ro}"
                                    title="failFast: the first iteration that fails for good fails the step. continue: every iteration runs to its end and the step completes, output carrying each one's status. compensateAll: every iteration runs to its end; if any failed, the completed ones are compensated and the step fails."
                                    @change="${ro ? nothing : (e: Event) => {
                                        const v = (e.target as HTMLSelectElement).value;
                                        setForEach({onIterationFailure: v === "failFast" ? undefined : v});
                                    }}">
                                ${ON_ITERATION_FAILURE.map(p => html`<option value="${p}" ?selected="${(step.forEach!.onIterationFailure ?? "failFast") === p}">${p}${p === "failFast" ? " (default)" : ""}</option>`)}
                            </select>`)}
                        ${forEachFailureProblem(step.forEach) ? html`<div class="field-problem fe-problem">${forEachFailureProblem(step.forEach)}</div>` : nothing}
                        ${field("Iteration label", text(step.forEach.label, "'Hab. ' + room.number", v => setForEach({label: v}), "fe-label"))}
                    ` : nothing}
                </div>` : nothing}
            ${repeatable && !step.forEach ? html`
                <div class="loop-section" data-section="repeat">
                    ${field("Repeat until", text(step.repeat?.until, "status == 'DONE'", v => setRepeat({until: v}), "rp-until"))}
                    ${step.repeat ? html`
                        ${field("Max iterations", num(step.repeat.maxIterations, v => setRepeat({maxIterations: v}), "rp-max"))}
                        ${field("Delay", text(step.repeat.delay === undefined ? undefined : String(step.repeat.delay), "PT30S", v => setRepeat({delay: v}), "rp-delay"))}
                    ` : nothing}
                </div>` : nothing}
            ${canLoopBack ? html`
                <div class="loop-section" data-section="loopBack">
                    ${field("Loop back to", html`
                        <select class="inp lb-to" ?disabled="${ro}"
                                @change="${ro ? nothing : (e: Event) => setLoopBack({to: (e.target as HTMLSelectElement).value || undefined})}">
                            <option value="" ?selected="${!step.loopBack?.to}">— no loop —</option>
                            ${others.map(id => html`<option value="${id}" ?selected="${step.loopBack?.to === id}">${id}</option>`)}
                        </select>`)}
                    ${step.loopBack ? html`
                        ${field("While", text(step.loopBack.while, "always (e.g. on a CHOICE branch)", v => setLoopBack({while: v}), "lb-while"))}
                        ${field("Max iterations", num(step.loopBack.maxIterations, v => setLoopBack({maxIterations: v}), "lb-max"))}
                        ${field("Delay", text(step.loopBack.delay === undefined ? undefined : String(step.loopBack.delay), "PT0S", v => setLoopBack({delay: v}), "lb-delay"))}
                    ` : nothing}
                </div>` : nothing}
        `;
    }

    /**
     * A USER_TASK's assignment, field by field — every value may be a template over the process — and
     * its escalation, read-only. An assignment whose fields are all cleared is dropped from the step.
     */
    private renderAssignmentFields(step: WorkflowStep, ro: boolean, field: (label: string, body: unknown) => unknown) {
        const a = step.assignment ?? {};
        const set = (patch: Partial<TaskAssignment>) => {
            const next: TaskAssignment = {...a, ...patch};
            (Object.keys(next) as (keyof TaskAssignment)[]).forEach(k => {
                if (next[k] === undefined || next[k] === "") delete next[k];
            });
            this.updateStep(step.id, {assignment: Object.keys(next).length ? next : undefined});
        };
        const text = (key: "assignee" | "dueDate" | "followUpDate", placeholder: string, title: string) => html`
            <input class="inp" placeholder="${placeholder}" ?readonly="${ro}" title="${title}" data-assignment="${key}"
                   .value="${a[key] ?? ""}"
                   @change="${ro ? nothing : (e: Event) => set({[key]: (e.target as HTMLInputElement).value.trim() || undefined})}"/>`;
        const candidates = (key: "candidateUsers" | "candidateGroups", placeholder: string, title: string) => html`
            <input class="inp" placeholder="${placeholder}" ?readonly="${ro}" title="${title}" data-assignment="${key}"
                   .value="${candidatesText(a[key])}"
                   @change="${ro ? nothing : (e: Event) => set({[key]: parseCandidates((e.target as HTMLInputElement).value)})}"/>`;
        return html`
            ${field("Assignee", text("assignee", "${owner}", "The user the task is assigned to: a name or a ${...} template; empty is unassigned"))}
            ${field("Candidate users", candidates("candidateUsers", "alice, bob", "Users who may claim the task: names or templates, or one template giving a list"))}
            ${field("Candidate groups", candidates("candidateGroups", "approvers", "Groups (the caller's roles) whose members may claim the task"))}
            ${field("Task priority", html`
                <input class="inp" placeholder="50" ?readonly="${ro}" data-assignment="priority"
                       title="0-100, higher is more urgent (default 50), or a \${...} template giving one"
                       .value="${a.priority === undefined ? "" : String(a.priority)}"
                       @change="${ro ? nothing : (e: Event) => {
                           const raw = (e.target as HTMLInputElement).value.trim();
                           set({priority: raw === "" ? undefined : /^\d+$/.test(raw) ? Number(raw) : raw});
                       }}"/>`)}
            ${field("Due", text("dueDate", "P3D", "When the task is due: a duration from its creation, a date or date-time, or a template"))}
            ${field("Follow up", text("followUpDate", "P1D", "When someone should look at the task again, in the same forms as Due"))}
            ${step.escalation?.length ? field("Escalation", html`
                <input class="inp" readonly title="Edit the escalation list in the YAML"
                       .value="${describeEscalation(step.escalation)}"/>`) : nothing}`;
    }

    /**
     * The fields every step type has but few steps set — run cap, flow authorization — and the
     * deprecated ones, shown only when a definition still carries them. Folded away unless one is
     * set, so the common fields stay at the top.
     */
    private renderAdvancedFields(step: WorkflowStep, ro: boolean, field: (label: string, body: unknown) => unknown) {
        const hasLegacy = !!step.preconditionExpression || step.parallel === true || step.rollbackable !== undefined && step.rollbackable !== null;
        // A PROCESS shows its output variables with the child's fields; any other step may declare them
        // here, to mark them sensitive.
        const outputsHere = step.type !== "PROCESS" && !["START", "END", "FORK", "JOIN", "CHOICE"].includes(step.type);
        const isSet = !!step.maxSuccessfulExecutions || !!step.requiredScopes?.length || !!step.requiredRoles?.length
            || step.sensitiveOutputs === true || outputsHere && !!step.outputVariables?.length || hasLegacy;
        return html`
            <details class="advanced" ?open="${isSet}">
                <summary class="field-label">Advanced${isSet ? " ●" : ""}</summary>
                <div class="advanced-body">
                    ${field("Max successful executions", html`
                        <input class="inp" type="number" min="0" ?readonly="${ro}" placeholder="0 — the workflow's default"
                               title="Cap on how many times this step may succeed within one process (a runaway-loop backstop); 0 inherits the workflow's default"
                               .value="${step.maxSuccessfulExecutions ? String(step.maxSuccessfulExecutions) : ""}"
                               @change="${ro ? nothing : (e: Event) => {
                                   const n = Number((e.target as HTMLInputElement).value);
                                   this.updateStep(step.id, {maxSuccessfulExecutions: n > 0 ? n : undefined});
                               }}"/>`)}
                    ${field("Required scopes", html`
                        <input class="inp" placeholder="bookings:write" ?readonly="${ro}"
                               title="Flow authorization: scopes the caller must all hold for this step to run"
                               .value="${(step.requiredScopes ?? []).join(", ")}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {requiredScopes: parseNameList((e.target as HTMLInputElement).value)})}"/>`)}
                    ${field("Required roles", html`
                        <input class="inp" placeholder="supervisor" ?readonly="${ro}"
                               title="Flow authorization: roles the caller must all hold for this step to run"
                               .value="${(step.requiredRoles ?? []).join(", ")}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {requiredRoles: parseNameList((e.target as HTMLInputElement).value)})}"/>`)}
                    ${outputsHere ? field("Output variables", html`
                        <input class="inp" placeholder="pan, cvv" ?readonly="${ro}" data-output-variables="${step.id}"
                               title="The variables this step writes, named so that Sensitive outputs can protect them"
                               .value="${(step.outputVariables ?? []).join(", ")}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {outputVariables: parseNameList((e.target as HTMLInputElement).value)})}"/>`) : nothing}
                    ${outputsHere || step.type === "PROCESS" ? field("Sensitive outputs", html`
                        <input type="checkbox" ?disabled="${ro}" data-sensitive-outputs="${step.id}"
                               title="This step's output variables are sensitive: encrypted at rest and in transit, masked in the console, REST and MCP (needs output variables)"
                               ?checked="${step.sensitiveOutputs === true}"
                               @change="${ro ? nothing : (e: Event) => this.updateStep(step.id, {sensitiveOutputs: (e.target as HTMLInputElement).checked || undefined})}"/>`) : nothing}
                    ${step.preconditionExpression ? field("Step condition (legacy)", html`
                        <input class="inp" readonly
                               title="The older step-wide condition, folded into every incoming link as a DISCARD guard. Edit it in the YAML — or prefer a condition on each connection."
                               .value="${step.preconditionExpression}"/>`) : nothing}
                    ${step.rollbackable !== undefined && step.rollbackable !== null ? field("Rollbackable (deprecated)", html`
                        <input class="inp" readonly title="Deprecated alias for compensable. Edit it in the YAML."
                               .value="${String(step.rollbackable)}"/>`) : nothing}
                    ${step.parallel === true ? field("Parallel (deprecated)", html`
                        <input class="inp" readonly title="Ignored by the engine: parallelism is FORK/JOIN and preconditions. Edit it in the YAML."
                               .value="true — ignored"/>`) : nothing}
                </div>
            </details>`;
    }

    // ── Styles ────────────────────────────────────────────────────────────────

    static styles = [neutralButtonStyles, css`
        :host {
            /* Fill all the space the container offers: height:100% for a block/sized parent,
               flex:1 to grow inside a flex column/row (a Mateu zone), and align-self:stretch to
               fill the cross axis — falling back to a sensible minimum when there is no height. */
            display: block; height: 100%; min-height: 230px; box-sizing: border-box;
            flex: 1 1 auto; align-self: stretch;
            font-family: var(--lumo-font-family, sans-serif);
            /* Themeable palette (modux-style). Light defaults; :host([dark]) maps onto Lumo. */
            --ec-canvas-bg: #f8fafc;
            --ec-surface: #ffffff;
            --ec-border: #e2e8f0;
            --ec-text: #1e293b;
            --ec-text-dim: #64748b;
            --ec-text-faint: #94a3b8;
            --ec-edge: #94a3b8;
            --ec-primary: #2563eb;
            --ec-hover: #f1f5f9;
            --ec-danger: #dc2626;
        }
        :host([dark]) {
            --ec-canvas-bg: var(--lumo-shade-5pct, #16181a);
            --ec-surface: var(--lumo-base-color, #1f2123);
            --ec-border: var(--lumo-contrast-20pct, #3a3d42);
            --ec-text: var(--lumo-body-text-color, #e8e9ea);
            --ec-text-dim: var(--lumo-secondary-text-color, #a8adb4);
            --ec-text-faint: var(--lumo-tertiary-text-color, #7d838b);
            --ec-edge: var(--lumo-tertiary-text-color, #7d838b);
            --ec-primary: var(--lumo-primary-color, #60a5fa);
            --ec-hover: var(--lumo-contrast-10pct, #2a2e34);
            --ec-danger: var(--lumo-error-text-color, #f87171);
        }

        .root {display: flex; flex-direction: column; height: 100%; position: relative; background: var(--ec-surface);}
        /* focusable for the Delete key, but a focus ring around the whole editor is just noise */
        .root:focus, .root:focus-visible {outline: none;}

        /* Expanded through the Fullscreen API: the browser puts the host in the top layer, where
           no ancestor can contain or clip it. The host carries a height from whoever embedded it —
           68vh inline, in the process detail — and an inline declaration beats a normal rule from
           here, so these are !important. It is the one place in this file that needs to be. */
        :host(:fullscreen) {
            height: 100% !important; min-height: 0 !important; width: 100% !important;
            background: var(--ec-surface);
        }
        /* The fallback, for a browser that refuses the request: position:fixed, which any ancestor
           with a transform, a filter or "contain" turns into position-relative-to-that-ancestor —
           which is why expanding inside a page of cards and tabs covered a card and not the
           viewport. */
        .root.fullscreen {
            position: fixed; inset: 0; height: 100vh; width: 100vw; z-index: 9999;
            box-shadow: 0 0 0 100vmax rgba(0, 0, 0, .15);
        }
        :host(:fullscreen) .root.fullscreen {
            position: static; height: 100%; width: 100%; box-shadow: none;
        }

        /* floating view/animation controls — bottom-left, clear of toolbar + minimap */
        .viewbar {
            position: absolute; left: 10px; bottom: 10px; z-index: 6;
            display: flex; align-items: center; gap: 4px; padding: 4px 6px;
            border: 1px solid var(--ec-border); border-radius: 9px;
            background: color-mix(in srgb, var(--ec-surface) 88%, transparent);
            box-shadow: 0 2px 8px #0000001a; backdrop-filter: blur(2px);
        }
        .viewbar .vbtn {
            width: 28px; height: 28px; display: flex; align-items: center; justify-content: center;
            border: none; border-radius: 6px; background: transparent; color: var(--ec-text-dim);
            cursor: pointer; font-size: 14px; line-height: 1;
        }
        .viewbar .vbtn:hover {background: var(--ec-hover); color: var(--ec-text);}
        .viewbar .vbtn svg {width: 16px; height: 16px;}
        .viewbar .vspeed {
            width: 92px; height: 4px; margin: 0 2px; cursor: pointer; accent-color: var(--ec-primary);
        }
        .viewbar .vbtn.on {background: color-mix(in srgb, #dc2626 20%, transparent); color: #dc2626;}
        .viewbar .vlabel {
            font-size: 11px; color: var(--ec-text-dim); min-width: 26px; text-align: right;
            font-variant-numeric: tabular-nums;
        }

        .loading {
            display: flex; align-items: center; justify-content: center;
            height: 100%; color: var(--ec-text-faint); font-size: .9rem;
        }
        .error {
            padding: .4rem 1rem; background: #fee2e2; color: #991b1b;
            font-size: .8rem; flex-shrink: 0;
        }

        /* toolbar */
        .toolbar {
            display: flex; align-items: center; gap: .5rem;
            padding: .5rem 1rem; flex-shrink: 0;
            border-bottom: 1px solid var(--ec-border);
        }
        .wf-name {font-weight: 600; font-size: 1rem; color: var(--ec-text);}
        .nbtn.on {background: var(--ec-hover); border-color: var(--ec-primary);}
        .help-q {
            display: inline-flex; align-items: center; justify-content: center;
            width: 15px; height: 15px; border-radius: 50%; font-size: .68rem; font-weight: 700;
            border: 1.4px solid currentColor; line-height: 1;
        }
        .help-popover {
            position: absolute; top: 46px; right: 10px; z-index: 900; width: 320px;
            background: var(--ec-surface); color: var(--ec-text);
            border: 1px solid var(--ec-border); border-radius: 8px;
            box-shadow: 0 6px 24px rgba(15, 23, 42, .18); padding: .5rem .3rem .55rem;
            font-size: .78rem;
        }
        .help-head {
            display: flex; align-items: center; justify-content: space-between;
            font-weight: 600; padding: 0 .5rem .4rem; margin-bottom: .3rem;
            border-bottom: 1px solid var(--ec-border);
        }
        .help-row {display: flex; gap: .6rem; padding: .22rem .5rem; align-items: baseline;}
        .help-row span:last-child {color: var(--ec-text-dim); flex: 1;}
        .help-keys {
            flex-shrink: 0; width: 118px; font-weight: 600; color: var(--ec-text);
        }
        .badge {
            font-size: .7rem; font-weight: 600; padding: .15rem .5rem;
            border-radius: 9999px; text-transform: uppercase; letter-spacing: .04em;
        }
        .badge-draft    {background: #e2e8f0; color: #475569;}
        .badge-active   {background: #dcfce7; color: #166534;}
        .badge-disabled {background: #fef9c3; color: #854d0e;}
        .badge-archived {background: #fee2e2; color: #991b1b;}

        /* meta */
        .meta-panel {
            padding: .75rem 1rem; flex-shrink: 0;
            border-bottom: 1px solid var(--ec-border);
            background: var(--ec-hover);
        }
        .meta-grid {display: grid; grid-template-columns: 120px 1fr; gap: .4rem .75rem; align-items: start;}
        .meta-grid label {font-size: .8rem; color: var(--ec-text-dim); padding-top: .3rem;}
        /* the three declared states, on one row of the grid */
        .meta-choice {display: flex; gap: 1rem; align-items: center; padding-top: .25rem;}
        .meta-choice label {display: flex; align-items: center; gap: .3rem; padding-top: 0; cursor: pointer;}
        .meta-choice input {margin: 0;}
        /* a bare checkbox is its own cell: keep it on the baseline of the label beside it */
        .meta-grid > input[type="checkbox"] {justify-self: start; margin: .45rem 0 0;}

        /* workspace */
        .workspace {display: flex; flex: 1; overflow: hidden; container: ec-workspace / inline-size; position: relative;}
        .canvas-wrap {flex: 1; overflow: hidden; position: relative; background: var(--ec-canvas-bg);}

        /* Left palette: a search box, then one draggable chip per step type, in themed sections. */
        .palette {
            width: 252px; flex-shrink: 0; overflow-y: auto; overflow-x: hidden; box-sizing: border-box;
            border-right: 1px solid var(--ec-border); background: var(--ec-surface);
            display: flex; flex-direction: column; gap: .2rem; padding: .5rem .4rem;
        }
        /* two columns of chips: the step types, then the relations, each a group of its own */
        .palette-grid {display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: .15rem;}
        .palette-title {
            font-size: .7rem; font-weight: 600; text-transform: uppercase; letter-spacing: .04em;
            color: var(--ec-text-dim); padding: .1rem .3rem .3rem;
        }
        /* the search box on top, then one foldable section per theme, a rule between sections */
        .palette-search {padding: 0 .1rem .3rem;}
        .palette-search input {
            width: 100%; box-sizing: border-box; padding: .28rem .45rem;
            border: 1px solid var(--ec-border); border-radius: 6px; outline: none;
            font: inherit; font-size: .72rem; color: var(--ec-text); background: var(--ec-canvas-bg);
        }
        .palette-search input::placeholder {color: var(--ec-text-faint);}
        .palette-search input:focus {border-color: var(--ec-primary);}
        .palette-empty {font-size: .72rem; color: var(--ec-text-faint); padding: .3rem .35rem;}
        .palette-section + .palette-section {margin-top: .15rem; padding-top: .3rem; border-top: 1px solid var(--ec-border);}
        .palette-header {
            display: flex; align-items: center; gap: .25rem; width: 100%; text-align: left;
            background: none; border: none; border-radius: 4px; cursor: pointer; font-family: inherit;
        }
        .palette-header:hover:not(:disabled) {background: var(--ec-hover); color: var(--ec-text);}
        .palette-header:disabled {cursor: default;}
        .palette-header:focus-visible {outline: 1px solid var(--ec-primary);}
        .palette-chevron {display: inline-block; width: .7rem; font-size: .65rem;}
        .palette-item {
            display: flex; align-items: center; gap: .35rem; padding: .28rem .3rem; min-width: 0;
            border-radius: 6px; cursor: grab; font-size: .7rem; color: var(--ec-text);
            user-select: none; border: 1px solid transparent;
        }
        .palette-link {cursor: pointer;}
        .palette-link:active {cursor: pointer;}
        .palette-link.active {
            background: color-mix(in srgb, var(--ec-primary) 14%, transparent);
            border-color: var(--ec-primary); color: var(--ec-text);
        }
        /* a narrow editor pane: back to one column, so the canvas keeps most of the width */
        @container ec-workspace (max-width: 560px) {
            .palette {width: 132px;}
            .palette-grid {grid-template-columns: minmax(0, 1fr);}
        }
        .palette-item:hover {background: var(--ec-hover); border-color: var(--ec-border);}
        .palette-item:active {cursor: grabbing;}
        .palette-ghost {
            position: fixed; z-index: 1000; pointer-events: none;
            transform: translate(12px, 12px);
            padding: .2rem .5rem; border-radius: 6px; font-size: .72rem; white-space: nowrap;
            background: var(--ec-surface); color: var(--ec-text);
            border: 1px solid var(--ec-primary); box-shadow: 0 2px 8px rgba(15, 23, 42, .18); opacity: .96;
        }
        .palette-icon {flex-shrink: 0; display: block;}
        /* a long type name wraps at its underscores (a <wbr> follows each) rather than being cut */
        .palette-label {min-width: 0; line-height: 1.2; overflow-wrap: anywhere;}

        /* Connection (edge) properties panel. */
        .edge-route {
            display: flex; align-items: center; gap: .4rem; flex-wrap: wrap;
            font-size: .82rem; font-weight: 600; color: var(--ec-text);
        }
        .edge-arrow {color: var(--ec-text-dim);}
        .edge-node {padding: .15rem .4rem; background: var(--ec-hover); border-radius: 5px;}
        .edge-note {font-size: .74rem; color: var(--ec-text-dim); line-height: 1.35; margin: 0;}
        .canvas {display: block; width: 100%; height: 100%; cursor: grab; touch-action: none;}
        .canvas.panning {cursor: grabbing;}
        .scene {will-change: transform;}

        /* minimap (modux-style) */
        .minimap {
            position: absolute; right: 10px; bottom: 10px; z-index: 5;
            border: 1px solid var(--ec-border); border-radius: 8px; overflow: hidden;
            background: color-mix(in srgb, var(--ec-surface) 82%, transparent);
            box-shadow: 0 2px 8px #0000001a; cursor: pointer;
            backdrop-filter: blur(2px);
        }
        .minimap svg {display: block;}
        .minimap-close {
            position: absolute; top: 2px; right: 2px; width: 18px; height: 18px; padding: 0;
            display: flex; align-items: center; justify-content: center;
            border: none; border-radius: 4px; cursor: pointer; font-size: 14px; line-height: 1;
            background: color-mix(in srgb, var(--ec-surface) 70%, transparent); color: var(--ec-text-dim);
        }
        .minimap-close:hover {background: var(--ec-hover); color: var(--ec-text);}
        .minimap-open {
            position: absolute; right: 10px; bottom: 10px; z-index: 5;
            width: 30px; height: 30px; padding: 0; display: flex; align-items: center; justify-content: center;
            border: 1px solid var(--ec-border); border-radius: 8px; cursor: pointer;
            background: color-mix(in srgb, var(--ec-surface) 88%, transparent); color: var(--ec-text-dim);
            box-shadow: 0 2px 8px #0000001a;
        }
        .minimap-open:hover {background: var(--ec-hover); color: var(--ec-text);}
        .minimap-open svg {width: 16px; height: 16px;}
        .minimap .mini-view {
            fill: color-mix(in srgb, var(--ec-primary) 12%, transparent);
            stroke: var(--ec-primary); stroke-width: 2; vector-effect: non-scaling-stroke;
        }

        /* nodes */
        .node {cursor: grab; transition: opacity .2s;}
        .node.dim {opacity: .2;}   /* transient: not on the path the token is walking right now */
        /* sticky: outside the focused sub-graph (click / alt+click). Kept apart from .dim because
           the animation loop owns .dim and clears it whenever it stops (e.g. in a process view). */
        .node.focus-dim {opacity: .2;}
        .node-shape {filter: url(#ec-shadow); stroke-width: 1.6; transition: stroke .12s, stroke-width .12s;}
        .node-shape.ev-start {stroke-width: 1.8;}
        .node-shape.ev-end {stroke-width: 3;}
        .node:hover .node-shape, .node.sel .node-shape {stroke: var(--ec-primary) !important; stroke-width: 2.6 !important; stroke-dasharray: 0 !important;}
        .gw-plus {stroke-width: 2.2; stroke-linecap: round; fill: none; pointer-events: none;}
        .node-badge {font-size: 9.5px; fill: var(--ec-text-dim); text-transform: uppercase; letter-spacing: .05em; font-weight: 600;}
        .node-caption {font-size: 11px; font-weight: 600; fill: var(--ec-text);}
        .node-symbol {opacity: .9;}
        /* title + id sit INSIDE the node card: dark ink on the light card, theme ink on the dark one */
        .node-title {font-size: 13px; font-weight: 600; fill: #1e293b;}
        .node-id {font-size: 9.5px; fill: #64748b;}
        /* DARK: the cards take the theme's surface with a wash of their type colour, and the type
           strokes are lifted toward white so violet/indigo/slate outlines stay visible on a dark
           ground. CSS beats the SVG fill/stroke attributes, and the overlay rules below are
           !important, so state colours (running, error, completed...) still win over the type. */
        :host([dark]) .node-shape, :host([dark]) .mini-node {
            fill: color-mix(in srgb, var(--ec-tint, #94a3b8) 16%, var(--ec-surface));
            stroke: color-mix(in srgb, var(--ec-tint, #94a3b8) 72%, #ffffff);
        }
        :host([dark]) .node-symbol, :host([dark]) .gw-plus {
            stroke: color-mix(in srgb, var(--ec-tint, #94a3b8) 65%, #ffffff);
        }
        :host([dark]) .node-title {fill: var(--ec-text);}
        :host([dark]) .node-id {fill: var(--ec-text-dim);}
        /* radar-ping shown as a flow token passes through a node */
        .flow-pulse {fill: var(--ec-primary); pointer-events: none;}

        /* monitoring overlay (read-only): state tint, active highlight, live count badge */
        /* Work in flight moves; work that is finished, failed or cancelled stands still. The two
           unfinished states get a border of travelling dashes — the marching-ants idiom — because a
           process view is read at a glance and a still picture cannot say "this is happening right
           now" without the operator comparing it against the previous refresh. Running marches
           briskly, pending crawls: the same language, at the speed of what the step is actually
           doing. Every dash period below divides the 24 units the keyframe travels, so the loop is
           seamless whichever dasharray ends up winning (ov-injected overrides it with 3 3). */
        .node.ov-running   .node-shape {stroke: #d97706 !important; stroke-width: 2.4 !important;
                                        stroke-dasharray: 8 4 !important;
                                        animation: ec-march 1s linear infinite;}
        .node.ov-pending   .node-shape {stroke: #64748b !important; stroke-dasharray: 4 2 !important;
                                        animation: ec-march 2.6s linear infinite;}
        /* Parked on a lock: waiting like pending, but held back rather than in flight — a slower
           slate-blue march, distinct from the plain pending grey, so "queued behind a lock" reads
           apart from "dispatched, waiting for a worker". */
        .node.ov-waiting_on_lock .node-shape {stroke: #475569 !important; stroke-dasharray: 2 3 !important;
                                        animation: ec-march 3.4s linear infinite;}
        @keyframes ec-march {from {stroke-dashoffset: 0;} to {stroke-dashoffset: -24;}}
        .node.ov-completed .node-shape {stroke: #16a34a !important;}
        .node.ov-error     .node-shape {stroke: #dc2626 !important; stroke-width: 2.4 !important;}
        .node.ov-timeout   .node-shape {stroke: #d97706 !important; stroke-width: 2.4 !important;}
        .node.ov-review_required .node-shape {stroke: #d97706 !important; stroke-width: 3 !important; stroke-dasharray: 6 3 !important;}
        .node.ov-cancelled .node-shape {stroke: #94a3b8 !important; opacity: .7;}
        .node.ov-compensated .node-shape {stroke: #dc2626 !important; stroke-dasharray: 5 4 !important;}
        /* ran as a compensation: amber, whatever the state says. A completed compensation is
           COMPLETED like any other step, and drawn green it made a rolled-back process read as a
           successful one with extra boxes. Last here so it wins over the state colours above. */
        .node.ov-undone .node-shape {stroke: #f59e0b !important; stroke-width: 2.4 !important; fill: #fffbeb !important;}
        :host([dark]) .node.ov-undone .node-shape {fill: color-mix(in srgb, #f59e0b 20%, var(--ec-surface)) !important;}
        /* slate state strokes are lifted on dark so pending/locked/cancelled stay readable */
        :host([dark]) .node.ov-pending .node-shape {stroke: #94a3b8 !important;}
        :host([dark]) .node.ov-waiting_on_lock .node-shape {stroke: #a5b4c8 !important;}
        :host([dark]) .node.ov-cancelled .node-shape {stroke: #cbd5e1 !important;}
        .node.ov-undone.ov-error .node-shape {stroke: #dc2626 !important; stroke-dasharray: 5 4 !important;}
        .node.ov-undone .ov-done circle {fill: #f59e0b;}
        /* Where the process is now. The marching border is inherited from ov-running (the two
           always travel together); what this adds is the primary colour and a halo that breathes,
           so the step being worked on is findable in a graph where several are pending. The halo
           replaced an opacity pulse on the node's whole content, which took the title and id with
           it and left the one node an operator most wants to read the hardest to read. */
        .node.ov-active .node-shape {stroke: var(--ec-primary) !important; stroke-width: 3 !important;
                                     animation: ec-march 1s linear infinite, ec-active-halo 1.8s ease-in-out infinite;}
        @keyframes ec-active-halo {
            0%, 100% {filter: drop-shadow(0 0 3px color-mix(in srgb, var(--ec-primary) 45%, transparent));}
            50%      {filter: drop-shadow(0 0 9px color-mix(in srgb, var(--ec-primary) 85%, transparent));}
        }
        /* Motion is the signal here, so switching it off has to leave a signal behind: the dashes
           stop travelling but stay dashed, and the running step keeps a static halo. */
        @media (prefers-reduced-motion: reduce) {
            .node.ov-running .node-shape,
            .node.ov-pending .node-shape,
            .node.ov-waiting_on_lock .node-shape {animation: none;}
            .node.ov-active  .node-shape {animation: none;
                                          filter: drop-shadow(0 0 5px color-mix(in srgb, var(--ec-primary) 60%, transparent));}
        }
        /* Node breakpoints and the debug stop: an IDE's colours (red dot, amber execution pointer), apart from the
           monitoring overlay's, so a stopped node reads as "the debugger is here", not as a step state. */
        .bp-gutter {cursor: pointer;}
        .bp-gutter .bp-hit {fill: transparent; stroke: none;}
        .bp-gutter .bp-dot {fill: transparent; stroke: none; transition: fill .1s;}
        .node:hover .bp-gutter .bp-dot {fill: color-mix(in srgb, #e51400 35%, transparent);}
        .bp-gutter.bp-on .bp-dot, .node:hover .bp-gutter.bp-on .bp-dot {fill: #e51400; stroke: var(--ec-surface); stroke-width: 1.5;}
        .debug-pointer path {fill: #f5b301; stroke: #92400e; stroke-width: 1;}
        /* The code behind an ACTION: a small </> badge (solid: found; muted, dashed: none yet) and the panel's list. */
        .impl-badge {cursor: pointer;}
        .impl-badge rect {fill: var(--ec-primary); stroke: none;}
        .impl-badge text {fill: #fff; font-size: 8.5px; font-weight: 700; font-family: ui-monospace, Menlo, monospace;}
        .impl-badge.impl-none rect {fill: transparent; stroke: var(--ec-text-faint); stroke-dasharray: 2 1.5;}
        .impl-badge.impl-none text {fill: var(--ec-text-faint);}
        .impl-badge.impl-none {opacity: .55;}
        .node:hover .impl-badge.impl-none {opacity: 1;}
        .impl-list {display: flex; flex-direction: column; gap: 4px;}
        .impl-row {display: flex; align-items: center; gap: 6px; font-size: .78rem;}
        .impl-label {font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;}
        .impl-kind {color: var(--ec-text-dim); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; flex: 1; min-width: 0;}
        .impl-weak .impl-label, .impl-weak .impl-kind {color: var(--ec-text-faint); font-weight: 400;}
        .impl-none-found {font-size: .78rem; color: var(--ec-text-faint);}
        .impl-go, .impl-create {font: inherit; font-size: .75rem; padding: 2px 8px; border-radius: 6px; cursor: pointer;
                                border: 1px solid var(--ec-border); background: var(--ec-surface); color: var(--ec-text);}
        .impl-go:hover, .impl-create:hover {background: var(--ec-hover);}
        .impl-create {align-self: flex-start;}
        .node.debug-stopped .node-shape {stroke: #d97706 !important; stroke-width: 3 !important;
                                         filter: drop-shadow(0 0 6px rgba(245, 158, 11, .75));}
        :host([dark]) .node.debug-stopped .node-shape {stroke: #fbbf24 !important;}
        .ov-count circle {fill: var(--ec-primary); stroke: var(--ec-surface); stroke-width: 1.5;}
        .ov-count text {fill: #fff; font-size: 11px; font-weight: 700;}
        /* Amber, not the primary and not the error red: a stopped process is neither progress nor
           a failure — nothing threw, the graph simply has nowhere to send it next. */
        .ov-stopped circle {fill: #b45309; stroke: var(--ec-surface); stroke-width: 1.5;}
        .ov-stopped text {fill: #fff; font-size: 11px; font-weight: 700;}
        .ov-stopped {cursor: help;}
        .ov-done circle {fill: #16a34a; stroke: var(--ec-surface); stroke-width: 2;}
        .ov-done .ov-check {fill: none; stroke: #fff; stroke-width: 2.6; stroke-linecap: round; stroke-linejoin: round;}
        .ov-done .ov-undo {fill: none; stroke: #fff; stroke-width: 2.2; stroke-linecap: round; stroke-linejoin: round;}
        .ov-fail circle {fill: #dc2626; stroke: var(--ec-surface); stroke-width: 2;}
        .ov-fail .ov-cross {fill: none; stroke: #fff; stroke-width: 2.8; stroke-linecap: round; stroke-linejoin: round;}
        .ov-cancel circle {fill: #94a3b8; stroke: var(--ec-surface); stroke-width: 2;}
        .ov-cancel .ov-bar {fill: none; stroke: #fff; stroke-width: 2.8; stroke-linecap: round;}
        .ov-timedout circle {fill: #d97706; stroke: var(--ec-surface); stroke-width: 2;}
        .ov-timedout .ov-clock-face {fill: none; stroke: #fff; stroke-width: 1.6;}
        .ov-timedout .ov-clock-hands {fill: none; stroke: #fff; stroke-width: 1.8; stroke-linecap: round;}
        /* runtime-injected step (a DYNAMIC step added it): a dashed accent border and a ⚡ corner
           badge, subtle so it reads as a mark ON the node rather than a new state. Only the dash is
           set here (last, so it wins over the state rules) — the state keeps its own stroke colour,
           so an injected step still shows red when it failed, green when it completed. --ec-* tokens
           only, so it dresses correctly inside the IDE plugins' dark theme too. */
        .node.ov-injected .node-shape {stroke-dasharray: 3 3 !important;}
        .ov-injected-badge circle {fill: #0d9488; stroke: var(--ec-surface); stroke-width: 1.5;}
        .ov-injected-badge .ov-spark {fill: #fff; stroke: none;}
        /* event triggers on the START node: an amber ⚡ */
        .trigger-badge circle {fill: #f59e0b; stroke: var(--ec-surface); stroke-width: 1.5;}
        .trigger-badge .trigger-spark {fill: #fff; stroke: none;}
        /* step groups: a dashed frame round an open group, one stacked card for a collapsed one */
        .group-box {fill: color-mix(in srgb, var(--ec-primary) 4%, transparent); stroke: var(--ec-text-faint);
                    stroke-width: 1.2; stroke-dasharray: 6 4;}
        .group-label {font-size: 12px; font-weight: 600; fill: var(--ec-text-dim);}
        .group-routes {font-size: 11px; fill: var(--ec-text-faint);}
        .group-head {cursor: pointer;}
        .group-toggle {fill: var(--ec-surface); stroke: var(--ec-border);}
        .group-head:hover .group-toggle {stroke: var(--ec-primary);}
        .group-toggle-mark {font-size: 12px; font-weight: 700; fill: var(--ec-text-dim); pointer-events: none;}
        .group-node .node-shape {fill: var(--ec-surface); stroke: var(--ec-text-faint); stroke-width: 1.5; stroke-dasharray: 6 4;}
        .group-node .group-stack {opacity: .6;}
        .group-count {font-size: 11px; fill: var(--ec-text-faint);}
        .group-node.ov-completed .node-shape {stroke: #16a34a;}
        .group-node.ov-error .node-shape {stroke: #dc2626;}
        .group-node.ov-timeout .node-shape {stroke: #d97706;}
        .group-node.ov-running .node-shape {stroke: var(--ec-primary);}
        /* parts the process hasn't reached yet fade back */
        .node.mon-dim {opacity: .3;}
        /* ...but a PENDING step is not one of them. It has a step execution: the engine has
           scheduled it and a worker is about to take it, which is not the same as a step the run
           may never arrive at — and at .3 the two were the same picture. Lifted to sit between the
           untouched steps and the ones already done, which is where it belongs. */
        .node.mon-dim.ov-pending {opacity: .62;}
        .edge.mon-dim, .comp-edge.mon-dim, .timeout-edge.mon-dim {opacity: .18;}
        .timeout-chip.mon-dim {opacity: .35;}

        /* stopped/waiting heatmap (definition view): --heat is 0–100, set per node. The fill mix is
           capped so even the hottest card keeps its dark title/id legible; the stroke goes fully warm
           to draw the eye to the hot spots. Cold (0) nodes fall back to the plain surface. */
        .node.heat-on .node-shape {
            fill: color-mix(in srgb, #ef4444 calc(var(--heat, 0) * 0.55%), var(--ec-surface)) !important;
            stroke: color-mix(in srgb, #b91c1c calc(var(--heat, 0) * 1%), var(--ec-border)) !important;
            stroke-width: calc(1.4px + var(--heat, 0) * 0.012px) !important;
        }
        .node.heat-on .ov-count circle {fill: #b91c1c;}

        /* diagnostic hover card (monitoring view): "why is this step here?" without opening code */
        .ov-tip {
            position: absolute; z-index: 30; pointer-events: auto;
            min-width: 200px; max-width: 300px;
            background: var(--ec-surface, #fff); color: var(--ec-text, #1e293b);
            border: 1px solid var(--ec-border, #e2e8f0); border-radius: 8px;
            box-shadow: 0 6px 20px rgba(15, 23, 42, .18);
            padding: 8px 10px; font-size: 12px; line-height: 1.45;
        }
        /* exportSvg() reads computed styles: nothing may be mid-transition or mid-animation then */
        :host([exporting]) *, :host([exporting]) *::before {transition: none !important; animation: none !important;}
        .tip-head {display: flex; align-items: center; gap: 6px; margin-bottom: 2px;}
        .tip-sub {font-size: 10.5px; color: var(--ec-text-dim, #64748b); margin-bottom: 4px;
                  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; word-break: break-all;}
        /* name card (any view but monitoring): centred above the node, never a pointer target */
        .name-tip {
            position: absolute; z-index: 30; pointer-events: none;
            transform: translate(-50%, -100%); max-width: 320px; width: max-content;
            background: var(--ec-surface, #fff); color: var(--ec-text, #1e293b);
            border: 1px solid var(--ec-border, #e2e8f0); border-radius: 7px;
            box-shadow: 0 4px 14px rgba(15, 23, 42, .16);
            padding: 5px 9px; font-size: 12px; line-height: 1.4;
            /* a short delay, so sweeping the pointer across the graph does not flash a card per node */
            animation: ec-tip-in .12s ease-out .25s both;
        }
        .name-tip.below {transform: translate(-50%, 0);}
        .name-tip .tip-name {font-weight: 700; overflow-wrap: anywhere;}
        .name-tip .tip-sub {margin-bottom: 0;}
        .name-tip .tip-badge {font-size: 10.5px; color: var(--ec-text-dim, #64748b); overflow-wrap: anywhere;}
        @keyframes ec-tip-in {from {opacity: 0;} to {opacity: 1;}}
        .tip-name {font-weight: 700; font-size: 12.5px;}
        .tip-chip {
            margin-left: auto; font-size: 9.5px; font-weight: 700; text-transform: uppercase;
            letter-spacing: .04em; padding: 1px 6px; border-radius: 9px; color: #fff;
        }
        .tip-running {background: #d97706;}
        .tip-pending {background: #64748b;}
        .tip-completed {background: #16a34a;}
        .tip-error {background: #dc2626;}
        .tip-timeout {background: #d97706;}
        .tip-review_required {background: #d97706;}
        .tip-cancelled {background: #94a3b8;}
        .tip-compensated {background: #dc2626;}
        .tip-undone {background: #f59e0b;}
        /* the first chip is pushed right by margin:auto; a second one sits beside it, not past it */
        .tip-chip ~ .tip-chip {margin-left: 4px;}
        .tip-reason {font-weight: 600; margin-bottom: 4px;}
        .tip-errmsg {color: #dc2626; margin-bottom: 4px; white-space: pre-wrap; word-break: break-word;}
        .tip-row {display: flex; gap: 8px; justify-content: space-between;}
        .tip-k {color: var(--ec-text-dim, #64748b);}
        .tip-v {font-weight: 600; text-align: right; word-break: break-word;}
        .tip-vars {
            margin-top: 5px; padding-top: 5px; border-top: 1px solid var(--ec-border, #e2e8f0);
            max-height: 140px; overflow: auto;
        }

        /* a failing node shakes like an earthquake while its red ping is fresh */
        .node-inner {transform-box: fill-box; transform-origin: center;}
        .node.err .node-inner {animation: ec-shake .5s cubic-bezier(.36,.07,.19,.97) both;}
        @keyframes ec-shake {
            0%, 100% {transform: translate(0, 0) rotate(0);}
            10% {transform: translate(-5px, 1px) rotate(-2.5deg);}
            20% {transform: translate(5px, -1px) rotate(2.5deg);}
            35% {transform: translate(-4px, 1px) rotate(-2deg);}
            50% {transform: translate(4px, -1px) rotate(2deg);}
            65% {transform: translate(-3px, 0) rotate(-1.2deg);}
            80% {transform: translate(2px, 0) rotate(.8deg);}
            92% {transform: translate(-1px, 0) rotate(-.4deg);}
        }

        /* edges */
        .edge {fill: none; stroke: var(--ec-edge); stroke-width: 1.6; stroke-linejoin: round; transition: opacity .2s, stroke .2s, stroke-width .2s;}
        .edge.dim, .edge.focus-dim {opacity: .22;}                   /* not on the active path */
        .edge.active {stroke: var(--ec-primary); stroke-width: 2.4;} /* the path being animated */
        /* the selected connection: thick enough to be obvious that Delete will take THIS */
        .edge.sel, .comp-edge.sel {
            stroke: var(--ec-primary); stroke-width: 3; opacity: 1;
            filter: drop-shadow(0 0 4px color-mix(in srgb, var(--ec-primary) 60%, transparent));
        }
        /* invisible, wide, and the only thing on an edge that takes a pointer */
        .edge-hit {
            fill: none; stroke: transparent; stroke-width: 14; stroke-linejoin: round;
            cursor: pointer; pointer-events: stroke;
        }
        /* compensation associations (BPMN): red dashed */
        .comp-edge {fill: none; stroke: #dc2626; stroke-width: 1.6; stroke-dasharray: 6 5; stroke-linejoin: round; transition: opacity .2s, stroke-width .2s;}
        .comp-edge.dim, .comp-edge.focus-dim {opacity: .18;}
        .comp-edge.active {stroke-width: 2.6;}  /* the error path — stays red, just bolder */
        /* on-timeout routes: amber dash-dot with a clock chip */
        .timeout-edge {fill: none; stroke: #d97706; stroke-width: 1.6; stroke-dasharray: 7 3 1 3; stroke-linejoin: round; transition: opacity .2s, stroke-width .2s;}
        .timeout-edge.dim, .timeout-edge.focus-dim {opacity: .18;}
        .timeout-edge.sel, .timeout-edge.active {stroke-width: 2.6;}
        .timeout-chip text {font-size: 10.5px; fill: #92400e; font-weight: 600;}
        .timeout-chip rect {fill: #fffbeb; stroke: #d97706; stroke-width: 1;}
        .timeout-chip.focus-dim {opacity: .25;}
        /* the single animated token walking the current path */
        .flow-token {fill: var(--ec-primary); pointer-events: none; filter: drop-shadow(0 0 3px var(--ec-primary));}

        /* drawing a new precondition line (ctrl+drag) */
        .link-draft {stroke: var(--ec-primary); stroke-width: 2; stroke-dasharray: 5 4; fill: none; pointer-events: none;}
        .link-draft.comp {stroke: #dc2626; stroke-dasharray: 6 5;}
        .link-draft.timeout {stroke: #d97706; stroke-dasharray: 7 3 1 3;}
        .link-draft.loop {stroke: #7c3aed; stroke-dasharray: 5 4;}
        /* palette link mode: steps that may start the picked relation, and those that may not */
        .canvas.linking, .node.link-allowed {cursor: crosshair;}
        .node.link-denied {cursor: not-allowed; opacity: .4;}
        .link-hint {
            position: absolute; top: .5rem; left: 50%; transform: translateX(-50%); z-index: 6;
            max-width: calc(100% - 2rem); box-sizing: border-box; pointer-events: none;
            padding: .3rem .7rem; border-radius: 6px; font-size: .74rem; line-height: 1.35; text-align: center;
            background: var(--ec-surface); color: var(--ec-text);
            border: 1px solid var(--ec-primary); box-shadow: 0 2px 8px rgba(15, 23, 42, .18);
        }
        .link-hint.below-crumbs {top: 2.8rem;}
        /* Arrowheads filled here (not via context-stroke, which JCEF ignores). */
        marker#ec-arrow > path {fill: var(--ec-edge);}
        marker#ec-arrow-comp > path {fill: #dc2626;}
        marker#ec-arrow-timeout > path {fill: #d97706;}
        marker#ec-arrow-loop > path {fill: #7c3aed;}
        /* loop back-edges: violet dashes with the condition on a chip */
        .loop-edge {fill: none; stroke: #7c3aed; stroke-width: 1.6; stroke-dasharray: 5 4; stroke-linejoin: round; transition: opacity .2s;}
        .loop-edge.mon-dim, .loop-edge.focus-dim {opacity: .25;}
        .loop-chip text {font-size: 10.5px; fill: #5b21b6; font-weight: 600;}
        .loop-chip rect {fill: #f5f3ff; stroke: #7c3aed; stroke-width: 1;}
        .loop-chip.focus-dim {opacity: .25;}
        /* forEach: the card drawn as a stack */
        .node-stack {fill: var(--ec-surface, #fff); stroke-width: 1.2;}
        .mi-badge rect {fill: #f5f3ff; stroke: #7c3aed; stroke-width: 1;}
        .mi-badge text {font-size: 10px; fill: #5b21b6; font-weight: 700;}
        .mi-badge .mi-glyph {font-size: 12px; font-weight: 400;}
        .mi-badge.mi-continue rect {fill: #fdf2f8; stroke: #db2777;}
        .mi-badge.mi-continue text {fill: #9d174d;}
        /* Under a dark host the pastel chips glared as the brightest thing on the board: same hue,
           sunk into the surface, with a light text of that hue. */
        :host([dark]) .mi-badge rect, :host([dark]) .loop-chip rect {fill: color-mix(in srgb, #7c3aed 24%, var(--ec-surface));}
        :host([dark]) .mi-badge text, :host([dark]) .loop-chip text {fill: #c4b5fd;}
        :host([dark]) .mi-badge.mi-continue rect {fill: color-mix(in srgb, #db2777 24%, var(--ec-surface));}
        :host([dark]) .mi-badge.mi-continue text {fill: #f9a8d4;}
        :host([dark]) .timeout-chip rect {fill: color-mix(in srgb, #d97706 22%, var(--ec-surface));}
        :host([dark]) .timeout-chip text {fill: #fcd34d;}
        .priority-chip rect {fill: var(--ec-surface); stroke: var(--ec-border); stroke-width: 1;}
        .priority-chip text {font-size: 9.5px; font-weight: 700; fill: var(--ec-text);}
        .ov-iterations rect {fill: #7c3aed;}
        .ov-iterations text {font-size: 10px; fill: #fff; font-weight: 700;}
        /* An expanded forEach: the frame, the fan of lines, and one card per iteration coloured by
           its state with the same palette as the nodes. */
        .node-expanded {stroke-dasharray: 6 3;}
        .iter-fan {fill: none; stroke: var(--ec-edge); stroke-width: 1.2;}
        .iter-node rect {fill: var(--ec-surface, #fff); stroke: #94a3b8; stroke-width: 1.3;}
        .iter-node text {font-size: 11px; fill: #1e293b; user-select: none;}
        .iter-node .iter-label {font-weight: 600;}
        .iter-node .iter-mark {font-weight: 700;}
        .iter-node .iter-child {fill: var(--ec-primary); font-weight: 700;}
        .iter-node.has-child {cursor: pointer;}
        .iter-node.has-child:hover rect {stroke-width: 2.2;}
        .iter-node.st-completed rect {stroke: #16a34a; fill: #f0fdf4;}
        .iter-node.st-completed .iter-mark {fill: #16a34a;}
        .iter-node.st-error rect, .iter-node.st-timeout rect {stroke: #dc2626; fill: #fef2f2; stroke-width: 1.8;}
        .iter-node.st-error .iter-mark, .iter-node.st-timeout .iter-mark {fill: #dc2626;}
        .iter-node.st-running rect, .iter-node.st-review_required rect {stroke: #d97706; fill: #fffbeb; stroke-dasharray: 6 3;
                                                                     animation: ec-march 1s linear infinite;}
        .iter-node.st-pending rect, .iter-node.st-waiting_on_lock rect {stroke: #64748b; stroke-dasharray: 4 2;
                                                                        animation: ec-march 2.6s linear infinite;}
        .iter-node.st-cancelled rect {stroke: #94a3b8; opacity: .7;}
        .iter-node.st-not_started rect {stroke: #cbd5e1; stroke-dasharray: 2 3;}
        .iter-node.st-not_started text {fill: #94a3b8;}
        :host([dark]) .iter-node rect {fill: var(--ec-surface);}
        :host([dark]) .iter-node .iter-label {fill: var(--ec-text);}
        :host([dark]) .iter-node.st-not_started text {fill: var(--ec-text-faint);}
        @media (prefers-reduced-motion: reduce) {.iter-node rect {animation: none !important;}}
        .iter-more rect {fill: none; stroke: var(--ec-border); stroke-dasharray: 3 3;}
        /* An expanded inline PROCESS body: one lane per run, the body's steps inside it. */
        .body-lane .lane-box {fill: var(--ec-surface, #fff); fill-opacity: .55; stroke: var(--ec-border, #cbd5e1); stroke-width: 1.1;}
        .body-lane.st-completed .lane-box {stroke: #16a34a;}
        .body-lane.st-error .lane-box, .body-lane.st-timeout .lane-box {stroke: #dc2626; stroke-width: 1.8;}
        .body-lane.st-running .lane-box, .body-lane.st-review_required .lane-box {stroke: #d97706;}
        .body-lane.st-cancelled .lane-box {opacity: .7;}
        .body-lane.st-declared .lane-box, .body-lane.st-not_started .lane-box {stroke-dasharray: 4 3;}
        .body-lane .lane-head-hit {fill: transparent;}
        .body-lane.has-child .lane-head {cursor: pointer;}
        .body-lane.has-child .lane-head:hover .lane-head-hit {fill: var(--ec-primary, #2563eb); fill-opacity: .08;}
        .body-lane .lane-title {font-size: 11px; font-weight: 700; fill: var(--ec-text, #1e293b); user-select: none;}
        .body-lane .lane-mark {font-size: 11px; font-weight: 700; fill: var(--ec-text-dim, #475569);}
        .body-lane.st-completed .lane-mark {fill: #16a34a;}
        .body-lane.st-error .lane-mark, .body-lane.st-timeout .lane-mark {fill: #dc2626;}
        .body-lane .iter-child {fill: var(--ec-primary); font-weight: 700; font-size: 11px;}
        .body-edge {fill: none; stroke: var(--ec-edge, #94a3b8); stroke-width: 1.1;}
        .body-arrow {fill: var(--ec-edge, #94a3b8);}
        .body-node text {font-size: 10.5px;}
        .body-node.st-declared rect {stroke: var(--ec-tint); fill: var(--ec-surface, #fff);}
        .iter-more text {font-size: 10.5px; fill: var(--ec-text-dim); font-style: italic;}
        .loop-section {border-top: 1px dashed var(--ec-border, #e2e8f0); padding-top: 6px; margin-top: 4px;}
        .pair {display: flex; gap: 6px;}
        .pair .inp {flex: 1; min-width: 0;}
        .node.link-source .node-shape {stroke: var(--ec-primary) !important;}
        .node.link-target .node-shape {
            stroke: var(--ec-primary) !important; stroke-width: 3 !important; stroke-dasharray: 0 !important;
            filter: drop-shadow(0 0 6px color-mix(in srgb, var(--ec-primary) 70%, transparent));
        }
        .node.link-target {cursor: alias;}

        /* precondition guard chips on edges */
        /* The group ignores the pointer so a chip never steals a click meant for the edge or the
           node underneath it. The chip's own rect does not: with pointer-events none inherited all
           the way down, :hover never fires, which left the expansion below, the title tooltip and
           the help cursor all written, styled, shipped -- and dead. Only the visible rect takes
           events, so the hit area is the chip you are pointing at and nothing larger. */
        .guard {pointer-events: none; transition: opacity .2s;}
        .guard-chip rect {pointer-events: all;}
        .guard.dim, .guard.focus-dim {opacity: .15;}   /* its edge is not in the focus */
        .guard-chip {transform-box: fill-box; transform-origin: center; transition: transform .2s;}
        .guard rect {fill: var(--ec-surface); stroke: var(--ec-border); stroke-width: 1; transition: stroke .2s, stroke-width .2s;}
        .guard text {
            font-size: 10.5px; fill: var(--ec-text-dim);
            font-family: var(--lumo-font-family-monospace, ui-monospace, monospace);
            transition: fill .2s;
        }
        /* halo behind the chip: hidden until the token walks this edge, then it glows */
        .guard rect.guard-halo {fill: var(--ec-primary); stroke: none; opacity: 0; filter: blur(5px); transition: opacity .2s;}
        .guard.active rect.guard-halo {opacity: .38;}

        /* A clipped chip shows its whole expression under the pointer. Both forms are drawn and
           only one is visible at a time, so nothing is measured or reflowed at hover time. */
        .guard-full {opacity: 0; pointer-events: none; transition: opacity .12s;}
        .guard-clipped:hover .guard-chip:not(.guard-full) {opacity: 0;}
        .guard-clipped:hover .guard-full {opacity: 1;}
        /* Opaque while expanded: it is deliberately covering its neighbours, so it must read as
           the thing in front rather than as two chips printed on top of each other. */
        .guard-full rect {fill: var(--ec-surface); stroke: var(--ec-primary); filter: url(#ec-shadow);}
        .guard-clipped {cursor: help;}

        /* the step's place in the run, bottom-left: quieter than the tick beside it, because it
           answers a second question rather than the first one */
        .ov-order circle {fill: var(--ec-surface); stroke: var(--ec-border); stroke-width: 1.5;}
        .ov-order text {
            font-size: 10px; font-weight: 700; fill: var(--ec-text-dim);
            font-family: var(--lumo-font-family-monospace, ui-monospace, monospace);
        }
        .node.ov-active .ov-order circle {stroke: var(--ec-primary);}
        .node.ov-active .ov-order text {fill: var(--ec-primary);}
        .guard.active .guard-chip {transform: scale(1.22);}
        .guard.active .guard-chip rect {stroke: var(--ec-primary); stroke-width: 1.7;}
        .guard.active .guard-chip text {fill: var(--ec-primary); font-weight: 700;}

        /* properties panel */
        .properties {
            /* the width is the component's (propertiesWidth): dragged by .prop-resizer, 360px by default */
            position: relative; width: 360px; flex-shrink: 0; color: var(--ec-text);
            border-left: 1px solid var(--ec-border);
            display: flex; flex-direction: column;
            background: var(--ec-surface);
        }
        /* a pane too narrow to dock it (propertiesPlacement): the panel floats over the canvas, or folds to a tab */
        .properties.overlay {
            position: absolute; top: 0; right: 0; bottom: 0; z-index: 6;
            box-shadow: -6px 0 18px rgba(15, 23, 42, .22);
        }
        .prop-tab {
            position: absolute; top: .6rem; right: 0; z-index: 6; writing-mode: vertical-rl;
            padding: .6rem .3rem; border: 1px solid var(--ec-border); border-right: none; border-radius: 6px 0 0 6px;
            background: var(--ec-surface); color: var(--ec-text); font: inherit; font-size: .75rem; font-weight: 600;
            cursor: pointer; box-shadow: -2px 1px 6px rgba(15, 23, 42, .15);
        }
        .prop-tab:hover {color: var(--ec-primary);}
        .fold-btn {
            background: none; border: none; cursor: pointer; color: var(--ec-text-dim);
            font-size: 1.1rem; padding: .15rem .4rem; border-radius: 5px; line-height: 1;
        }
        .fold-btn:hover {color: var(--ec-text); background: var(--ec-hover);}
        .prop-resizer {
            position: absolute; top: 0; bottom: 0; left: -3px; width: 6px; z-index: 2;
            cursor: col-resize; touch-action: none;
        }
        .prop-resizer:hover, .prop-resizer.dragging {background: var(--ec-primary); opacity: .45;}
        .prop-header {
            display: flex; align-items: center; gap: .4rem;
            padding: .6rem .75rem; font-size: .85rem; font-weight: 600;
            border-bottom: 1px solid var(--ec-border);
        }
        .prop-header span {flex: 1;}
        /* Both were thin glyphs floating in the header and read as decoration; sized up and given
           a hover surface so they read as the buttons they are. */
        .link-guard {margin: .1rem 0 .35rem 1.35rem; width: calc(100% - 1.35rem); font-size: .72rem;}
        .del-btn, .close-btn {
            background: none; border: none; cursor: pointer; color: var(--ec-text-dim);
            font-size: 1.05rem; padding: .15rem .4rem; border-radius: 5px; line-height: 1;
        }
        .close-btn:hover {color: var(--ec-text);}
        .del-btn:hover {color: #dc2626;}
        .del-btn:hover {background: #fee2e2;}
        .close-btn:hover {background: #f1f5f9;}
        .prop-body {flex: 1; overflow-y: auto; padding: .75rem; display: flex; flex-direction: column; gap: .6rem;}

        /* fields */
        .field {display: flex; flex-direction: column; gap: .2rem;}
        .field.row {flex-direction: row; align-items: center; gap: .5rem;}
        .field-label {font-size: .75rem; color: var(--ec-text-dim); font-weight: 500;}
        .inp {
            width: 100%; box-sizing: border-box;
            padding: .3rem .5rem; border: 1px solid var(--ec-border); border-radius: 6px;
            font-size: .82rem; color: var(--ec-text); background: var(--ec-surface);
            outline: none; font-family: inherit; transition: border-color .15s;
        }
        .inp:focus {border-color: var(--ec-primary);}
        textarea.inp {resize: vertical;}
        input[readonly].inp {background: var(--ec-hover); color: var(--ec-text-faint);}
        .advanced {border-top: 1px solid var(--ec-border); padding-top: .5rem;}
        .advanced > summary {cursor: pointer; user-select: none;}
        .advanced-body {display: flex; flex-direction: column; gap: .6rem; margin-top: .5rem;}

        /* precondition checklist */
        .checklist {
            display: flex; flex-direction: column; gap: .15rem;
            max-height: 140px; overflow-y: auto;
            border: 1px solid var(--ec-border); border-radius: 6px; padding: .35rem .5rem;
            background: var(--ec-surface);
        }
        .check {display: flex; align-items: center; gap: .4rem; font-size: .8rem; color: var(--ec-text);}
        .check input {margin: 0;}
        .check em {color: var(--ec-text-faint); font-style: normal;}
        .check-empty {font-size: .78rem; color: var(--ec-text-faint);}
        .body-crumbs {
            position: absolute; top: 8px; left: 8px; z-index: 4; display: flex; align-items: center; gap: 4px;
            padding: 3px 6px; border-radius: 8px; background: var(--ec-surface); border: 1px solid var(--ec-border);
            font-size: .8rem; color: var(--ec-text); box-shadow: 0 1px 3px rgba(0,0,0,.08);
        }
        .body-crumbs .crumb {background: none; border: none; padding: 2px 4px; cursor: pointer; color: var(--ec-primary); font: inherit;}
        .body-crumbs .crumb:hover {text-decoration: underline;}
        .body-crumbs .crumb.current {color: var(--ec-text); cursor: default;}
        .body-crumbs .crumb em {color: var(--ec-text-faint); font-style: normal;}
        .body-crumbs .crumb-sep {color: var(--ec-text-faint);}
        .body-crumbs .crumb-back {margin-left: 6px;}
        .field-problem {font-size: .75rem; color: var(--ec-danger); margin: -2px 0 6px;}
        .map-table {display: flex; flex-direction: column; gap: .45rem;}
        .map-row {display: flex; flex-wrap: wrap; align-items: center; gap: .25rem .35rem;}
        /* a name or value never shrinks below a few characters: the row wraps instead of cutting it off */
        .map-row .inp {flex: 1; min-width: 5.5rem;}
        /* The value a mapping writes gets the panel's whole width, on a line of its own under its name. */
        .map-row .map-value {flex: 1 1 100%; order: 3;}
        .map-row.unknown .map-name {color: var(--ec-danger); text-decoration: line-through dotted;}
        .map-name {flex: 1; font-size: .75rem; color: var(--ec-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap;}
        .map-key {flex: 1 !important;}
        .map-type {margin-left: .3rem; font-size: .65rem; color: var(--ec-text-faint);}
        .map-arrow {font-size: .75rem; color: var(--ec-text-faint);}
        .req {color: var(--ec-danger); margin-left: 1px;}
        .map-help {font-size: .7rem; color: var(--ec-text-faint);}
        .var-pick, .map-del {font: inherit; font-size: .7rem; padding: 1px 3px; border: 1px solid var(--ec-border, #ccc);
            border-radius: 4px; background: var(--ec-surface, transparent); color: var(--ec-text-dim); cursor: pointer; max-width: 5rem;}
    `];
}

declare global {
    interface HTMLElementTagNameMap {
        "mateu-workflow-elk": MateuWorkflowElk;
    }
}
