---
title: IDE Plugins (VS Code & IntelliJ)
description: Edit EventConductor workflow definitions (*.ec.yaml, .ec) as an interactive graph or as YAML/JSON, with schema validation, in VS Code and IntelliJ IDEA.
---

EventConductor ships editor plugins for **VS Code** and **IntelliJ IDEA** that open a workflow
definition as an **interactive graph** or as plain **YAML/JSON** — both views editing the same
file. The graph is the exact same component the app renders, so authoring looks the same
everywhere.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/aJS5JdUEj54" title="EventConductor · 3. Definitions: YAML, graph and IDE" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;">Chapter 3 of <em>EventConductor in N minutes</em> (2:15) · English, with English and Spanish subtitles</p>
</div>

## File names: `*.ec.yaml` (recommended)

**Name definitions `*.ec.yaml`** — `hotel-booking.ec.yaml`, `order.ec.yaml` (`.ec.yml` works too).
It keeps the `.yaml` extension every tool already understands, and the `.ec` before it tells the
plugins the file is a workflow: both open it in the **graph editor** with **workflow-schema
validation**. A file that is still empty — one you have just created — is written as **YAML**, which
is what the examples and this documentation use. The file is just a
[workflow definition](/guides/workflow-definitions/#file-names), validated against the same
[JSON schema](/reference/maven-plugin/) the Maven plugin uses.

The engine imports it as the YAML it is — from `classpath:/workflows/`, directories and Git
repositories (see [Configuration](/reference/configuration/#git-import-workflowgit-import)) — and
`mvn eventconductor:validate` picks it up as a `.yaml`. The compound suffix is not part of the name:
a file that declares no `id` is imported as `order`, not `order.ec`.

Also accepted: `.ec`, `*.workflow.yaml`, and plain `.yaml` / `.yml` / `.json` — see below.

### `.ec` and `*.workflow.yaml`

`.ec` is EventConductor's own extension for a workflow definition, and stays fully supported. Its
content may be **JSON or YAML** — the plugins (and the engine's imports) detect the format from the
content and preserve it. `*.workflow.yaml` (and `.workflow.yml`) is a compound suffix like
`*.ec.yaml`, treated exactly the same way: graph editor, schema validation, and a derived id of
`order` for `order.workflow.yaml`.

A plain `order.yaml` (or `.json`) is still imported, but the plugins cannot tell it is a workflow,
so it gets neither the graph nor the schema.

## VS Code

The extension registers a **custom editor** for `*.ec.yaml` (and `*.ec` / `*.workflow.yaml`):
opening a file shows the graph by default, backed by the underlying text document.

- **Graph editing** — drag nodes, **Shift+drag** from one node to another to draw a precondition
  line, click a node to select it and filter the graph to what it is connected to, wheel to zoom,
  drag the background to pan, plus fit-to-view and a minimap. A token-flow **simulation** animates
  the paths (and pauses on an AND-join to show it synchronising on all its branches).
- **Palette** — the step types sit in themed sections (Flow, Work, People & AI, Decisions &
  branches, Waiting & time, Integrations & messages, Composition, Concurrency), then the
  **Relations** (Sequence, Compensation, On timeout, Loop back). Drag a step onto the canvas to add
  it (onto a node to connect it); click a relation, then a source step and its target. A section
  header folds it away, and the editor remembers which are folded. The **search box** on top (**/**
  from the graph puts the caret there) filters as you type by name, type id or a related word, in
  English or Spanish and without minding case or accents (`delay`, `approve`, `api`, `esperar`,
  `decidir`, `aprobar`…); **Esc** clears it, and **Enter** picks the first match when it is a
  relation.
- **Data mapping** — an `HTTP_CALL` step's panel picks a connector operation and maps its inputs
  and outputs, and a TRANSFORM step's panel edits its `set` entries, with a variable picker on each
  value. The operations come from the connector pack the extension ships and the workspace's own
  `*.connector.yaml` files (a workspace file replaces a pack one with the same id and version). See
  [Connectors](/guides/connectors/#in-the-graph-editor).
- **Loops and multi-instance** — a `forEach` step is drawn as a stack of cards with what it runs
  over (`∥ rooms`, `⇣` when sequential), a `repeat` step carries a `↻ until …` chip, and a
  `loopBack` is a dashed violet back-edge with its condition. The step panel edits all three
  (items, as/index, mode, max concurrency, output, completion; until, max iterations, delay; loop
  back to, while), plus `onIterationFailure` (failFast / continue / compensateAll) and the
  iteration `label`, flagging the combinations validation refuses. See
  [Loops and Multi-Instance](/guides/loops-and-multi-instance/).
- **Inline PROCESS bodies** — a PROCESS step's panel chooses between naming a child definition and
  writing it **in line** (`steps:`). **Double-click** an inline PROCESS (or **Edit ▸** in its
  panel) to edit its body with the same tools as the workflow — palette, links, panel, delete —
  in place of the graph; a breadcrumb shows where you are and **Esc** (or **↩ Back**) goes back up,
  to the arrangement and zoom you left. Bodies nest. The body is laid out automatically: positions
  dragged inside a body are not written to the file (the schema has no `layout` for a body).
- **Branch cleanup** — an XOR join's panel offers **Compensate losers** and an END's **Compensate
  abandoned** (see [Retries, Timeouts and Compensation](/guides/retries-timeouts-compensation/)).
- **Watching a run** — in the execution view, double-click a forEach to open it into its
  iterations (an inline body into one lane per iteration), and double-click a PROCESS node, an
  iteration or a lane header to follow that child run. Only the children listed on the execution
  view's current page of child processes can be opened this way; the engine's graph does not carry
  child ids.
- **Workflow status** — the graph's **Settings** panel declares whether the workflow is `Active`,
  `Disabled` or `Archived`, written to the definition file as `status`. It is a floor the runtime cannot
  lift: an operator can take a workflow out of service, but cannot enable one whose definition
  disables it.
- **Deleting** — select a node or a connection and press **Delete** (or **Backspace**). Deleting a
  node also removes every reference other steps held to it: preconditions, whether written as
  `preconditionStepId` or in a `preconditionStepIds` list, and the `compensationStepId` of a
  compensable step. Deleting a connection removes only that link and leaves both steps in place.
  Delete typed into a field of the step panel edits the text, as it should.
- **Graph ↔ text** — the graph is backed by the text document, so graphical edits update the file
  and text edits refresh the graph. Use the editor title button **Show YAML/JSON side-by-side**, or
  the commands **EventConductor: Open as Text** / **Open as Graph** (Command Palette).
- **Schema validation** — `.ec`, `.form.yaml` (and `.ecform`), `.rule.yaml` (`.ecrule`) and `.task.yaml` (`.ectask`) are associated with the YAML
  language, and their schemas are contributed to the Red Hat **YAML** extension (`yamlValidation`)
  for those extensions and for `*.workflow.yaml` / `*.ec.yaml`, so the text view gives validation
  and completion. Install the **YAML** extension by Red Hat (recommended automatically via the
  extension pack).
- **Trying a step** — a **▶ Try step** CodeLens above every `HTTP_CALL`, `LLM_CALL`, `TRANSFORM`, `RULE`
  and `PUBLISH_EVENT` step in the text view (and **EventConductor: Try Step** in the graph's toolbar)
  renders or executes it on the test engine against a sample from `<name>.ec.samples.yaml`, or chained
  after the last try. A trigger with `poll:` gets a **▶ Try poll**: a sample's `cursor`, none (a first
  poll) or the cursor the last executed poll left, through `POST /workflow/api/try/poll`. See
  [Trying a Step](/guides/trying-a-step/).
- **Theme** — the graph follows VS Code's light/dark theme.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/IUhtabaMrwA" title="EventConductor deep dive · Relations: the four lines of a workflow" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 22 (1:53) · English, with English and Spanish subtitles</p>
</div>

### Run and debug a workflow locally (VS Code)

A workflow runs on your machine like a Java `main`: **EventConductor: Run Workflow Locally** and **Debug Workflow
Locally** — in the text editor's title bar, the CodeLens on the first line, the editor and explorer context menus,
and the graph's toolbar (**Run locally** / **Debug locally**, beside the test engine's **Run workflow**). Both start
the [workflow runner](/guides/running-a-workflow-locally/) in a process of its own, over the Debug Adapter Protocol;
*Run* is VS Code's *Run Without Debugging* (breakpoints ignored). The file is saved first: the runner reads it from
disk.

- **Breakpoints on steps** — in the graph, click the dot left of a node's top-left corner (it shows on hover), or
  select the node and press **F9**. A node breakpoint is a *function breakpoint* named with the step id (it is listed
  in the Run and Debug view's *Breakpoints*, where it can be disabled or given a condition over the process variables,
  e.g. `nights > 3`). A YAML line breakpoint inside a step's item stops at that step too, and shows on its node.
- **Stopped** — the run stops just before the step runs (engine-internal steps — START, CHOICE, JOIN, END — right
  after). The graph marks the step with an amber border and arrow, and colours the steps the run has been through.
  The *Variables* view has the process variables (editable), the step, what it was sent and what it produced; the
  call stack lists the steps that led there. Continue, Step Over (next step in this process), Step Into (into a child
  process or a forEach iteration) and Step Out work as usual. *Step failures* in *Breakpoints* stops on a failed step.
- **The console is the Debug Console** — the runner's trace comes out there, and when the run waits for an answer (a
  USER_TASK, a task no worker here takes, a message) **type the answer in the Debug Console's input**: `key=value`
  pairs, JSON, `:fail CODE`, `:wait` or `:abort`, as at the runner's console. *EventConductor: Answer the Running
  Workflow* asks for it in an input box instead. While stopped, the Debug Console evaluates expressions over the
  process variables (`nights * 2`, `guest.name`).
- **`launch.json`** — the `eventconductor` debugger type: `program` (default `${file}`), `variables` (an object) or
  `variablesFile`, `scenario` (`<file>[#name]`), `offline`, `timeout` (`PT2M` or seconds), `config` (default
  `${workspaceFolder}/eventconductor-dev.properties`, the project's connections; skipped when missing), `args`
  (more runner options, e.g. `["--verbose"]`), `vmArgs`, `java` and `cwd`. *Add Configuration…* offers a plain run
  and a test-kit scenario.

  ```json
  {
    "type": "eventconductor",
    "request": "launch",
    "name": "Book a room",
    "program": "${workspaceFolder}/workflows/booking.ec.yaml",
    "variables": { "guest": "Ann", "nights": 2 },
    "offline": true
  }
  ```

- **The runner jar** — downloaded once from the engine release (`eventconductor-runner-<version>.jar`, checked
  against its published SHA-256, cached per version in the extension's storage). Settings:
  `eventconductor.localRunner.version` (another release), `eventconductor.localRunner.jar` (a jar of your own — for
  engine development, offline work, or a release that predates the runner) and `eventconductor.localRunner.java`
  (Java 21 or later; default `JAVA_HOME`, then `java` on the `PATH`). The runner's own process output is in the
  *EventConductor Runner* output channel. Running needs a trusted workspace.

Install from the Marketplace (search *EventConductor*), or from the `.vsix` in the
[GitHub releases](https://github.com/miguelperezcolom/eventconductor/releases): Extensions view →
`…` menu → **Install from VSIX…**.

## Go to, or create, the code behind an ACTION step

Both plugins answer "what runs this step?" the way a Java IDE answers *Go to implementation*, and write the code
when there is none. They read the step the way a worker does ([How a worker finds the
handler](/reference/task-contracts/#how-a-worker-finds-the-handler)): by its `task:` reference (`greet@2` exactly,
`greet` any version) or, without one, by the step id. What they find, strongest first:

| Found | Shown as |
|---|---|
| a class implementing the `<Id>V<n>Task` interface generated from a `.task.yaml` | `GreetHandler · implements GreetV1Task` |
| a `TaskHandler` passed to `new TaskRegistration<>("<id>", <n>, …, handler)` — a method reference goes to the method | `EnviarSaludo · TaskHandler · Tareas.java:14`, `Registro.apuntar · …` |
| the id as a string literal in a `case` label (`switch (paso) { case "enviar" -> … }`, a Kotlin `when`) or an `equals` / `==` — a hand-written worker; a weaker match, shown muted | `Tareas.java:46 · case "enviar"` |

The search covers the whole workspace / project, not only the module of the definition: a worker service in another
module or folder is found too (in IntelliJ, open it in the same project, e.g. as another Maven module).

- **In the graph** — an ACTION node carries a small `</>` badge: solid when there is code (click it, or double-click
  the node, to open it; with several, the properties panel lists them), muted when there is none (click: create
  one). The properties panel has an **Implementation** field with **Go to** per entry and **Create implementation…**.
  Not in read-only views (an execution, a snapshot).
- **In the YAML** — VS Code shows a CodeLens on the ACTION's `id:` line (**→ EnviarSaludo**, or **Create
  implementation**); IntelliJ a gutter icon there (go to it, a list when several, or create), and Ctrl/Cmd+click on
  the id goes to it.
- **Create implementation…** asks how (IntelliJ: a dialog; VS Code: quick picks), the package (default: where the
  module's handlers are, else the application's package) and the class name (`enviar` → `EnviarHandler`), and writes
  into `src/main/java` of the module that holds the definition (the nearest `pom.xml` / `build.gradle` upward):
  - **Task contract + handler** — *recommended to share the task between embedded and remote workers*: writes
    `src/main/resources/tasks/<id>.task.yaml` (unless the contract exists) and a `@Component` implementing the generated
    `<Id>V<n>Task`. The interface comes from the workflow-maven-plugin's `generate-worker-sources` goal: wired if the
    module inherits `task-module-parent` / `task-service-parent` or declares the goal, otherwise add it (the plugins
    say so).
  - **TaskHandler + registration** — a `@Component` implementing `TaskHandler<Input, Output>` and, apart, a
    `@Configuration` with the `TaskRegistration` bean under the step's id (or its `task:` id).

  - **In a new worker service** — a project of its own, from the
    [worker archetype](/guides/new-worker-service/): Spring Boot, plain Java, Micronaut or Quarkus, asking the engine
    for this step's tasks over HTTP. It registers the step's id, version and `topic:` and writes the handler. A second
    dialog (VS Code: input boxes) asks for the artifact id, group, package, framework, topic and EventConductor version. The project goes
    next to the definition's module, and into the reactor `pom.xml` when there is one. If the step names no topic, the
    plugin says which one to add.

  The records come from what the step is known to exchange: its `input` / `output` mappings when it declares them,
  else the definition's variables for the input (a guess to trim) and an empty output with a TODO.

The code written depends on `worker-api` alone (`TaskHandler`, `TaskContext`, `TaskRegistration`, the generated
interface) — never on engine classes — and the registration is never in the handler, so the same class
[moves to a remote worker](/guides/workers/#move-a-handler-to-a-remote-worker) unchanged.

## A new worker service

**File → New → EventConductor Worker** in IntelliJ (also in the project view's *New* menu), or **New EventConductor
Worker…** in VS Code (the explorer's context menu on a folder, or the command palette), generates a worker service
in the selected folder. It asks for the artifact id, group, package, framework (Spring Boot, plain Java, Micronaut or
Quarkus), topic and EventConductor version. The project is what `mvn archetype:generate` gives with the
[worker archetype](/guides/new-worker-service/), which both plugins bundle: it needs no Maven and no network. The
project is added to the reactor `pom.xml` of that folder when there is one. From an ACTION step, the same comes as
*Create implementation… → In a new worker service*, serving that step.

## IntelliJ IDEA

The plugin (IntelliJ IDEA **2024.2+**) provides a **split editor** for `*.ec.yaml` (and
`*.ec` / `*.workflow.yaml`): the text
(YAML/JSON) on one side and the interactive graph (embedded via JCEF) on the other. The editor's
**Editor / Split / Preview** toolbar toggles switch between text-only, graph-only, or both.

- **Two-way sync** between the graph and the document, same as VS Code.
- **Trying a step** — a run icon in the gutter of every `HTTP_CALL`, `LLM_CALL`, `TRANSFORM`, `RULE`
  and `PUBLISH_EVENT` step renders or executes it on the test engine (*Tools → EventConductor:
  Configure Test Engine*) against a sample from `<name>.ec.samples.yaml`, or chained after the last
  try, and shows what was sent beside what came back. Every trigger with `poll:` gets the run icon
  too: it tries the poll's call (`POST /workflow/api/try/poll`) with a sample's `cursor`, none (a
  first poll) or the cursor the last executed poll left. See [Trying a Step](/guides/trying-a-step/).
- **Running a workflow** — the graph's **▶ Run workflow** (or *EventConductor: Run Workflow*) opens the
  same execution dock as VS Code: input variables, a test run of the editor's text, the run live on the
  graph, Stop execution.
- **Local or remote** — a run or a try asks where to go, with the project's last choice as the default:
  **Local**, an engine the IDE starts on the fly (it downloads the release's dev engine jar once, checks its
  SHA-256 and runs it with the IDE's Java on `127.0.0.1`, in memory, with its output in a Run console), or
  the **remote** test engine from *Configure Test Engine*. For the local engine, put what your workflows
  need in an `eventconductor-dev.properties` at the project root:

  ```properties
  workflow.http.connections.hotel.base-url=http://localhost:8080/fake/hotel
  workflow.http.connections.hotel.read-timeout=PT5S
  ```
- **Run / Debug locally, like a `main`** — an **EventConductor Workflow** run configuration runs one definition
  with the [local runner](/guides/running-a-workflow-locally/) in a process of its own. Right-click an
  `*.ec.yaml` or use the ▶ on its first line for *Run / Debug '<name>'*; the graph's **▶ Run workflow** offers
  *Run locally (process)* and *Debug locally (process)* too. The Run console asks for USER_TASKs (type the answer
  there), ■ stops the run, and the exit code is explained. The configuration holds start variables, a scenario,
  offline, a timeout, runner arguments, VM options and `--config` (the project's `eventconductor-dev.properties`
  by default), and can be shared from `.run/`. **Debug** stops at breakpoints on the definition's lines (the
  step that line belongs to; conditions over the process variables and hit counts), or on *Step failures*;
  each process is a thread, the steps that led here are the frames, the process variables are editable, and
  Evaluate reads expressions such as `guest.name` or `nights * 2`. An open graph lights the current step. In the graph, the dot left of a node (or F9) toggles that step's breakpoint — the same breakpoint as the line one on its `id` — and the step a session is stopped at is marked; the toolbar has *Run locally* and *Debug locally*. The
  runner jar is downloaded from the release (SHA-256 checked) or set in *Tools → EventConductor: Configure Local
  Runner*.
- **Deploy to engine** — *EventConductor: Deploy to Engine* (editor, tab and project-view menus, *Tools*)
  publishes the file as it is in the editor on the local engine or the remote one, through the engine's
  deployment API. The remote engine authenticates with an API key, HTTP Basic, an OAuth2 login in the browser
  (authorization code + PKCE), OAuth2 client credentials or a pasted token (*Configure Test Engine*). See
  [Deploying Definitions over HTTP](/guides/deploying-definitions/).
- **Same graph editor** as VS Code, data mapping (the bundled pack plus the project's `*.connector.yaml`
  files, read when the editor opens), inline PROCESS bodies, `onIterationFailure`/`label` and the
  branch-cleanup flags included.
- **Schema validation** — `*.ec.yaml` (and `.ec`, parsed as YAML, a JSON superset) is validated
  against the workflow-definition schema; the status bar shows the applied schema (**EventConductor**).
  `.ec`, `.ecform`, `.ecrule` and `.ectask` have a file type of their own, **EventConductor**
  (language YAML), under *Settings → Editor → File Types*.

:::tip[An `.ec` opens as plain text, without validation]
Older versions of the plugin added `.ec` to the YAML file type. If the IDE once recorded `*.ec` as
removed from YAML — it keeps that in `filetypes.xml` as
`<removed_mapping ext="ec" type="YAML" approved="true"/>` — it stripped the association again on
every start, whatever the plugin version, and `.ec` lost highlighting and validation. Current
versions register their own **EventConductor** file type, which that entry does not affect.
On an older version, add `*.ec` (and `*.form.yaml`) back under *Settings → Editor → File Types →
YAML*.
:::
- **Theme** — the graph follows the IDE's light/dark theme.

Install from the JetBrains Marketplace (search *EventConductor*), or from the `.zip` in the
[GitHub releases](https://github.com/miguelperezcolom/eventconductor/releases): Settings → Plugins
→ ⚙ → **Install Plugin from Disk…**.

:::note
In both IDEs, graphical edits are written back as the smallest change to the file: only the lines of what
changed are touched, so YAML comments, quoting, indentation and blank lines everywhere else stay
exactly as they were (a JSON file is rewritten as formatted JSON — it has no comments to keep).
Node positions live in the definition's own `layout` block, so everybody who opens the file sees
the same picture. It is written only when you drag a node — clicking one to select it, or dropping
a new step on an unarranged graph, writes no coordinates. The first drag records every step's
position (half an arrangement would let the unrecorded steps land on top of the recorded ones);
after that, moving a node changes only that node's `x`/`y` lines. **Re-layout** removes the block.
:::
