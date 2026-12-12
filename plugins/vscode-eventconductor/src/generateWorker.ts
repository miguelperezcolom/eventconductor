import * as path from "path";
import * as vscode from "vscode";
import { isKind, isWorkflowFile } from "./fileKinds";
import { actionSteps, contractFromStep, contractYaml, generateWorkerCommand, WORKER_TARGETS, withTaskReference } from "./workerGen";

/**
 * "Generate worker…": a CodeLens over every ACTION step of a workflow open as text, and the command on a
 * `.ectask.yaml`. From a step it writes `<task>.ectask.yaml` next to the workflow and sets `task:` on the step;
 * then, for the picked target, it runs worker-codegen through the Maven goal `generate-worker` in a terminal
 * (`eventconductor.workerGenerator.pluginVersion`), so VS Code writes exactly what IntelliJ and the console write.
 */
export function registerGenerateWorker(context: vscode.ExtensionContext, activeUri: () => vscode.Uri | undefined): void {
  context.subscriptions.push(
    vscode.languages.registerCodeLensProvider([{ language: "yaml" }], {
      provideCodeLenses(document) {
        if (!isWorkflowFile(document.uri.path)) return [];
        return actionSteps(document.getText()).map(step => new vscode.CodeLens(new vscode.Range(step.line, 0, step.line, 0), {
          title: "⚙ Generate worker…",
          tooltip: `Draft a task contract from '${step.id}' and generate a worker for it`,
          command: "eventconductor.generateWorker",
          arguments: [document.uri, step.id],
        }));
      },
    }),
    vscode.commands.registerCommand("eventconductor.generateWorker", async (uri?: vscode.Uri, stepId?: string) => {
      try {
        const target = uri ?? activeUri();
        if (!target) throw new Error("Open a workflow or a task contract (.ectask.yaml) first.");
        let contractPath = target.fsPath;
        let workflowPath: string | undefined;
        if (!isKind(target.path, "task")) {
          if (!isWorkflowFile(target.path)) throw new Error("Run this on a workflow's ACTION step or on a task contract (.ectask.yaml).");
          const document = await vscode.workspace.openTextDocument(target);
          const steps = actionSteps(document.getText());
          let step = steps.find(s => s.id === stepId);
          if (!step) {
            const picked = await vscode.window.showQuickPick(steps.map(s => ({ label: s.id, step: s })), { title: "Generate a worker for which step?" });
            if (!picked) return;
            step = picked.step;
          }
          const contract = contractFromStep(step.step);
          const ref = `${contract.id}@${contract.version}`;
          contractPath = path.join(path.dirname(target.fsPath), `${contract.id}.ectask.yaml`);
          const contractUri = vscode.Uri.file(contractPath);
          const exists = await vscode.workspace.fs.stat(contractUri).then(() => true, () => false);
          if (!exists) await vscode.workspace.fs.writeFile(contractUri, Buffer.from(contractYaml(contract), "utf8"));
          const text = document.getText();
          const edited = withTaskReference(text, step.id, ref);
          if (edited !== undefined && edited !== text) {
            const edit = new vscode.WorkspaceEdit();
            edit.replace(target, new vscode.Range(document.positionAt(0), document.positionAt(text.length)), edited);
            await vscode.workspace.applyEdit(edit);
          } else if (edited === undefined && step.step.task === undefined) {
            vscode.window.showInformationMessage(`Add 'task: ${ref}' to step '${step.id}' by hand.`);
          }
          workflowPath = target.fsPath;
          await vscode.window.showTextDocument(contractUri, { preview: false, preserveFocus: true });
        }
        const picked = await vscode.window.showQuickPick(WORKER_TARGETS.map(t => ({ label: t.label, description: t.id, target: t })),
          { title: "Generate the worker in" });
        if (!picked) return;
        const base = path.basename(contractPath).replace(/\.ectask(\.ya?ml)?$/i, "");
        const folder = await vscode.window.showInputBox({ title: "Project folder", value: `${base}-${picked.target.id}` });
        if (!folder) return;
        const root = vscode.workspace.getWorkspaceFolder(target)?.uri.fsPath ?? path.dirname(contractPath);
        const pluginVersion = vscode.workspace.getConfiguration("eventconductor").get<string>("workerGenerator.pluginVersion") || "LATEST";
        const terminal = vscode.window.createTerminal({ name: "EventConductor: Generate worker", cwd: root });
        terminal.show();
        terminal.sendText(generateWorkerCommand({ pluginVersion, contract: contractPath, target: picked.target.id,
          outputDirectory: path.join(root, folder), workflow: workflowPath }));
        if (picked.target.http) {
          vscode.window.showInformationMessage(`The engine serves this worker over HTTP only for its topic: run it with `
            + `workflow.workers.http.enabled=true and workflow.workers.http.topics including the contract's topic (see the project's README).`);
        }
      } catch (error) {
        vscode.window.showErrorMessage(error instanceof Error ? error.message : String(error));
      }
    }),
  );
}
