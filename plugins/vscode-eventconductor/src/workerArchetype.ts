/**
 * A new worker service from the worker archetype's templates (`modules/worker-archetype`, copied into the extension by
 * scripts/sync-assets.js), rendered here as `mvn archetype:generate` does, with no Maven and no network. The archetype
 * stays the one source of the project; this maps its resources to paths and fills them in.
 *
 * The templates are Velocity. They use a small part of it, which is what {@link render} understands: `#set`,
 * `#if` / `#elseif` / `#else` / `#end` on lines of their own (such a line leaves nothing behind, as with Maven),
 * conditions `$x == 'a'` / `!=` joined with `||` / `&&`, and references `$name`, `${name}` and
 * `${name.substring(0,1).toLowerCase()}`, and `##` comments. A reference to nothing, like `${EVENTCONDUCTOR_URL:…}`, stays as written.
 * test/workerArchetype.test.cjs checks the output against Maven's.
 */

export const FRAMEWORKS = ["spring-boot", "java", "micronaut", "quarkus"] as const;
export type Framework = typeof FRAMEWORKS[number];

export const FRAMEWORK_LABELS: Record<Framework, string> = {
  "spring-boot": "Spring Boot", java: "Java (no framework)", micronaut: "Micronaut", quarkus: "Quarkus",
};

export interface WorkerOptions {
  groupId: string;
  artifactId: string;
  version?: string;
  packageName: string;
  framework: Framework;
  topic: string;
  stepId?: string;
  stepVersion?: number;
  handler?: string;
  /** worker-remote's version; undefined: the archetype's default. */
  eventconductorVersion?: string;
}

export interface NewFile { path: string; content: string; }

/** The archetype's default properties, from archetype-metadata.xml. */
export function archetypeDefaults(metadataXml: string): Record<string, string> {
  const defaults: Record<string, string> = {};
  for (const m of metadataXml.matchAll(/<requiredProperty key="([^"]+)">\s*<defaultValue>([^<]*)<\/defaultValue>/g)) defaults[m[1]] = m[2];
  return defaults;
}

/**
 * The project's files, relative to its own folder: `templates` maps each path under archetype-resources/ to its text.
 * `defaults` are the archetype's (eventconductorVersion, the framework versions…).
 */
export function workerFiles(options: WorkerOptions, templates: Record<string, string>, defaults: Record<string, string> = {}): NewFile[] {
  if (!FRAMEWORKS.includes(options.framework)) throw new Error(`Unknown framework '${options.framework}': use ${FRAMEWORKS.join(", ")}`);
  const vars: Record<string, string> = {};
  for (const [k, v] of Object.entries(defaults)) if (!v.includes("${") && !v.includes("@")) vars[k] = v;
  Object.assign(vars, {
    groupId: options.groupId, artifactId: options.artifactId, version: options.version ?? "0.1.0-SNAPSHOT",
    package: options.packageName, framework: options.framework, topic: options.topic,
    stepId: options.stepId ?? "say-hello", stepVersion: String(options.stepVersion ?? 1), handler: options.handler ?? "SayHello",
  });
  if (options.eventconductorVersion) vars.eventconductorVersion = options.eventconductorVersion;
  const files: NewFile[] = [];
  for (const [relative, text] of Object.entries(templates)) {
    const path = targetPath(relative, options);
    if (path) files.push({ path, content: render(text, { ...vars }) });
  }
  return files.sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0);
}

/**
 * Where a template goes: `frameworks/<framework>/…` only for the chosen framework, without the prefix; the package's
 * folders after `src/main/java` / `src/test/java`; `__handler__` as the handler; `gitignore` as `.gitignore`. Undefined
 * for a file of another framework. As archetype-metadata.xml and archetype-post-generate.groovy do.
 */
