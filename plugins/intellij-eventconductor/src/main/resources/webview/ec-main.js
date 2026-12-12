// Bridge between the IntelliJ (JCEF) host and the <eventconductor-workflow-graph> component.
// The component's `value` is always JSON; this page converts to/from the file's YAML or JSON
// (via ec-yaml-edit.js, the same lossless write-back the VS Code extension uses: an edit changes
// only the lines it has to, keeping comments and quoting), so the Kotlin side only shuttles raw
// file text. Kotlin injects:
//   window.__ecSetFileB64(base64)  -> push the file text into the graph
//   window.__ecOnEdit(fileText)    -> receive an edited file text (installed by Kotlin)
//   window.__ecSetTheme(boolean)   -> follow the IDE light/dark theme
//   window.__ecOnExport(payload)   -> save an exported SVG (installed by Kotlin)
//   window.__ecHostQuery(json)     -> an engine/IDE operation of the execution dock (installed by Kotlin)
// The execution dock (ec-execution.js, execution.js, graph-state.js) shares the canvas: the graph
// shows the draft (the file) or an executed snapshot through the same projection VS Code uses.
(function () {
  var el = document.querySelector("eventconductor-workflow-graph");
  var fileText = "";   // the file as last pushed by the IDE (or written by us): what edits apply to
  var applying = false;
  var projection = window.ecCreateGraphProjection ? window.ecCreateGraphProjection() : null;
  var execution = null;

  // Puts the projection's view (draft or snapshot, with its execution overlay) on the canvas.
  function applyGraph() {
    if (!projection) return null;
    var view = projection.view();
    el.readOnly = view.readOnly;
    el.overlay = view.overlay;
    if (el.getAttribute("value") !== view.value) {
      applying = true;
      el.setAttribute("value", view.value);
      setTimeout(function () { applying = false; }, 0);
    }
    return view;
  }

  if (projection && window.ecExecution) {
    execution = window.ecExecution.installExecution({
      graph: el, projection: projection, applyGraph: applyGraph,
      documentText: function () { return fileText.trim() ? fileText : "name: New Workflow\nsteps: []\n"; }
    });
  }

  function utf8ToB64(text) {
    var bytes = new TextEncoder().encode(text);
    var bin = "";
    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }

  function b64ToUtf8(b64) {
    var bin = atob(b64);
    var bytes = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return new TextDecoder("utf-8").decode(bytes);
  }

  window.__ecSetTheme = function (dark) {
    document.body.classList.toggle("ec-dark", !!dark); // the execution dock's colours
    if (dark) el.setAttribute("dark", ""); else el.removeAttribute("dark");
  };

  window.__ecSetFileB64 = function (b64) {
    var text = b64ToUtf8(b64);
    fileText = text;
    var obj;
    try {
      // An empty file is YAML: a new file the editor fills in comes out like the docs' examples.
      obj = text.trim() ? window.ecYamlEdit.parseDefinition(text)
                        : { name: "New Workflow", steps: [] };
    } catch (e) {
      return; // leave the graph as-is on a parse error; the text editor shows the problem
    }
    if (projection) {
      projection.setDraft(obj);
      applyGraph();
      if (execution) execution.updateNotice();
      return;
    }
    var json = JSON.stringify(obj, null, 2);
    if (el.getAttribute("value") !== json) {
      applying = true;
      el.setAttribute("value", json);
      setTimeout(function () { applying = false; }, 0);
    }
  };

  // Exporting. JCEF installs no download handler, so the component's blob-URL anchor goes
  // nowhere; the event is taken here and the file is written by the IDE instead. Name and
  // payload travel base64-encoded, joined by a dot: the alphabet has no dot in it, so the
  // split is unambiguous and neither piece has to be escaped into the injected call.
  el.addEventListener("ec-export-svg", function (e) {
    e.preventDefault();
    if (!window.__ecOnExport) return;
    window.__ecOnExport(utf8ToB64(e.detail.name) + "." + utf8ToB64(e.detail.svg));
  });

  // OpenAPI / AsyncAPI documents for the step panel's pickers: the IDE reads them next to this file.
  el.addEventListener("ec-spec-request", function (e) {
    if (window.__ecOnSpec && e.detail && typeof e.detail.location === "string") window.__ecOnSpec(e.detail.location);
  });
  window.__ecSetSpecB64 = function (location, documentJson, error) {
    var doc = b64ToUtf8(documentJson);
    customElements.whenDefined("eventconductor-workflow-graph").then(function () {
      if (typeof el.setSpecDocument === "function") el.setSpecDocument(b64ToUtf8(location), JSON.parse(doc), b64ToUtf8(error));
    });
  };

  el.addEventListener("value-changed", function (e) {
    if (applying || el.readOnly) return; // came from us setting the value (or a snapshot), not a user edit
    var obj;
    try { obj = JSON.parse(e.detail.value); } catch (_) { return; }
    if (projection) {
      projection.setDraft(obj);
      // Polls change only the overlay while editing: keep selection, layout and property focus.
      el.overlay = projection.view().overlay;
      if (execution) execution.updateNotice();
    }
    var next = window.ecYamlEdit.applyDefinitionEdit(fileText, obj);
    if (next === fileText) return;
    fileText = next;
    if (window.__ecOnEdit) window.__ecOnEdit(next);
  });
})();
