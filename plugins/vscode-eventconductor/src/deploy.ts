// "Deploy to engine": which id a workflow file deploys as, and what to tell the user about the engine's answer.
// No vscode import, so the tests load it directly.
import { declaredKind } from "./fileKinds";

/** The ids the engine's deployment API accepts. */
export const DEFINITION_ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,199}$/;

/** What PUT /workflow/api/definitions/{id} returns on success. */
export interface Deployed {
  id: string; name: string; version: number; previousVersion?: number | null; created: boolean; changed: boolean; status: string;
}

const WORKFLOW_SUFFIXES = [".ec", ".workflow.yaml", ".workflow.yml", ".ec.yaml", ".ec.yml", ".json", ".yaml", ".yml"];

/**
 * The id a document is deployed as: the one it declares (a top-level `id:`, or `"id"` of a JSON document), else its
 * file name without the workflow suffix — `reserva.ec.yaml` → `reserva`. Characters the engine does not take become `-`.
 */
export function deploymentId(fileName: string, text: string): string {
  const yaml = /^id:\s*["']?([A-Za-z0-9][A-Za-z0-9._-]*)["']?\s*(#.*)?$/m.exec(text);
  if (yaml) return yaml[1];
  if (text.trimStart().startsWith("{")) {
    try {
      const id = JSON.parse(text)?.id;
      if (typeof id === "string" && DEFINITION_ID.test(id)) return id;
    } catch { /* the engine reports the syntax error */ }
  }
  const base = fileName.replace(/^.*[\\/]/, "");
  const lower = base.toLowerCase();
  const kind = declaredKind(base);
  if (kind && kind !== "workflow") throw new Error(`'${base}' is a ${kind} file, not a workflow definition.`);
  const suffix = WORKFLOW_SUFFIXES.filter(s => lower.endsWith(s)).sort((a, b) => b.length - a.length)[0];
  const cleaned = (suffix ? base.slice(0, -suffix.length) : base).replace(/[^A-Za-z0-9._-]/g, "-").replace(/^[-._]+/, "").slice(0, 200);
  if (!cleaned) throw new Error(`Cannot derive a definition id from '${base}': declare one with id: in the file.`);
  return cleaned;
}

/** One line for the notification. */
export function describeDeployment(result: Deployed, engine: string): string {
  const what = result.created ? `deployed as version ${result.version} (new)`
    : result.changed ? `deployed as version ${result.version} (was ${result.previousVersion})`
    : `unchanged: version ${result.version} is already deployed`;
  const status = result.status !== "ACTIVE" ? ` Status ${result.status}: it does not start new processes.` : "";
  return `'${result.id}' ${what} on ${engine}.${status}`;
}
