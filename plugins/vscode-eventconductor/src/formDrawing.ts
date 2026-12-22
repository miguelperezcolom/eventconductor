// "Draw with Mateu": the first `<name>.ui.yaml` of a `<name>.form.yaml`, a Mateu page Mateu's visual editor opens.
// No vscode import, so the tests load it directly.
import * as yaml from "js-yaml";

const FORM_SUFFIXES = [".form.yaml", ".form.yml", ".ecform"];

/** Whether a file is a form, by its name: `*.form.yaml`, or `.ecform` as it was called before. */
export function isFormFile(path: string): boolean {
  const p = path.toLowerCase();
  return FORM_SUFFIXES.some((suffix) => p.endsWith(suffix));
}

/** The name of a form's drawing: `approval.form.yaml` → `approval.ui.yaml`. */
export function drawingName(formFile: string): string {
  const suffix = FORM_SUFFIXES.find((s) => formFile.toLowerCase().endsWith(s)) ?? "";
  return formFile.slice(0, formFile.length - suffix.length) + ".ui.yaml";
}

/**
 * The form's entries one under another, to be arranged from there. A field's label and type are there for the
 * editor's canvas; what the task shows of it is always what the form says.
 */
export function firstDrawing(form: any): string {
  const fields = (Array.isArray(form?.fields) ? form.fields : []).filter((f: any) => f && f.id);
  const page = {
    layout: {
      type: "VerticalLayout",
      content: fields.map((f: any) => ({
        type: "FormField",
        id: String(f.id),
        label: String(f.label ?? f.text ?? f.id),
        dataType: f.dataType ?? "string",
        ...(f.stereotype ? { stereotype: f.stereotype } : {}),
      })),
    },
  };
  return yaml.dump(page, { lineWidth: -1 });
}
