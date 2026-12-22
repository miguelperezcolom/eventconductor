/**
 * Which kind of EventConductor file a name is — the engine's `EcFileKinds`. Every kind has a suffix that
 * stays `.yaml` (`order.ec.yaml`, `charge.task.yaml`, `checkout.form.yaml`, `slack.connector.yaml`,
 * `pricing.rule.yaml`, and the `.yml` twins) besides its older bare extension (`.ec`, `.ectask`, …),
 * which keeps working. New files are written with the `.yaml` form.
 */
export type EcKind = "workflow" | "task" | "form" | "connector" | "rule";

/** The suffixes of each kind, the one new files get first. */
const SUFFIXES: Record<EcKind, string[]> = {
  workflow: [".ec.yaml", ".ec.yml", ".workflow.yaml", ".workflow.yml", ".ec"],
  task: [".task.yaml", ".task.yml", ".ectask"],
  form: [".form.yaml", ".form.yml", ".ecform"],
  connector: [".connector.yaml", ".connector.yml", ".ecconnector"],
  rule: [".rule.yaml", ".rule.yml", ".ecrule"],
};

/** The kind the name declares by its suffix; undefined for a plain `.yaml`/`.yml`/`.json`. */
export function declaredKind(path: string): EcKind | undefined {
  const p = path.toLowerCase();
  let best: EcKind | undefined;
  let bestLength = 0;
  for (const kind of Object.keys(SUFFIXES) as EcKind[]) {
    for (const s of SUFFIXES[kind]) {
      if (p.endsWith(s) && p.length > s.length && s.length > bestLength) { best = kind; bestLength = s.length; }
    }
  }
  return best;
}

export function isKind(path: string, kind: EcKind): boolean { return declaredKind(path) === kind; }
export function isWorkflowFile(path: string): boolean { return isKind(path, "workflow"); }

/** The name a new file of a kind gets: `charge` → `charge.task.yaml`. */
export function preferredName(base: string, kind: Exclude<EcKind, "workflow">): string {
  return base + SUFFIXES[kind][0];
}
