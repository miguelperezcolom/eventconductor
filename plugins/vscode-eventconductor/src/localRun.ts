/**
 * Running a workflow locally, like a `main` — the pure half (no `vscode` import, so the test suite runs it under
 * plain Node): where the runner jar comes from, the Java to start it with, its command line, and the line it
 * prints when its debug adapter listens. The editor half (debug configuration, adapter descriptor, commands,
 * breakpoints on the graph) is in localDebug.ts.
 *
 * The jar is the engine release's `eventconductor-runner-<version>.jar` (modules/workflow-runner), checked against
 * the `.sha256` published next to it and cached per version — as the IntelliJ plugin's local engine does with the
 * dev engine jar. A jar set in `eventconductor.localRunner.jar` wins: for development of the engine itself, for
 * working offline, and for versions released before the runner was attached.
 */
import { ChildProcess, spawn } from "child_process";
import { createHash } from "crypto";
import * as fs from "fs";
import * as https from "https";
import * as path from "path";

export const RUNNER_RELEASES = "https://github.com/miguelperezcolom/eventconductor/releases/download";
/**
 * The engine release whose runner is downloaded when `eventconductor.localRunner.version` is empty. The runner is
 * attached to releases from this one on; keep it on a release that has the asset.
 */
export const DEFAULT_RUNNER_VERSION = "2.58.3";

const VERSION = /^[0-9]+\.[0-9]+\.[0-9]+([.-][A-Za-z0-9.]+)?$/;

/** A release version, with or without its `v`; throws for anything else (it ends up in a URL and a path). */
export function runnerVersion(value: string | undefined): string {
  const version = (value ?? "").trim().replace(/^v/, "") || DEFAULT_RUNNER_VERSION;
  if (!VERSION.test(version)) throw new Error(`Not an engine version: '${value}'.`);
  return version;
}

export function runnerFileName(version: string): string {
  return `eventconductor-runner-${runnerVersion(version)}.jar`;
}

export function runnerUrl(version: string): string {
  return `${RUNNER_RELEASES}/v${runnerVersion(version)}/${runnerFileName(version)}`;
}

export function cachedRunner(cacheRoot: string, version: string): string {
  return path.join(cacheRoot, runnerVersion(version), runnerFileName(version));
}

/** The hex digest out of a `.sha256` file: either the bare digest or `sha256sum` output. */
export function parseSha256(text: string): string {
  const digest = text.trim().split(/\s+/)[0]?.toLowerCase() ?? "";
  if (!/^[0-9a-f]{64}$/.test(digest)) throw new Error("The runner's .sha256 file holds no SHA-256 digest.");
  return digest;
}

export function sha256(file: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const hash = createHash("sha256");
    fs.createReadStream(file).on("error", reject).on("data", chunk => hash.update(chunk)).on("end", () => resolve(hash.digest("hex")));
  });
}

/** A download that found nothing at its URL (HTTP 404). */
export class NotFoundError extends Error {
  constructor(readonly url: string) {
    super(`Not found: ${url}`);
  }
}

/** Downloads a file, or reads a small text resource. Both reject with {@link NotFoundError} on a 404. */
export interface Downloader {
  toFile(url: string, target: string): Promise<void>;
  text(url: string): Promise<string>;
}

export interface RunnerJarRequest {
  /** `eventconductor.localRunner.jar`: a jar to use instead of downloading. */
  override?: string;
  /** `eventconductor.localRunner.version`: empty for {@link DEFAULT_RUNNER_VERSION}. */
  version?: string;
  /** Where downloaded runners are kept, one directory per version (the extension's global storage). */
  cacheRoot: string;
  downloader: Downloader;
}

/**
 * The jar to run: the override when set (it must exist), else the cached copy of the version, else a download
 * that only becomes the cached copy once its digest matches the published one. A release without the runner
 * (404) says what to set instead.
 */
