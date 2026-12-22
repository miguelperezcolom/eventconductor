# EventConductor for IntelliJ IDEA

Edit EventConductor workflow definitions (`*.ec.yaml` files — recommended — or `.ec`) as an **interactive graph** or as
plain **YAML/JSON** with schema validation — in one split editor, both views backed by the
same document.

## Features

- **Split editor** for `*.ec.yaml` (the recommended name) — and for `*.ec` / `*.workflow.yaml`
  (and `.yml`): the text (YAML/JSON) on one side and the EventConductor graph
  (the same web component the app uses, embedded via **JCEF**) on the other. Use the editor's
  **Editor / Split / Preview** toolbar toggles to focus on text, graph, or both.
- **Two-way sync**: graphical edits update the document and text edits update the graph.
- **Delete** (or **Backspace**) removes the selected node or connection, clearing every
  reference other steps held to a deleted node — preconditions and compensation pointers.
  The graph takes keyboard focus when you click in it; if the IDE consumes `Delete` before
  the embedded browser sees it, `Backspace` does the same thing.
- **`.ec` is JSON *or* YAML**: the format is detected from the file and preserved on graphical
  edits (conversion happens in the embedded page; the Kotlin host only moves text).
- **Lossless edits**: graphical edits are written back as the smallest change to the file: only the lines of what
  changed are touched, so YAML comments, quoting, indentation and blank lines everywhere else stay
  exactly as they were (a JSON file is rewritten as formatted JSON — it has no comments to keep).
  Node positions live in the definition's own `layout` block, so everybody who opens the file sees
  the same picture. It is written only when you drag a node — clicking one to select it, or dropping
  a new step on an unarranged graph, writes no coordinates. The first drag records every step's
  position (half an arrangement would let the unrecorded steps land on top of the recorded ones);
  after that, moving a node changes only that node's `x`/`y` lines. **Re-layout** removes the block.
  The write-back is the VS Code extension's `src/yamlEdit.ts`, bundled for the webviews as
  `src/main/resources/webview/ec-yaml-edit.js` (`npm run bundle-intellij` in
  `plugins/vscode-eventconductor`); the document receives only the span that changed.
- **Try a step**: a run icon in the gutter of every `HTTP_CALL`, `LLM_CALL`, `TRANSFORM`, `RULE` and
  `PUBLISH_EVENT` step renders or executes it on the test engine (*Tools → EventConductor: Configure Test
  Engine*; the engine needs `workflow.try.enabled=true`) against a sample from `<name>.ec.samples.yaml`
  (created on demand) or chained after the last try, and shows what was sent beside what came back.
  Every trigger with `poll:` gets the run icon too: it renders or executes the poll's call
  (`POST /workflow/api/try/poll`) with a sample's `cursor`, none (a first poll) or the cursor the last
  executed poll of it left; nothing is marked seen and no process starts.
- **Go to / create the code behind an ACTION**: a `</>` badge on each ACTION node and an **Implementation**
  field in its properties, a gutter icon on its `id:` line in the YAML and Ctrl/Cmd+click on the id. The
  project (every module) is searched with the Java PSI when the Java plugin is there (inheritors of the
  generated `<Id>V<n>Task`, handlers given to `new TaskRegistration<>("<id>", …)`; optional dependency,
  `eventconductor-java.xml`) and with a text reading of Java and Kotlin (`case "<id>"`, `equals`, Kotlin).
  *Create implementation…* (a dialog) writes a task contract + handler, or a `TaskHandler` + a separate
  registration, into the definition's module (`implementation/`).
