import * as http from "node:http";
import * as https from "node:https";
import type { TryPollRequest, TryStepRequest, TryStepResult } from "./trySteps";
import { DEFINITION_ID, type Deployed } from "./deploy";

/** OAuth2 client credentials: the extension gets (and caches) an access token from the token endpoint. */
export interface OAuth2ClientCredentials { tokenUri: string; clientId: string; clientSecret: string; scope?: string; }
export interface EngineCredentials { authorization?: string; apiKey?: string; oauth2?: OAuth2ClientCredentials; }

/** A deployment the engine refused as invalid (400): its validation problems, one per entry. */
export class DeploymentRejected extends Error {
  constructor(message: string, public readonly problems: string[]) { super(message); this.name = "DeploymentRejected"; }
}

const tokens = new Map<string, { token: string; expiresAt: number }>();

/** Forgets cached OAuth2 tokens (when the configuration changes). */
export function forgetTokens(): void { tokens.clear(); }

function isLoopback(url: URL): boolean { return ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname); }

/** A client-credentials access token, cached until 30 s before it expires. */
export async function clientCredentialsToken(oauth2: OAuth2ClientCredentials, now: () => number = Date.now): Promise<string> {
  const key = `${oauth2.tokenUri}|${oauth2.clientId}|${oauth2.scope ?? ""}`;
  const cached = tokens.get(key);
  if (cached && now() < cached.expiresAt - 30_000) return cached.token;
  const url = new URL(oauth2.tokenUri);
  if (url.protocol !== "https:" && !(url.protocol === "http:" && isLoopback(url))) {
    throw new EngineError("The OAuth2 token endpoint must use HTTPS (plain HTTP only on localhost).");
  }
  const form = new URLSearchParams({ grant_type: "client_credentials" });
  if (oauth2.scope) form.set("scope", oauth2.scope);
  const data = Buffer.from(form.toString(), "utf8");
  const basic = Buffer.from(`${encodeURIComponent(oauth2.clientId)}:${encodeURIComponent(oauth2.clientSecret)}`, "utf8").toString("base64");
  const body = await new Promise<{ status: number; text: string }>((resolve, reject) => {
    const request = (url.protocol === "https:" ? https : http).request(url, { method: "POST", headers: {
      "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json", Authorization: `Basic ${basic}`,
      "Content-Length": String(data.length) } }, response => {
      const chunks: Buffer[] = [];
      response.on("data", (c: Buffer) => chunks.push(c));
      response.on("end", () => resolve({ status: response.statusCode ?? 0, text: Buffer.concat(chunks).toString("utf8") }));
      response.on("error", () => reject(new EngineError("The OAuth2 token endpoint connection was interrupted.")));
    });
    request.setTimeout(20_000, () => { request.destroy(); reject(new EngineError("The OAuth2 token endpoint did not answer.")); });
    request.on("error", () => reject(new EngineError(`Cannot reach the OAuth2 token endpoint ${url.origin}.`)));
    request.end(data);
  });
  let json: any;
  try { json = JSON.parse(body.text); } catch { /* reported below */ }
  if (body.status < 200 || body.status >= 300) {
    throw new EngineError(`The OAuth2 server refused the token request: ${json?.error_description ?? json?.error ?? `HTTP ${body.status}`}`);
  }
  const token = json?.access_token;
  if (typeof token !== "string" || !token || /[\r\n]/.test(token)) throw new EngineError("The OAuth2 server returned no valid access_token.");
  const expiresIn = Number.isFinite(json?.expires_in) && json.expires_in > 0 ? json.expires_in : 300;
  tokens.set(key, { token, expiresAt: now() + expiresIn * 1000 });
  return token;
}
export interface ProcessView {
  id: string; definitionId: string; definitionVersion: number; name: string; status: string;
  variables: Record<string, string>; continuedFrom?: string | null; continuedAs?: string | null;
  created?: string; started?: string; finished?: string;
}
export interface StepView {
  id: string; stepId: string; status: string; attemptCount: number; workerId?: string;
  iteration: number; itemIndex?: number; parentExecutionId?: string; superseded?: boolean;
  startedAt?: string; finishedAt?: string; deadlineAt?: string;
  agent?: { invocationId: string; underReview: boolean; holdReason?: string; lastStateSequence?: number };
}
export interface GraphView {
  process: ProcessView; testRun: boolean; parentProcessId?: string | null;
  definition: { id?: string; name?: string; steps: Array<{ id: string; name?: string; type: string }>; [key: string]: unknown };
  overlay: Record<string, unknown>; steps: StepView[];
}
export interface ChildView {
  id: string; parentStepExecutionId: string; stepId: string; itemIndex?: number | null; iteration: number;
  definitionId: string; definitionVersion: number; name: string; status: string;
  continuedFrom?: string | null; continuedAs?: string | null;
}
export interface ChildrenPage { content: ChildView[]; page: number; size: number; totalElements: number; totalPages: number; }
export interface LogEntry { timestamp?: string; stepExecutionId?: string; type: string; message: string; workerId?: string; }
export interface TestRunRequest { runId: string; definition: Record<string, unknown>; variables: Record<string, unknown>;
  /** The openapi:/asyncapi: documents the definition refers to, read next to its file, by reference. */
  specs?: Record<string, string>; }

