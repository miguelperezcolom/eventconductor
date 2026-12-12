// The execution dock's markup, shared by the VS Code webview and the IntelliJ bundle (no vscode import here).
/** Execution tools belong to the definition editor; it contains exactly one graph element. */
export function executionMarkup(): string {
  return `<section id="execution-dock" hidden aria-label="Workflow execution">
    <header class="execution-header"><strong>Execution</strong><span id="connection"></span>
      <button id="draft-view" type="button">Edit draft</button><button id="snapshot-view" type="button" disabled>Executed snapshot</button>
      <button id="stop" type="button" class="danger" disabled title="Cancel the execution shown here and its child workflows on the engine">Stop execution</button><button id="open-execution" type="button">Open execution…</button><button id="new-run" type="button">New run</button><button id="collapse-execution" type="button" aria-label="Collapse execution panel">Collapse</button></header>
    <div id="summary" role="status"></div><div id="cancellation-status" role="status" hidden></div><div id="draft-notice" role="status"></div>
    <div id="execution-error" role="alert" hidden></div><div id="warnings" role="status" hidden></div>
    <section id="input" hidden><label for="variables">Input variables (JSON)</label>
      <textarea id="variables" spellcheck="false">{}</textarea>
      <div class="actions"><span>Fill in the blank values; add any other inputs required by your workers.</span>
        <button id="reset">Reset template</button><button id="load">Load JSON…</button><button id="run" class="primary">Execute workflow</button></div>
    </section>
    <section id="uncertain" hidden><p>The request may already have started. Reuse it to avoid a second execution.</p>
      <button id="check">Check execution</button><button id="retry">Retry same request</button></section>
    <section id="monitor" hidden><nav id="navigation" aria-label="Execution navigation"></nav>
      <div class="tabs" role="tablist"><button role="tab" data-tab="steps" aria-selected="true">Steps</button>
        <button role="tab" data-tab="data" aria-selected="false">Variables</button><button role="tab" data-tab="logs" aria-selected="false">Logs</button>
        <button role="tab" data-tab="related" aria-selected="false">Children &amp; history</button></div>
      <section id="steps" class="detail"></section><section id="data" class="detail" hidden></section><section id="logs" class="detail" hidden></section>
      <section id="related" class="detail" hidden><h2>Child processes</h2><div id="children"></div><div id="paging"></div><h2>Execution history</h2><div id="history"></div></section>
    </section></section>`;
}