- **Run a workflow**: the graph's **▶ Run workflow** (or *EventConductor: Run Workflow* in the editor and
  project-view menus) opens an execution dock under the graph, the same as the VS Code extension's: input
  variables prefilled from what the definition reads, **Execute workflow** (a test run of the definition as
  it is in the editor, unsaved edits included), then the run live on the graph with its steps, variables,
  logs, child processes and history, **Stop execution**, and *Check execution* / *Retry same request* when
  a start may or may not have reached the engine. Each run asks where to run — see *Local engine* below
  — **Local** or the **remote** test engine (*Configure Test Engine*; it needs
  `workflow.test-runs.enabled=true`). The IDE makes every engine request; the page only
  names the operation, and Stop cancels only executions that editor started or opened. The dock is the VS
  Code extension's code, bundled as `webview/ec-execution.js` (plus `execution.js`, `graph-state.js`,
  `execution.css`) by `npm run bundle-intellij`.
- **Local engine, on the fly**: Run Workflow and Try Step ask where to run, with the project's last choice
  as the default: **Local** or the **remote** test engine. Local starts an engine itself — no Docker, no
  setup: it downloads the engine release's `eventconductor-dev-engine-<version>.jar` (`apps/dev-app`, profile
  `local`: embedded workers, in-memory H2) once, checks it against the release's `.sha256`, caches it under
  the IDE's system directory, and runs it with the IDE's own Java on `127.0.0.1` and a free port. Its output
  is in a Run console (with Stop); it stops with the project and forgets everything. The project root's
  `eventconductor-dev.properties`, if present, is added to its configuration (for example
  `workflow.http.connections.hotel.base-url=…`). *Tools → EventConductor: Start / Stop Local Engine*, and
  *Configure Local Engine* for another engine version or a jar of your own (an engine built from source:
  `mvn -pl apps/dev-app -am package -DskipTests`, then `apps/dev-app/target/dev-app-*.jar`). The version
  downloaded by default is `engine.version` in `src/main/resources/eventconductor-local-engine.properties`.