export class EngineError extends Error {
  constructor(message: string, public readonly status?: number) { super(message); this.name = "EngineError"; }
}

export function engineEndpoint(value: string): URL {
  let endpoint: URL;
  try { endpoint = new URL(value); } catch { throw new Error("Enter a full HTTP(S) test engine URL."); }
  if (!["https:", "http:"].includes(endpoint.protocol) || endpoint.username || endpoint.password || endpoint.hash || endpoint.search) {
    throw new Error("Use an HTTP(S) engine URL without credentials, query parameters or a fragment.");
  }
  endpoint.pathname = endpoint.pathname.replace(/\/workflow\/api\/?$/, "").replace(/\/+$/, "") + "/";
  return endpoint;
}

export function processId(value: unknown): string {
  if (typeof value !== "string" || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,254}$/.test(value)) {
    throw new Error("Invalid execution identifier.");
  }
  return value;
}

/** Extension-host transport. A webview can never choose a URL, header or HTTP method. */
export class EngineClient {
  readonly endpoint: URL;
  constructor(value: string, private readonly credentials: EngineCredentials = {},
              private readonly limits: { timeoutMs?: number; maxBytes?: number } = {}) {
    this.endpoint = engineEndpoint(value);
    const loopback = isLoopback(this.endpoint);
    if ((credentials.authorization || credentials.apiKey || credentials.oauth2) && this.endpoint.protocol !== "https:" && !loopback) {
      throw new Error("Engine authentication requires HTTPS, except on localhost.");
    }
    if ([credentials.authorization, credentials.apiKey].some(value => value && /[\r\n]/.test(value))) throw new Error("Invalid engine credential.");
  }

  async start(request: TestRunRequest, signal?: AbortSignal): Promise<ProcessView> {
    const result = await this.request<ProcessView>("POST", "test-runs", request, signal);
    if (processId(result?.id) !== request.runId) throw new EngineError("The engine returned another execution identifier.");
    return result;
  }
  async cancel(id: string, signal?: AbortSignal): Promise<void> {
    processId(id);
    const result = await this.request<{ processId: string; command: string }>("POST", `processes/${encodeURIComponent(id)}/cancel`, undefined, signal);
    if (result?.processId !== id || result?.command !== "cancel") throw new EngineError("The engine returned an invalid cancellation acknowledgement.");
  }
  async graph(id: string, signal?: AbortSignal): Promise<GraphView> {
    const graph = await this.request<GraphView>("GET", `processes/${encodeURIComponent(processId(id))}/graph`, undefined, signal);
    if (graph?.process?.id !== id || !Array.isArray(graph?.definition?.steps) || !Array.isArray(graph?.steps)) {
      throw new EngineError("The engine returned an invalid execution graph.");
    }
    for (const link of [graph.process.continuedAs, graph.process.continuedFrom, graph.parentProcessId]) if (link) processId(link);
    return graph;
  }
  async children(id: string, page: number, stepId?: string, signal?: AbortSignal): Promise<ChildrenPage> {
    if (!Number.isInteger(page) || page < 0) throw new Error("Invalid child page.");
    const query = `?page=${page}&size=20` + (stepId ? `&stepId=${encodeURIComponent(stepId)}` : "");
    const result = await this.request<ChildrenPage>("GET", `processes/${encodeURIComponent(processId(id))}/children${query}`, undefined, signal);
    if (!Array.isArray(result?.content) || !Number.isInteger(result.totalPages) || result.totalPages < 0 || result.content.length > 100) {
      throw new EngineError("The engine returned an invalid child-process page.");
    }
    for (const child of result.content) processId(child.id);
    return result;
  }
  async logs(id: string, signal?: AbortSignal): Promise<LogEntry[]> {
    const result = await this.request<LogEntry[]>("GET", `processes/${encodeURIComponent(processId(id))}/logs`, undefined, signal);
    if (!Array.isArray(result)) throw new EngineError("The engine returned invalid execution logs.");
    return result;
  }

