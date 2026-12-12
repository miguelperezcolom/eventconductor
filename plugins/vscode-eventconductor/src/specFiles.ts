// The OpenAPI / AsyncAPI documents a workflow refers to (`openapi:` / `asyncapi:`), read next to its file: sent
// with an IDE test run (the engine has no access to the workspace) and shown to the step panel's pickers.
import * as vscode from "vscode";
import * as yaml from "js-yaml";

const SPEC_KEYS = new Set(["openapi", "asyncapi"]);
const MAX_SPECS = 20;
const MAX_BYTES = 1_048_576;

/** Every relative document reference in a definition (URLs are the engine's to fetch). */
export function specReferences(definition: unknown): string[] {
  const found = new Set<string>();
  const walk = (node: unknown) => {
    if (Array.isArray(node)) { node.forEach(walk); return; }
    if (!node || typeof node !== "object") return;
    for (const [key, value] of Object.entries(node as Record<string, unknown>)) {
      if (SPEC_KEYS.has(key) && typeof value === "string" && value.trim() && !/^[a-z][a-z0-9+.-]*:/i.test(value.trim())) {
        found.add(value.trim());
      } else {
        walk(value);
      }
    }
  };
  walk(definition);
  return [...found];
}

/** {@code reference} under {@code base}, or null when it is absolute or climbs out of it. */
export function specUri(base: vscode.Uri, reference: string): vscode.Uri | null {
  if (reference.startsWith("/") || reference.includes("\\") || /^[a-z]:/i.test(reference)) return null;
  const parts: string[] = [];
  for (const part of reference.split("/")) {
    if (part === "" || part === ".") continue;
    if (part === "..") { if (!parts.length) return null; parts.pop(); continue; }
    parts.push(part);
  }
  return parts.length ? vscode.Uri.joinPath(base, ...parts) : null;
}

/** The documents a definition refers to, read relative to its file, by reference; unreadable ones are left out. */
export async function readSpecs(document: vscode.Uri, definition: unknown): Promise<Record<string, string>> {
  const base = vscode.Uri.joinPath(document, "..");
  const specs: Record<string, string> = {};
  for (const reference of specReferences(definition).slice(0, MAX_SPECS)) {
    const uri = specUri(base, reference);
    if (!uri) continue;
    try {
      const bytes = await vscode.workspace.fs.readFile(uri);
      if (bytes.byteLength <= MAX_BYTES) specs[reference] = new TextDecoder().decode(bytes);
    } catch { /* not there: the engine looks in its own spec directories */ }
  }
  return specs;
}

/** One document for the step panel, parsed (YAML or JSON). */
export async function readSpecDocument(document: vscode.Uri, reference: string): Promise<{ document?: unknown; error?: string }> {
  if (/^https:\/\//i.test(reference)) return { error: "Documents at a URL are read by the engine on import; name a file next to this workflow to pick from it." };
  const uri = specUri(vscode.Uri.joinPath(document, ".."), reference);
  if (!uri) return { error: reference + " must be a path relative to this workflow file." };
  try {
    const bytes = await vscode.workspace.fs.readFile(uri);
    if (bytes.byteLength > MAX_BYTES) return { error: reference + " is larger than 1 MiB." };
    return { document: yaml.load(new TextDecoder().decode(bytes), { schema: yaml.JSON_SCHEMA }) };
  } catch (error) {
    return { error: error instanceof Error && /ENOENT|FileNotFound|nonexistent/i.test(error.message + String((error as { code?: string }).code))
      ? reference + " not found next to this workflow." : "Could not read " + reference + ": " + (error instanceof Error ? error.message : String(error)) };
  }
}