- **Run / Debug a workflow locally, like a `main`**: a run configuration type, **EventConductor Workflow**,
  runs one definition with the local runner (`modules/workflow-runner`) in a process of its own and exits:
  `java -jar eventconductor-runner-<version>.jar <file> …` with the project SDK's Java (when it is a Java SDK)
  or the IDE's. Right-click an `*.ec.yaml` (project view or editor), or the ▶ in the gutter of its first line,
  for *Run / Debug '<name>'*; the graph's ▶ Run workflow offers *Run locally (process)* and *Debug locally
  (process)* next to the engines. The configuration takes start variables (JSON, or a variables file), a
  scenario (`file#name`), offline, a timeout, runner arguments, VM options and a `--config` file (default: the
  project's `eventconductor-dev.properties`; the runner skips a missing one); it saves to `.run/` like any other.
  The Run console is the runner's: it shows the step trace and takes the answers to USER_TASKs on stdin; the exit
  code is explained when it ends (0 completed, 1 ended otherwise, 2 invalid, 3 needs input, 4 timeout, 130
  aborted). **Debug** starts it with `--debug 0`, reads the port it prints and speaks DAP to it
  (`modules/workflow-runner/DEBUG-PROTOCOL.md`; the client is `debug/DapClient.kt`): line breakpoints on the
  definition's steps (conditions over the process variables, a hit count), *EventConductor Step Failures* in the
  Breakpoints dialog (stop before retry / compensation), each process a thread, the steps that led here as
  frames, the process variables (editable) with the step, what it was sent and its output as groups, Evaluate /
  watches / hover over the variables, Resume / Step Over / Into / Out / Pause / Stop. An open graph of the
  definition lights the current step and colours the ones passed (until the definition is edited). The graph has
  **node breakpoints** too: the dot left of a node (or F9 on the selected one) toggles the EventConductor line
  breakpoint on the step's `id` line, and a node shows a dot whenever a line breakpoint sits anywhere in its item
  (inline PROCESS bodies included); while a session is stopped, the step it stopped at has the amber border and the
  execution arrow. The graph's toolbar has **Run locally** / **Debug locally**, which launch the run configuration. The runner
  jar comes like the engine's — `eventconductor-runner-<version>.jar` from the release, SHA-256 checked, cached —
  or from *Tools → EventConductor: Configure Local Runner* (a jar of your own:
  `mvn install -pl modules/workflow-test,modules/workflow-runner -am`, then
  `modules/workflow-runner/target/workflow-runner-1.0-SNAPSHOT-exec.jar`; releases before the runner shipped
  have no asset, and the error says so).
- **Deploy to engine**: *EventConductor: Deploy to Engine* (editor, editor-tab and project-view menus, *Tools*)
  publishes the workflow as it is in the editor — under its `id:` or its file name without the suffix — on the
  local engine or the remote one (after a confirmation), through the engine's deployment API
  (`PUT /workflow/api/definitions/{id}`, `workflow.deployment.enabled`). The result — the version deployed, or
  each validation problem — comes back in a notification. *Configure Test Engine* authenticates the remote
  engine with an API key, HTTP Basic, an **OAuth2 login** in the browser (authorization code + PKCE on a
  `127.0.0.1` redirect; the refresh token is kept in PasswordSafe), **OAuth2 client credentials** (token
  cached until it nearly expires) or a pasted bearer token.
- **Schema validation** for `.ec` (and the compound suffixes above) against the
  workflow-definition JSON schema (works for JSON and, with the bundled YAML support, YAML too).
  `.ec`, `.form.yaml`, `.ecrule` and `.task.yaml` are an **EventConductor** file type of their own whose
  language is YAML — not extra extensions on the YAML file type, which a stale
  `<removed_mapping ext="ec" type="YAML"/>` in the IDE's `filetypes.xml` could strip on every start.

- **New worker service**: *File → New → EventConductor Worker* generates a worker on Spring Boot, plain Java,
  Micronaut or Quarkus, from the bundled `worker-archetype` (rendered with Velocity, as `mvn archetype:generate` would).
  On an ACTION step, *Create implementation… → In a new worker service* generates one that serves that step.

## Build & run

Requires **JDK 17+** and **Gradle** (or generate the wrapper once with `gradle wrapper`).

```bash
cd plugins/intellij-eventconductor
gradle wrapper           # first time only, creates ./gradlew
./gradlew runIde         # launches a sandbox IDE with the plugin
./gradlew buildPlugin    # produces build/distributions/*.zip to install
./gradlew test           # headless platform tests (file types, schema association, validation)
```

`processResources` runs the `syncBundle` / `syncSchema` tasks, which copy the current graph
bundle (`workflow-graph.js`) and the JSON schema from the main repo into the plugin's
resources (git-ignored). Re-run a build after rebuilding the frontend to pick up changes.

> JCEF must be available in the running IDE (it ships with all recent IntelliJ builds).

## End-to-end tests in a real IDE

`e2e/run.sh` installs the plugin in a real IntelliJ IDEA Community inside a container (Xvfb + openbox), opens the
sample project in `e2e/project` and drives it with a real mouse and keyboard (xdotool), reading the graph and form
editors' pages over JCEF's DevTools port. It checks that a workflow opens in exactly one graph while the IDE indexes,
that *Run locally* runs it to its end, that a YAML edit redraws the graph and a palette drop writes a step to the file,
and that a form opens in the form editor. Screenshots go to `build/e2e/shots`, the IDE's log to
`build/e2e/home/log/idea.log`. The harness is Modux's (`intellij-plugin/e2e` in miguelperezcolom/modux).

```bash
mvn -q -pl modules/worker-codegen,modules/worker-archetype -am install -DskipTests   # once, from the repo root
plugins/intellij-eventconductor/e2e/run.sh      # Docker (~5 GB for the container), Node 22, curl, python3
KEEP=1 plugins/intellij-eventconductor/e2e/run.sh   # leaves the IDE running: DevTools at http://127.0.0.1:9333/json
```

On a Mac the container runs the Linux build of the same IntelliJ version, downloaded once into `~/.cache/ide-e2e`.
CI runs it on changes to the plugin and nightly (`.github/workflows/intellij-e2e.yml`).
