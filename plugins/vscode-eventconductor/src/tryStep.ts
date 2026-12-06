import * as vscode from "vscode";
import { configuredClient } from "./execution";
import {
  chainVariables, formatResult, isSamplesFile, newSamplesFile, parseSamples, samplesPath, Sample, tryableSteps,
  TryMode, TryStepResult,
} from "./trySteps";

/**
 * "Try a step" in VS Code: a ▶ CodeLens over every tryable step of a definition open as text, and the
 * EventConductor: Try Step command (also from the graph editor). Picks a sample from the sidecar
 * `<name>.ec.samples.yaml` — or chains the last try's output into its variables — then renders or executes the
 * step on the configured test engine and shows what was sent and what came back beside the definition.
 */
const SCHEME = "eventconductor-try";
const TIMEOUT_MS = 120_000;
const WORKFLOW = /\.(ec|workflow\.ya?ml|ec\.ya?ml)$/i;

interface LastTry { stepId: string; sample: string; variables: Record<string, unknown>; result: TryStepResult; }

export function registerTryStep(context: vscode.ExtensionContext, activeUri: () => vscode.Uri | undefined): void {
  const results = new Map<string, string>();
  const changed = new vscode.EventEmitter<vscode.Uri>();
  const last = new Map<string, LastTry>();
  let counter = 0;

  context.subscriptions.push(
    changed,
    vscode.workspace.registerTextDocumentContentProvider(SCHEME, {
      onDidChange: changed.event,
      provideTextDocumentContent: uri => results.get(uri.toString()) ?? "",
    }),
    vscode.languages.registerCodeLensProvider([{ language: "yaml" }, { language: "json" }], {
      provideCodeLenses(document) {
        if (!vscode.workspace.isTrusted || !WORKFLOW.test(document.uri.path) || isSamplesFile(document.uri.path)) return [];
        return tryableSteps(document.getText()).map(step => new vscode.CodeLens(new vscode.Range(step.line, 0, step.line, 0), {
          title: step.executable ? "▶ Try step" : "▶ Render step",
          tooltip: `Render${step.executable ? " or execute" : ""} '${step.id}' against a sample (EventConductor test engine)`,
          command: "eventconductor.tryStep",
          arguments: [document.uri, step.id],
        }));
      },
    }),
    vscode.commands.registerCommand("eventconductor.tryStep", async (uri?: vscode.Uri, stepId?: string) => {
      try {
        if (!vscode.workspace.isTrusted) throw new Error("Trust this workspace before trying steps on an engine.");
        const target = uri ?? activeUri();
        if (!target || !WORKFLOW.test(target.path)) throw new Error("Open a workflow definition first.");
        const document = await vscode.workspace.openTextDocument(target);
        const text = document.getText();
        const steps = tryableSteps(text);
        if (!steps.length) throw new Error("This definition has no step that can be tried (HTTP_CALL, LLM_CALL, TRANSFORM, RULE, PUBLISH_EVENT), or it does not parse.");
        let step = steps.find(candidate => candidate.id === stepId);
        if (!step) {
          const picked = await vscode.window.showQuickPick(steps.map(candidate => ({
            label: candidate.id, description: candidate.type, detail: candidate.name, step: candidate,
          })), { title: "Try which step?" });
          if (!picked) return;
          step = picked.step;
        }

        const key = target.toString();
        const chosen = await pickVariables(target, text, step.id, last.get(key));
        if (!chosen) return;
        let mode: TryMode = "render";
        if (step.executable) {
          const picked = await vscode.window.showQuickPick([
            { label: "Render", description: "What the step would send — no side effects", mode: "render" as TryMode },
            { label: "Execute", description: "Really call it, outside any process (no retries, no compensation)", mode: "execute" as TryMode },
          ], { title: `Try '${step.id}'` });
          if (!picked) return;
          mode = picked.mode;
        }

        const client = await configuredClient(context, { timeoutMs: TIMEOUT_MS });
        const result = await vscode.window.withProgress({
          location: vscode.ProgressLocation.Notification, title: `${mode === "execute" ? "Executing" : "Rendering"} '${step.id}'…`,
          cancellable: true,
        }, (_, token) => {
          const abort = new AbortController();
          token.onCancellationRequested(() => abort.abort());
          return client.tryStep({ definition: text, stepId: step!.id, variables: chosen.variables, mode }, abort.signal);
        });
        last.set(key, { stepId: step.id, sample: chosen.name, variables: chosen.variables, result });

        const view = vscode.Uri.from({ scheme: SCHEME, path: `/${step.id}-${++counter}.yaml` });
        results.set(view.toString(), formatResult(result, chosen.name));
        changed.fire(view);
        const shown = await vscode.workspace.openTextDocument(view);
        await vscode.languages.setTextDocumentLanguage(shown, "yaml");
        await vscode.window.showTextDocument(shown, { viewColumn: vscode.ViewColumn.Beside, preview: true, preserveFocus: true });
        if (result.outcome === "FAILED") void vscode.window.showWarningMessage(`'${step.id}' failed: ${result.error ?? "see the result"}`);
      } catch (error) {
        void vscode.window.showErrorMessage(error instanceof Error ? error.message : "Trying the step failed.");
      }
    }),
  );
}

/** The variables to try with: a sample from the sidecar, the last try chained, or none; offers to create the sidecar. */
async function pickVariables(definition: vscode.Uri, text: string, stepId: string, previous?: LastTry)
  : Promise<{ name: string; variables: Record<string, unknown> } | undefined> {
  const sidecar = definition.with({ path: samplesPath(definition.path) });
  let samples: Sample[] = [];
  let exists = true;
  try {
    samples = parseSamples(Buffer.from(await vscode.workspace.fs.readFile(sidecar)).toString("utf8"));
  } catch (error) {
    if (error instanceof vscode.FileSystemError || (error as { code?: string })?.code === "FileNotFound") exists = false;
    else throw error;
  }
  type Item = vscode.QuickPickItem & { take?: () => { name: string; variables: Record<string, unknown> }; create?: boolean };
  const items: Item[] = [];
  if (previous && previous.result.outcome !== "FAILED") {
    items.push({
      label: `$(debug-step-over) Chain after '${previous.stepId}'`,
      description: `'${previous.sample}' + what '${previous.stepId}' wrote`,
      take: () => ({ name: `${previous.sample} → ${previous.stepId}`, variables: chainVariables(previous.variables, previous.result) }),
    });
  }
  for (const sample of samples) {
    items.push({ label: sample.name, description: sample.description, take: () => ({ name: sample.name, variables: sample.variables }) });
  }
  items.push({ label: "$(circle-slash) No variables", take: () => ({ name: "(none)", variables: {} }) });
  if (!exists) items.push({ label: `$(new-file) Create ${sidecar.path.split("/").pop()}…`, create: true });
  else items.push({ label: `$(go-to-file) Edit ${sidecar.path.split("/").pop()}…`, create: true });
  const picked = await vscode.window.showQuickPick(items, { title: `Variables for '${stepId}'` });
  if (!picked) return undefined;
  if (picked.create) {
    if (!exists) await vscode.workspace.fs.writeFile(sidecar, Buffer.from(newSamplesFile(text, stepId), "utf8"));
    await vscode.window.showTextDocument(sidecar, { viewColumn: vscode.ViewColumn.Beside });
    return undefined;
  }
  return picked.take?.();
}
