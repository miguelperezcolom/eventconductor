/** The process variables as the engine holds them: text (parse JSON yourself when a value is structured). */
export type Variables = Record<string, string | null>;

/** What a handler returns: the output variables. Text is stored as it is, anything else as JSON. */
export type Output = Record<string, unknown>;

export interface Task {
  readonly id: string;
  readonly processId: string;
  readonly workflowDefinitionId: string | null;
  readonly stepId: string;
  readonly taskId: string | null;
  readonly topic: string;
  readonly variables: Variables;
  readonly attempt: number | null;
  readonly delivery: number;
  readonly leaseToken: string;
  readonly deadline: string | null;
  /** Aborted when the engine cancels the task or hands it to another worker. */
  readonly signal: AbortSignal;
  readonly cancelled: boolean;
  cancel(): void;
  /** DYNAMIC steps only: add steps to the running process. */
  inject(steps: unknown[]): Promise<unknown>;
}

export type Handler = (task: Task) => Output | void | Promise<Output | void>;

export class ApiError extends Error {
  readonly status: number;
  readonly reason: string | null;
  readonly detail: string;
  readonly retryable: boolean;
  constructor(status: number, reason: string | null, detail: string);
}

export class TaskError extends Error {
  readonly code: string;
  readonly retryable: boolean;
  constructor(code: string, message?: string | null, options?: { retryable?: boolean });
}

export interface ActivateOptions {
  maxTasks?: number;
  leaseMs?: number;
  waitMs?: number;
  signal?: AbortSignal;
}

/** The parts of EngineClient a Worker calls: pass a fake one in tests. */
export interface WorkerClient {
  activate(workerId: string, topics: Iterable<string>, options?: ActivateOptions): Promise<Array<Record<string, unknown>>>;
  complete(taskId: string, leaseToken: string, attempt: number | null, variables?: Output): Promise<unknown>;
  fail(taskId: string, leaseToken: string, attempt: number | null, code: string, message?: string | null, retryable?: boolean): Promise<unknown>;
  heartbeat(taskId: string, leaseToken: string, extendMs: number): Promise<{ cancelled?: boolean } | null>;
  inject(taskId: string, leaseToken: string, attempt: number | null, steps: unknown[]): Promise<unknown>;
}

export class EngineClient implements WorkerClient {
  constructor(baseUrl: string, apiKey?: string | null, options?: { timeoutMs?: number });
  activate(workerId: string, topics: Iterable<string>, options?: ActivateOptions): Promise<Array<Record<string, unknown>>>;
  complete(taskId: string, leaseToken: string, attempt: number | null, variables?: Output): Promise<unknown>;
  fail(taskId: string, leaseToken: string, attempt: number | null, code: string, message?: string | null, retryable?: boolean): Promise<unknown>;
  heartbeat(taskId: string, leaseToken: string, extendMs: number): Promise<{ cancelled?: boolean } | null>;
  inject(taskId: string, leaseToken: string, attempt: number | null, steps: unknown[]): Promise<unknown>;
}

export interface WorkerOptions {
  url?: string;
  apiKey?: string | null;
  workerId?: string;
  concurrency?: number;
  leaseMs?: number;
  waitMs?: number;
  maxReplyAttempts?: number;
  client?: WorkerClient;
  logger?: Pick<Console, "info" | "warn" | "error">;
}

export class Worker {
  readonly client: WorkerClient;
  readonly workerId: string;
  constructor(options?: WorkerOptions);
  handle(topic: string, handler: Handler): this;
  start(): this;
  run(): Promise<void>;
  stop(graceMs?: number): Promise<void>;
}
