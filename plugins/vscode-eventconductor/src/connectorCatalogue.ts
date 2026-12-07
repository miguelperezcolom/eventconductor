import * as yaml from "js-yaml";

/**
 * The connectors the graph editor maps a step's inputs and outputs against: the pack this extension ships
 * and the workspace's own `.ecconnector` files, a workspace file winning over a pack file with the same id
 * and version (as the engine's registry lets a classpath file replace a pack one).
 *
 * Parsed as data only (js-yaml's default schema has no code-running tags). A file that does not parse is
 * reported by name and skipped: one broken connector must not hide the others.
 */
export interface ConnectorSource {
  name: string;
  text: string;
}

export function readConnectors(pack: ConnectorSource[], workspace: ConnectorSource[]):
    { entries: Record<string, unknown>[]; problems: string[] } {
  const byKey = new Map<string, Record<string, unknown>>();
  const problems: string[] = [];
  for (const source of [...pack, ...workspace]) {
    let parsed: unknown;
    try {
      parsed = yaml.load(source.text);
    } catch (cause) {
      problems.push(source.name + ": " + (cause instanceof Error ? cause.message.split("\n")[0] : String(cause)));
      continue;
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)
        || typeof (parsed as Record<string, unknown>).id !== "string") {
      problems.push(source.name + ": not a connector (no id)");
      continue;
    }
    const connector = parsed as Record<string, unknown>;
    const version = typeof connector.version === "number" ? connector.version : 1;
    byKey.set(connector.id + "@" + version, connector);
  }
  return { entries: [...byKey.values()], problems };
}