export async function resolveRunnerJar(request: RunnerJarRequest): Promise<string> {
  const override = request.override?.trim();
  if (override) {
    if (!isFile(override)) {
      throw new Error(`The runner jar set in eventconductor.localRunner.jar does not exist: ${override}`);
    }
    return override;
  }
  const version = runnerVersion(request.version);
  const jar = cachedRunner(request.cacheRoot, version);
  if (isFile(jar)) return jar;
  let expected: string;
  try {
    expected = parseSha256(await request.downloader.text(runnerUrl(version) + ".sha256"));
  } catch (error) {
    if (error instanceof NotFoundError) throw notPublished(version);
    throw error;
  }
  fs.mkdirSync(path.dirname(jar), { recursive: true });
  const partial = jar + ".part";
  try {
    try {
      await request.downloader.toFile(runnerUrl(version), partial);
    } catch (error) {
      if (error instanceof NotFoundError) throw notPublished(version);
      throw error;
    }
    const actual = await sha256(partial);
    if (actual !== expected) {
      throw new Error(`The downloaded runner does not match its published SHA-256 (expected ${expected}, got ${actual}). Nothing was run.`);
    }
    fs.renameSync(partial, jar);
  } finally {
    fs.rmSync(partial, { force: true });
  }
  return jar;
}

function notPublished(version: string): Error {
  return new Error(
    `EventConductor ${version} has no runner jar (${runnerFileName(version)} is attached to engine releases from ` +
    `${DEFAULT_RUNNER_VERSION} on). Set eventconductor.localRunner.jar to a runner jar — build one with ` +
    "`mvn -pl modules/workflow-runner -am install`, it is modules/workflow-runner/target/workflow-runner-<version>-exec.jar — " +
    "or eventconductor.localRunner.version to a release that has it.");
}

function isFile(file: string): boolean {
  try { return fs.statSync(file).isFile(); } catch { return false; }
}

/** Downloads over HTTPS, following GitHub's redirects to its asset storage. */
export function httpsDownloader(userAgent = "eventconductor-vscode"): Downloader {
  const get = (url: string, redirects = 0): Promise<import("http").IncomingMessage> => new Promise((resolve, reject) => {
    const request = https.get(url, { headers: { "User-Agent": userAgent, Accept: "application/octet-stream" } }, response => {
      const status = response.statusCode ?? 0;
      const location = response.headers.location;
      if (status >= 300 && status < 400 && location) {
        response.resume();
        if (redirects >= 5) { reject(new Error(`Too many redirects downloading ${url}`)); return; }
        resolve(get(new URL(location, url).href, redirects + 1));
      } else if (status === 404) {
        response.resume();
        reject(new NotFoundError(url));
      } else if (status !== 200) {
        response.resume();
        reject(new Error(`Downloading ${url} failed: HTTP ${status}`));
      } else {
        resolve(response);
      }
    });
    request.setTimeout(60_000, () => request.destroy(new Error(`Downloading ${url} timed out`)));
    request.on("error", reject);
  });
  return {
    async text(url) {
      const response = await get(url);
      const chunks: Buffer[] = [];
      for await (const chunk of response) chunks.push(chunk as Buffer);
      return Buffer.concat(chunks).toString("utf8");
    },
    async toFile(url, target) {
      const response = await get(url);
      await new Promise<void>((resolve, reject) => {
        const out = fs.createWriteStream(target);
        response.on("error", reject);
        out.on("error", reject);
        out.on("finish", () => resolve());
        response.pipe(out);
      });
    },
  };
}

/**
 * The `java` to start the runner with: the launch configuration's `java`, else `eventconductor.localRunner.java`,
 * else `$JAVA_HOME/bin/java`, else `java` on the PATH.
 */
export function resolveJava(options: { configured?: string; setting?: string; javaHome?: string; platform?: string }): string {
  const configured = options.configured?.trim() || options.setting?.trim();
  if (configured) return configured;
  const home = options.javaHome?.trim();
  const exe = (options.platform ?? process.platform) === "win32" ? "java.exe" : "java";
  if (home) return path.join(home, "bin", exe);
  return exe;
}

