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
//   window.__ecSetDebugOverlay(b64|null) -> a local debug run's step states (stepId -> {state, active}) on the draft
//   window.__ecSetBreakpoints(b64 JSON array) / window.__ecSetDebugStopped(b64|null) -> node breakpoints, debug stop
//   window.__ecOnDebug("toggle:<stepId>" | "run" | "debug") -> a node's breakpoint dot, Run / Debug locally (Kotlin)
//   window.__ecSetImplementations(b64 JSON {stepId: [{label, kind, ref, weak}]}) -> the code behind each ACTION
//   window.__ecOnImpl("open:<ref>" | "create:<stepId>") -> go to / create an ACTION's implementation (Kotlin)
// The execution dock (ec-execution.js, execution.js, graph-state.js) shares the canvas: the graph
// shows the draft (the file) or an executed snapshot through the same projection VS Code uses.
(function () {
  var el = document.querySelector("eventconductor-workflow-graph");
  var fileText = "";   // the file as last pushed by the IDE (or written by us): what edits apply to
  var applying = false;
  var projection = window.ecCreateGraphProjection ? window.ecCreateGraphProjection() : null;
  var execution = null;
  // A local debug run's overlay (the IDE's debugger pushes it): shown on the draft while no execution snapshot is,
  // dropped as soon as the definition changes — the states belong to the run, not to the edited workflow.
  var debugOverlay = null;
  function overlayOf(view) {
    return debugOverlay && view.mode === "draft" && !view.hasSnapshot ? debugOverlay : view.overlay;
  }

  // Puts the projection's view (draft or snapshot, with its execution overlay) on the canvas.
  function applyGraph() {
    if (!projection) return null;
    var view = projection.view();
    el.readOnly = view.readOnly;
    el.overlay = overlayOf(view);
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

  window.__ecSetDebugOverlay = function (b64) {
    debugOverlay = b64 ? b64ToUtf8(b64) : null;
    if (projection) applyGraph(); else el.overlay = debugOverlay || "";
  };

  // Node breakpoints (the IDE owns the list: steps with a line breakpoint in their item) and the debug stop.
  window.__ecSetBreakpoints = function (b64) {
    try { el.breakpoints = JSON.parse(b64ToUtf8(b64)); } catch (_) { /* keep the last list */ }
  };
  window.__ecSetDebugStopped = function (b64) { el.debugStoppedStepId = b64 ? b64ToUtf8(b64) : ""; };
  el.addEventListener("ec-breakpoint-toggle", function (e) {
    if (window.__ecOnDebug && e.detail && e.detail.stepId) window.__ecOnDebug("toggle:" + e.detail.stepId);
  });
  el.addEventListener("ec-run-local", function (e) {
    if (window.__ecOnDebug) window.__ecOnDebug(e.detail && e.detail.debug ? "debug" : "run");
  });

  // The code behind each ACTION step (the IDE searched the project); setting it turns the badge and the field on.
  window.__ecSetImplementations = function (b64) {
    try { el.implementations = JSON.parse(b64ToUtf8(b64)); } catch (_) { /* keep the last list */ }
  };
  el.addEventListener("ec-open-implementation", function (e) {
    if (window.__ecOnImpl && e.detail && e.detail.ref) window.__ecOnImpl("open:" + e.detail.ref);
  });
  el.addEventListener("ec-create-implementation", function (e) {
    if (window.__ecOnImpl && e.detail && e.detail.stepId) window.__ecOnImpl("create:" + e.detail.stepId);
  });

  window.__ecSetFileB64 = function (b64) {
    var text = b64ToUtf8(b64);
    if (text !== fileText) debugOverlay = null;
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

  el.addEventListener("value-changed", function (e) {
    if (applying || el.readOnly) return; // came from us setting the value (or a snapshot), not a user edit
    var obj;
    try { obj = JSON.parse(e.detail.value); } catch (_) { return; }
    if (projection) {
      projection.setDraft(obj);
      // Polls change only the overlay while editing: keep selection, layout and property focus.
      debugOverlay = null;
      el.overlay = projection.view().overlay;
      if (execution) execution.updateNotice();
    }
    var next = window.ecYamlEdit.applyDefinitionEdit(fileText, obj);
    if (next === fileText) return;
    fileText = next;
    if (window.__ecOnEdit) window.__ecOnEdit(next);
  });
})();
