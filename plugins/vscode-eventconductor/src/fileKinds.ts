/**
 * Which kind of EventConductor file a name is — the engine's `EcFileKinds`. Every kind has a suffix that
 * stays `.yaml` (`order.ec.yaml`, `charge.ectask.yaml`, `checkout.ecform.yaml`, `slack.ecconnector.yaml`,
 * `pricing.ecrule.yaml`, and the `.yml` twins) besides its older bare extension (`.ec`, `.ectask`, …),
 * which keeps working. New files are written with the `.yaml` form.
 */
export type EcKind = "workflow" | "task" | "form" | "connector" | "rule";

const MARKERS: Record<EcKind, string[]> = {
  workflow: [".ec", ".workflow"],
  task: [".ectask"],
  form: [".ecform"],
  connector: [".ecconnector"],
  rule: [".ecrule"],
};

function suffixes(kind: EcKind): string[] {
  return MARKERS[kind].flatMap(m => m === ".workflow" ? [m + ".yaml", m + ".yml"] : [m, m + ".yaml", m + ".yml"]);
}

/** The kind the name declares by its suffix; undefined for a plain `.yaml`/`.yml`/`.json`. */
export function declaredKind(path: string): EcKind | undefined {
  const p = path.toLowerCase();
  let best: EcKind | undefined;
  let bestLength = 0;
  for (const kind of Object.keys(MARKERS) as EcKind[]) {
    for (const s of suffixes(kind)) {
      if (p.endsWith(s) && p.length > s.length && s.length > bestLength) { best = kind; bestLength = s.length; }
    }
  }
  return best;
}

export function isKind(path: string, kind: EcKind): boolean { return declaredKind(path) === kind; }
export function isWorkflowFile(path: string): boolean { return isKind(path, "workflow"); }

/** The name a new file of a kind gets: `charge` → `charge.ectask.yaml`. */
export function preferredName(base: string, kind: Exclude<EcKind, "workflow">): string {
  return base + MARKERS[kind][0] + ".yaml";
}