/** The launch attributes of an `eventconductor` debug configuration (package.json `contributes.debuggers`). */
export interface LocalRunConfiguration {
  /** The definition file to run. */
  program: string;
  /** Start variables (an object), sent as `--variables <json>`. */
  variables?: Record<string, unknown>;
  /** Start variables from a JSON or YAML file (`--variables-file`). */
  variablesFile?: string;
  /** A test-kit scenario, `<file>[#name]` (`--scenario`). */
  scenario?: string;
  /** Stub-or-fail HTTP_CALL / LLM_CALL / AGENT (`--offline`). */
  offline?: boolean;
  /** Wall-clock limit: an ISO-8601 duration (`PT2M`) or a number of seconds (`--timeout`). */
  timeout?: string | number;
  /** A Spring properties or YAML file (`--config`); the runner skips a missing one. */
  config?: string;
  /** More runner arguments, appended as given. */
  args?: string[];
  /** JVM arguments, before `-jar`. */
  vmArgs?: string[];
  /** The `java` executable. */
  java?: string;
  /** The working directory. */
  cwd?: string;
}

/** `--timeout`'s ISO-8601 duration from the configuration's value. */
export function timeoutArgument(value: string | number): string {
  if (typeof value === "number") {
    if (!Number.isFinite(value) || value <= 0) throw new Error(`timeout must be a positive number of seconds, not ${value}.`);
    return `PT${value}S`;
  }
  const text = value.trim();
  if (/^[0-9]+(\.[0-9]+)?$/.test(text)) return `PT${text}S`;
  if (!/^P/i.test(text)) throw new Error(`timeout is an ISO-8601 duration such as PT2M (or a number of seconds), not '${value}'.`);
  return text.toUpperCase();
}

/**
 * The runner's command line for a debug session: `java [vmArgs] -jar <jar> <program> [options] [args] --debug 0`.
 * Always with `--debug`, Run Without Debugging included: the runner is the debug adapter, and a `noDebug` launch
 * makes it a plain run that still mirrors its console over DAP (DEBUG-PROTOCOL.md).
 */
export function runnerCommand(configuration: LocalRunConfiguration, java: string, jar: string): { command: string; args: string[] } {
  if (!configuration.program) throw new Error("The launch configuration names no program (the workflow definition to run).");
  const args = [...(configuration.vmArgs ?? []), "-jar", jar, configuration.program];
  if (configuration.variables !== undefined && configuration.variables !== null) {
    if (typeof configuration.variables !== "object" || Array.isArray(configuration.variables)) {
      throw new Error("variables must be an object of start variables.");
    }
    args.push("--variables", JSON.stringify(configuration.variables));
  }
  if (configuration.variablesFile) args.push("--variables-file", configuration.variablesFile);
  if (configuration.scenario) args.push("--scenario", configuration.scenario);
  if (configuration.offline) args.push("--offline");
  if (configuration.timeout !== undefined && configuration.timeout !== null && configuration.timeout !== "") {
    args.push("--timeout", timeoutArgument(configuration.timeout));
  }
  if (configuration.config) args.push("--config", configuration.config);
  args.push(...(configuration.args ?? []));
  args.push("--debug", "0");
  return { command: java, args };
}

/** How long the runner may take to print its listening line (it is the first thing it does, before Spring boots). */
const LISTEN_TIMEOUT_MS = 60_000;

const LISTENING = /^EventConductor debugger listening on (?:127\.0\.0\.1|localhost|\[::1\]|::1):([0-9]{1,5})\s*$/;

/** The port in the runner's `EventConductor debugger listening on 127.0.0.1:<port>` line, or undefined. */
export function parseListeningLine(line: string): number | undefined {
  const match = LISTENING.exec(line.trim());
  if (!match) return undefined;
  const port = Number(match[1]);
  return port >= 1 && port <= 65535 ? port : undefined;
}