  /**
   * POST /workflow/api/try/step — render or execute one step outside any process; or, for a polling trigger's
   * request (it names a `triggerId`), POST /workflow/api/try/poll — its call, starting nothing.
   */
  async tryStep(request: TryStepRequest | TryPollRequest, signal?: AbortSignal): Promise<TryStepResult> {
    const poll = "triggerId" in request;
    const result = await this.request<TryStepResult>("POST", poll ? "try/poll" : "try/step", request, signal);
    if (typeof result?.outcome !== "string" || result.stepId !== (poll ? request.triggerId : request.stepId)) {
      throw new EngineError("The engine returned an invalid try result.");
    }
    return result;
  }

  /**
   * PUT /workflow/api/definitions/{id} — deploys the document's text as written; the engine validates and
   * versions it as an import would. Rejects with {@link DeploymentRejected} (its problems) when it is invalid.
   */
  async deploy(id: string, document: string, signal?: AbortSignal): Promise<Deployed> {
    if (!DEFINITION_ID.test(id)) throw new Error(`Invalid definition id '${id}'.`);
    const result = await this.request<Deployed>("PUT", `definitions/${id}`, undefined, signal,
      { contentType: "application/yaml; charset=utf-8", text: document });
    if (typeof result?.version !== "number" || result.id !== id) throw new EngineError("The engine returned an invalid deployment result.");
    return result;
  }

  /**
   * POST /workflow/api/asyncapi — the AsyncAPI 3.0 document of a definition as written (its asyncapi/openapi
   * references resolved against `specs`, as on import). Nothing is deployed.
   */
  async exportAsyncApi(definition: unknown, specs: Record<string, string>, signal?: AbortSignal): Promise<Record<string, unknown>> {
    if (!definition || typeof definition !== "object" || Array.isArray(definition)) throw new Error("The workflow must be a YAML or JSON object.");
    const result = await this.request<Record<string, unknown>>("POST", "asyncapi", { definition, specs }, signal);
    if (typeof result?.asyncapi !== "string" || !result.asyncapi.startsWith("3.")) throw new EngineError("The engine did not return an AsyncAPI 3 document.");
    return result;
  }

  private async authorization(): Promise<string | undefined> {
    if (this.credentials.oauth2) return `Bearer ${await clientCredentialsToken(this.credentials.oauth2)}`;
    return this.credentials.authorization;
  }