export function targetPath(relative: string, options: WorkerOptions): string | undefined {
  let p = relative.replace(/\\/g, "/");
  if (p.startsWith("frameworks/")) {
    const prefix = `frameworks/${options.framework}/`;
    if (!p.startsWith(prefix)) return undefined;
    p = p.slice(prefix.length);
  }
  const packagePath = options.packageName.replace(/\./g, "/");
  for (const root of ["src/main/java/", "src/test/java/"]) if (p.startsWith(root)) p = root + packagePath + "/" + p.slice(root.length);
  p = p.replace(/__handler__/g, options.handler ?? "SayHello");
  return p === "gitignore" ? ".gitignore" : p;
}

// ── the Velocity the templates use ───────────────────────────────────────────────────────────────────────

const DIRECTIVE = /^\s*#(set|if|elseif|else|end)\b\s*(?:\((.*)\))?\s*$/;

/** Renders a template: the directive lines go, the other lines of the branches taken are kept with their references filled in. */
export function render(template: string, vars: Record<string, string>): string {
  const out: string[] = [];
  // one frame per open #if: whether its parent is output, whether a branch was taken, whether this branch is output
  const stack: { parent: boolean; taken: boolean; active: boolean }[] = [];
  const active = () => stack.length === 0 || stack[stack.length - 1].active;
  const lines = template.split("\n");
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const d = DIRECTIVE.exec(line);
    if (!d) {
      // `##` starts a Velocity comment, to the end of the line (the line itself stays)
      if (active()) out.push(substitute(line.replace(/##.*$/, ""), vars));
      else if (i === lines.length - 1 && line === "") out.push("");
      continue;
    }
    const [, name, args] = d;
    if (name === "set") {
      if (active()) {
        const m = /^\s*\$(\w+)\s*=\s*(['"])(.*)\2\s*$/.exec(args ?? "");
        if (!m) throw new Error(`Unsupported #set(${args})`);
        vars[m[1]] = m[3];
      }
    } else if (name === "if") {
      const parent = active();
      const value = parent && condition(args ?? "", vars);
      stack.push({ parent, taken: value, active: value });
    } else {
      const top = stack[stack.length - 1];
      if (!top) throw new Error(`#${name} without #if`);
      if (name === "elseif") {
        const value = top.parent && !top.taken && condition(args ?? "", vars);
        top.active = value; top.taken ||= value;
      } else if (name === "else") {
        top.active = top.parent && !top.taken; top.taken = true;
      } else {
        stack.pop();
      }
    }
  }
  if (stack.length) throw new Error("#if without #end");
  return out.join("\n");
}

function condition(expression: string, vars: Record<string, string>): boolean {
  return expression.split("||").some(any => any.split("&&").every(all => {
    const m = /^\s*\$\{?(\w+)\}?\s*(==|!=)\s*(['"])(.*)\3\s*$/.exec(all);
    if (!m) throw new Error(`Unsupported condition: ${expression}`);
    return (vars[m[1]] === m[4]) === (m[2] === "==");
  }));
}

/** `${name}`, `${name.method(args)…}` and `$name`; a reference to nothing stays as it is. */
function substitute(line: string, vars: Record<string, string>): string {
  return line.replace(/\$\{([A-Za-z]\w*)((?:\.\w+\([^)]*\))*)\}|\$([A-Za-z]\w*)/g, (whole, braced, calls, bare) => {
    const name = braced ?? bare;
    if (!(name in vars)) return whole;
    let value = vars[name];
    for (const call of (calls ?? "").matchAll(/\.(\w+)\(([^)]*)\)/g)) value = invoke(value, call[1], call[2]);
    return value;
  });
}

function invoke(value: string, method: string, args: string): string {
  const numbers = args.split(",").map(a => a.trim()).filter(Boolean).map(Number);
  switch (method) {
    case "substring": return numbers.length > 1 ? value.substring(numbers[0], numbers[1]) : value.substring(numbers[0]);
    case "toLowerCase": return value.toLowerCase();
    case "toUpperCase": return value.toUpperCase();
    default: throw new Error(`Unsupported method .${method}()`);
  }
}

// ── a worker for an ACTION step ──────────────────────────────────────────────────────────────────────────

export interface StepHandler {
  describe: string;
  input: { name: string; java: string }[];
  output: { name: string; java: string }[];
  inputFrom: string;
  outputFrom: string;
  /** The step's `topic:`, if it names one. */
  topic?: string;
}

/** The archetype's files with the handler rewritten for the step, and without its example test (it greets Ana). */
export function stepWorkerFiles(options: WorkerOptions, step: StepHandler, templates: Record<string, string>, defaults: Record<string, string> = {}): NewFile[] {
  const packagePath = options.packageName.replace(/\./g, "/");
  const handler = options.handler ?? "SayHello";
  const handlerPath = `src/main/java/${packagePath}/${handler}.java`;
  const examplePath = `src/test/java/${packagePath}/${handler}Test.java`;
  return workerFiles(options, templates, defaults)
    .filter(f => f.path !== examplePath)
    .map(f => f.path === handlerPath ? { path: f.path, content: stepHandlerSource(options, step) } : f);
}

/** A handler for the step, with the framework's bean annotation (the IntelliJ plugin writes the same). */
export function stepHandlerSource(o: WorkerOptions, step: StepHandler): string {
  const handler = o.handler ?? "SayHello";
  const [imp, annotation] = ({
    "spring-boot": ["import org.springframework.stereotype.Component;\n", "@Component\n"],
    micronaut: ["import jakarta.inject.Singleton;\n", "@Singleton\n"],
    quarkus: ["import jakarta.enterprise.context.ApplicationScoped;\n", "@ApplicationScoped\n"],
    java: ["", ""],
  } as Record<Framework, [string, string]>)[o.framework];
  const record = (name: string, fields: { name: string; java: string }[]) =>
    `    public record ${name}(${fields.map(f => `${f.java} ${f.name}`).join(", ")}) {}`;
  const inputNote = step.inputFrom === "mapping" ? "the step's input mapping"
    : step.inputFrom === "definition" ? "the definition's variables: a guess, keep the ones this step needs"
    : "TODO: the variables this step needs";
  const outputNote = step.outputFrom === "mapping" ? "what the step's output mapping reads" : "TODO: the variables this step returns to the process";
  return `package ${o.packageName};

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskHandler;
${imp}
/** Serves ${step.describe}. Registered for it in {@link Tasks}. */
${annotation}public class ${handler} implements TaskHandler<${handler}.In, ${handler}.Out> {

    /** What the step receives (${inputNote}), bound from the process variables by name. */
${record("In", step.input)}

    /** What the step returns to the process (${outputNote}). */
${record("Out", step.output)}

    @Override
    public Out handle(In in, TaskContext ctx) throws Exception {
        // TODO: the step's work. Throw a TaskFailure to fail it with a business code; any other exception is retried.
        throw new UnsupportedOperationException("TODO: implement step '${o.stepId ?? "say-hello"}'");
    }
}
`;
}

/** The pom with `<module>` added, when it is a reactor that does not list it yet; undefined otherwise. */
export function withModule(pom: string, module: string): string | undefined {
  if (!pom.includes("</modules>") || pom.includes(`<module>${module}</module>`)) return undefined;
  const indent = /\n([ \t]*)<module>/.exec(pom)?.[1] ?? "    ";
  return pom.replace(/\n([ \t]*)<\/modules>/, (_, closing) => `\n${indent}<module>${module}</module>\n${closing}</modules>`);
}

export const isArtifactId = (s: string) => /^[a-z0-9][a-z0-9._-]*$/.test(s);
export const isGroupId = (s: string) => /^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*$/.test(s);
export const isTopic = (s: string) => /^[A-Za-z0-9][A-Za-z0-9._-]*$/.test(s);
export const isVersion = (s: string) => /^\d+\.\d+\.\d+(-[A-Za-z0-9.]+)?$/.test(s);