/**
 * Collects a process's output into lines (the last chunk may end mid-line) and remembers the last few, to say
 * why a process died before it listened.
 */
export class LineBuffer {
  private partial = "";
  readonly tail: string[] = [];

  constructor(private readonly onLine: (line: string) => void, private readonly keep = 20) {}

  push(chunk: string | Buffer): void {
    const text = this.partial + chunk.toString();
    const lines = text.split(/\r?\n/);
    this.partial = lines.pop() ?? "";
    for (const line of lines) this.line(line);
  }

  end(): void {
    if (this.partial) this.line(this.partial);
    this.partial = "";
  }

  private line(line: string) {
    this.tail.push(line);
    if (this.tail.length > this.keep) this.tail.shift();
    this.onLine(line);
  }
}

/** What a runner exit code means (RunOptions.USAGE), for an exit before the debugger listened. */
export function exitMeaning(code: number | null, signal?: string | null): string {
  switch (code) {
    case 0: return "completed";
    case 1: return "the run ended otherwise (error, compensated, cancelled) or a scenario expectation failed";
    case 2: return "bad arguments or definitions";
    case 3: return "waiting for input that will not come";
    case 4: return "timed out";
    case 130: return "aborted";
    case null: return signal ? `killed (${signal})` : "killed";
    default: return `exit code ${code}`;
  }
}

/**
 * Starts the runner and waits for its listening line. A process that cannot start, or exits first, is an error
 * that says why (its last lines of output and what its exit code means).
 */
export function startRunner(command: string, args: string[], cwd: string, output: { appendLine(line: string): void },
                            timeoutMs = LISTEN_TIMEOUT_MS): Promise<{ process: ChildProcess; port: number }> {
  return new Promise((resolve, reject) => {
    let settled = false;
    let child: ChildProcess;
    try {
      // stdin stays open and unused: answers arrive over DAP (evaluate in the repl context).
      child = spawn(command, args, { cwd, env: process.env, stdio: ["pipe", "pipe", "pipe"] });
    } catch (error) {
      reject(spawnError(command, error));
      return;
    }
    const fail = (error: Error) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (child.exitCode === null) child.kill();
      reject(error);
    };
    const stdout = new LineBuffer(line => {
      output.appendLine(line);
      const port = settled ? undefined : parseListeningLine(line);
      if (port !== undefined) {
        settled = true;
        clearTimeout(timer);
        resolve({ process: child, port });
      }
    });
    const stderr = new LineBuffer(line => output.appendLine(line));
    // Read both streams for as long as the process lives, or a full pipe would block it.
    child.stdout?.on("data", chunk => stdout.push(chunk));
    child.stderr?.on("data", chunk => stderr.push(chunk));
    child.on("error", error => fail(spawnError(command, error)));
    child.on("exit", (code, signal) => {
      stdout.end();
      stderr.end();
      output.appendLine(`[runner exited: ${exitMeaning(code, signal)}]`);
      const said = [...stderr.tail, ...stdout.tail].filter(l => l.trim()).slice(-6).join("\n");
      fail(new Error(`The EventConductor runner exited before its debugger listened (${exitMeaning(code, signal)}).` +
        (said ? `\n${said}` : "")));
    });
    const timer = setTimeout(() => fail(new Error(`The EventConductor runner did not start its debugger within ${Math.round(timeoutMs / 1000)} s. ` +
      "Is the jar a runner with --debug (eventconductor-runner-<version>.jar)?")), timeoutMs);
  });
}

function spawnError(command: string, error: unknown): Error {
  const code = (error as NodeJS.ErrnoException)?.code;
  if (code === "ENOENT") {
    return new Error(`Java was not found ('${command}'). Install Java 21 or later, or set eventconductor.localRunner.java (or JAVA_HOME).`);
  }
  return new Error(`Could not start the EventConductor runner with '${command}': ${error instanceof Error ? error.message : String(error)}`);
}