  private async request<T>(method: "GET" | "POST" | "PUT", path: string, body?: unknown, signal?: AbortSignal,
                           raw?: { contentType: string; text: string }): Promise<T> {
    const endpoint = new URL(`workflow/api/${path}`, this.endpoint);
    const data = raw ? Buffer.from(raw.text, "utf8") : body === undefined ? undefined : Buffer.from(JSON.stringify(body), "utf8");
    if (data && data.length > (this.limits.maxBytes ?? 4_194_304)) throw new EngineError("Test input is too large.");
    const authorization = await this.authorization();
    const deployment = path.startsWith("definitions/") && method === "PUT";
    return new Promise((resolve, reject) => {
      if (signal?.aborted) { reject(new EngineError("Request cancelled.")); return; }
      const headers: Record<string, string> = { Accept: "application/json" };
      if (authorization) headers.Authorization = authorization;
      if (this.credentials.apiKey) headers["X-Api-Key"] = this.credentials.apiKey;
      if (data) { headers["Content-Type"] = raw?.contentType ?? "application/json"; headers["Content-Length"] = String(data.length); }
      let settled = false;
      let timer: ReturnType<typeof setTimeout> | undefined;
      const finish = (error?: Error, result?: T) => {
        if (settled) return;
        settled = true;
        if (timer) clearTimeout(timer);
        signal?.removeEventListener("abort", abort);
        if (error) reject(error); else resolve(result as T);
      };
      const request = (endpoint.protocol === "https:" ? https : http).request(endpoint, { method, headers }, response => {
        const status = response.statusCode ?? 0;
        if (status >= 300 && status < 400) {
          finish(new EngineError("Engine redirects are not followed. Configure the final engine URL.", status));
          response.destroy(); return;
        }
        const chunks: Buffer[] = [];
        let bytes = 0;
        response.on("data", (chunk: Buffer) => {
          bytes += chunk.length;
          if (bytes > (this.limits.maxBytes ?? 4_194_304)) {
            finish(new EngineError("Engine response is too large. Open the engine console for the complete history."));
            response.destroy(); request.destroy(); return;
          }
          chunks.push(chunk);
        });
        response.on("error", () => finish(new EngineError("The engine connection was interrupted.")));
        response.on("end", () => {
          let result: any;
          try { result = JSON.parse(Buffer.concat(chunks).toString("utf8")); } catch { /* non-JSON errors remain generic */ }
          if (deployment && status === 400) {
            const detail = typeof result?.detail === "string" ? result.detail : "The engine refused the definition.";
            finish(new DeploymentRejected(detail, Array.isArray(result?.problems) ? result.problems.map(String) : [detail]));
          } else if (deployment && status === 404) {
            finish(new EngineError("The engine has no deployment API: update it and set workflow.deployment.enabled=true.", status));
          } else if (deployment && status === 401) {
            finish(new EngineError("The engine refused the credentials. Check them with EventConductor: Configure Test Engine (an API key, HTTP Basic or OAuth2).", status));
          } else if (deployment && status === 403) {
            finish(new EngineError(typeof result?.detail === "string" ? result.detail
              : "Not allowed to deploy: the connection's identity needs workflow.deployment.required-roles / required-scopes.", status));
          } else if (status === 403 && path === "test-runs") {
            finish(new EngineError("The engine refused the test run. The connection's identity needs a role listed in workflow.test-runs.required-roles.", status));
          } else if (status === 403 && (path === "try/step" || path === "try/poll")) {
            finish(new EngineError(typeof result?.detail === "string" ? result.detail
              : "The engine refused the try. The connection's identity needs a role listed in workflow.try.required-roles.", status));
          } else if (status === 404 && (path === "try/step" || path === "try/poll")) {
            finish(new EngineError("Trying a step is unavailable. Update the engine and enable workflow.try.enabled=true on a development engine.", status));
          } else if (status === 404 && path === "asyncapi") {
            finish(new EngineError("The engine has no AsyncAPI export: update it to EventConductor 2.49 or later.", status));
          } else if (status === 429) {
            finish(new EngineError(typeof result?.detail === "string" ? result.detail : "Too many requests: wait a minute and try again.", status));
          } else if (status === 401 || status === 403) {
            finish(new EngineError("Engine access denied. Check the connection credentials and workflow permissions.", status));
          } else if (status === 404 && path === "test-runs") {
            finish(new EngineError("Test runs are unavailable. Update the engine and enable workflow.test-runs.enabled=true.", status));
          } else if (status < 200 || status >= 300) {
            finish(new EngineError(typeof result?.detail === "string" ? result.detail : `Engine request failed (HTTP ${status}).`, status));
          } else if (result === undefined) {
            finish(new EngineError("The engine did not return JSON."));
          } else { finish(undefined, result as T); }
        });
      });
      const abort = () => { finish(new EngineError("Request cancelled.")); request.destroy(); };
      signal?.addEventListener("abort", abort, { once: true });
      timer = setTimeout(() => { finish(new EngineError("Engine request timed out. The execution may still be running.")); request.destroy(); }, this.limits.timeoutMs ?? 15_000);
      request.on("error", () => finish(new EngineError("Cannot reach the test engine. Check its address and availability.")));
      request.end(data);
    });
  }
}
