---
title: Form Definitions
description: Defining forms for user tasks in the EventConductor forms engine. Supports JSON and YAML.
---

The forms engine manages form definitions and form executions. Forms can be written in **JSON** or **YAML** (`approval.form.yaml` is the name the IDE plugins recognise; `.json`, `.yaml`, `.yml` and the older `.ecform` are read too), stored in version control, and referenced by `USER_TASK` steps in workflow definitions. They can be imported from Git at startup, on demand via the MCP tool `importFormsFromGit`, or automatically via a **GitHub webhook**.

## Form definition format

Both formats are fully equivalent.

**JSON:**

```json
{
  "id": "expense-approval-form",
  "name": "Expense Approval",
  "description": "Approve or reject an expense claim",
  "fields": [
    {
      "id": "decision",
      "label": "Decision",
      "dataType": "string",
      "stereotype": "radio",
      "required": true,
      "options": [
        { "value": "APPROVE", "label": "Approve the claim" },
        { "value": "REJECT", "label": "Reject the claim" }
      ]
    },
    {
      "id": "comments",
      "label": "Comments",
      "dataType": "string",
      "stereotype": "textarea"
    }
  ]
}
```

**YAML:**

```yaml
id: expense-approval-form
name: Expense Approval
description: Approve or reject an expense claim
fields:
  - id: decision
    label: Decision
    dataType: string
    stereotype: radio
    required: true
    options:
      - value: APPROVE
        label: Approve the claim
      - value: REJECT
        label: Reject the claim

  - id: comments
    label: Comments
    dataType: string
    stereotype: textarea
```

### Top-level fields

| Field | Type | Description |
|---|---|---|
| `id` | string | Unique form identifier (referenced by `USER_TASK` steps). Optional: a file that omits it is imported under an id derived from its path relative to the scan root — `checkin/walk.form.yaml` becomes `checkin.walk` — so re-importing the file updates the form it created rather than adding another. A form referenced by a `USER_TASK` step is better off declaring one, since moving the file would otherwise change what the step points at |
| `name` | string | Human-readable form name |
| `description` | string | Optional description of the form |
| `fields` | array | The fields, in the order they are shown. At least one |

### Field properties

| Field | Type | Default | Description |
|---|---|---|---|
| `id` | string | — | Identifier, unique **within this form**. It is the name of the process variable the answer lands in |
| `label` | string | — | Label shown to the user. Required for an input field (for an `image`, its alt text) |
| `dataType` | enum | — | Required for an input field. What the value *is*: `string`, `integer`, `number`, `bool`, `date`, `time`, `dateTime`, `dateRange`, `money`, `array`, `file`, `status`, `component`, `menu`, `range`, `action`, `actionGroup` |
| `stereotype` | enum | `regular` | How it is *rendered*: `regular`, `radio`, `checkbox`, `textarea`, `toggle`, `combobox`, `select`, `email`, `password`, `richText`, `listBox`, `html`, `markdown`, `image`, `icon`, `link`, `money`, `grid`, `color`, `choice`, `popover`, `slider`, `button`, `stars` |
| `required` | boolean | `false` | Whether the user must answer before submitting |
| `description` | string | — | Hint or help text shown below the field |
| `output` | boolean | `false` | Shown, not asked: displays the process variable of the same id, read-only, and is never submitted (see below). Cannot be combined with `required` |
| `options` | array | — | The choices offered, for the stereotypes that pick from a list (see below) |
| `optionsSource` | object | — | Where to fetch the choices from instead: a REST endpoint called as the form renders (see below). Mutually exclusive with `options` |
| `element` | enum | — | Makes the entry a **display element** instead of an input field: `header`, `paragraph`, `markdown`, `quote`, `notice`, `badge`, `card`, `divider`, `image`, `component` (see [Headers, notices and web components](#headers-notices-and-web-components-display-elements)). A display element needs no `label` or `dataType` |
| `row` | string | — | Entries with the same `row`, one after another, are shown **side by side** (see [Side by side: `row`](#side-by-side-row)). Any entry may have one |
| `answer` | boolean | `false` | For a `component` only: the web component **answers** like an input field (see [Web components that answer](#web-components-that-answer)) |

Two properties, not one, decide a field: `dataType` is what the value is, `stereotype` is how it is
asked for. A yes/no answer is `dataType: bool` whether it is drawn as a checkbox or as a toggle.

### Choices: `options`

A field with `stereotype: radio`, `select`, `combobox`, `listBox` or `choice` picks from a fixed
list, and `options` is that list, in the order it is shown. Each entry is a **value/label pair**:

```yaml
options:
  - value: WALK
    label: Walk the guest to another hotel
  - value: REFUND
    label: Refund the reservation
  - value: REJECT          # label omitted → the user sees "REJECT"
```

| Property | Type | Description |
|---|---|---|
| `value` | string | What the form submits, and what the process variable ends up holding. Unique within the field |
| `label` | string | What the user reads. Defaults to the value when omitted |

Keeping the two apart is the point: the definition can say `REFUND` to the engine and "Refund the
reservation" to the person filling the form, so the workflow's guards
(`preconditions[].expression`) stay written against stable codes while the wording changes freely.

The list is enforced **on the server**, not only by the widget: an answer that is not one of the field's option values is refused, in the console and over REST (400) alike. (A field of `dataType: array`, with `stereotype: listBox` say, carries several values in one answer and is not checked against the list.)

A field that declares no options takes free input; declaring them on a stereotype that does not
pick from a list is accepted and ignored.

:::caution[Quote `YES` and `NO` in YAML]
YAML 1.1 reads bare `YES`, `NO`, `ON`, `OFF`, `Y` and `N` as booleans, so `value: YES` reaches the
engine as the string `true`. Quote any option value that looks like one — `value: "YES"` — or use
JSON, where the question does not arise.
:::

### Choices from a REST endpoint: `optionsSource`

A list written into the definition says what the choices were when the form was authored. When they
are a catalogue, a directory or a price list, what you want is what they are **now**, and
`optionsSource` says where to get them: a REST endpoint the **browser** calls as the form renders.

```yaml
- id: country
  label: Country
  dataType: string
  stereotype: select
  optionsSource:
    url: https://restcountries.com/v3.1/all?fields=cca2,name
    itemsPath: ""              # the response root is already the array
    valuePath: cca2
    labelPath: name.common     # dot paths navigate nested JSON
```

| Property | Default | Meaning |
|---|---|---|
| `url` | — | The endpoint. Supports `${state.x}` interpolation against the form's own values |
| `method` | `GET` | HTTP method |
| `headers` | `{}` | Request headers, values interpolated |
| `body` | `""` | Request body template, interpolated, for non-`GET` methods |
| `itemsPath` | `""` | Dot path to the array inside the response (`data.countries`); blank means the response root **is** the array |
| `valuePath` | `value` | Dot path within each item to the option value |
| `labelPath` | `label` | Dot path within each item to the option label |
| `proxy` | `false` | Fetch through the server instead of from the browser |

A field declares **either** `options` **or** `optionsSource`, never both — a definition that
declares both is rejected.

Because `url`, `headers` and `body` interpolate `${state.x}`, one field's choices can depend on
another's answer, and the list refetches when that answer changes:

```yaml
optionsSource:
  url: /api/cities?country=${state.country}
  valuePath: id
  labelPath: name
```

The engine only carries the descriptor — it never calls the endpoint. The fetch is the renderer's,
which is [mateu's `@RestOptions` / `RestDataSource`](https://mateu.io/java-ui-definition/annotations/rest-options/)
machinery: a form talking to any REST API without the backend in the middle.

:::caution[Who fetches, and what that costs]
By default the **browser** calls the endpoint, so it must be reachable from there and allow CORS
from wherever the UI is served, and a credential in `headers` is a credential you have handed to
the client.

`proxy: true` moves the fetch to the **server**: no CORS, server-to-server, and a
`${secret.X}` placeholder in the url or a header is resolved there — from a `SecretsProvider` bean
or the environment variable of that name — instead of travelling to the browser. Use it for
anything authenticated, and keep the direct mode for public endpoints.

```yaml
optionsSource:
  url: https://pms.internal/hotels?token=${secret.PMS_TOKEN}
  valuePath: code
  labelPath: name
  proxy: true
```

What the server fetches is only ever what **this stored definition** declares. The task page tells
mateu so by implementing `RestSourceSupplier`, which is how a view assembled at runtime declares
what an annotated one declares with `@RestOptions` — mateu never takes a proxied endpoint from the
request, or the proxy would be an open relay.
:::

### What the form shows: `output` fields and prefilled answers

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/9jiO6m0H_0I" title="EventConductor 2.52 · Forms: output fields and prefilled answers" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor in N minutes</em> · What's new in 2.52 (2:01) · English, with English and Spanish subtitles</p>
</div>

A person deciding something usually needs to see what they are deciding on — the guest, the amount,
the reason — and those are already process variables. The `USER_TASK` hands the task every process
variable, and the form uses them two ways, both matched by **field id = variable name**:

- An **`output: true`** field shows the variable, **read-only**. It is never part of what completing
  the task submits: a value posted under its id is dropped, like a name the form does not declare,
  so the form can never overwrite the variable it displays. It cannot be `required`.
- An **input** field whose id matches a variable **starts from that value**, so the person corrects
  it instead of typing it again. Whatever they leave there is submitted as their answer.

An answer already saved on the task wins over the variable; a `bool` field with nothing to start from
opens as `false`. A variable that is still encrypted (the forms engine has no key to open it) is not
shown.

```yaml
name: Approve a refund
fields:
  - id: guestName
    label: Guest
    dataType: string
    output: true
  - id: refundAmount
    label: Amount to refund
    dataType: money             # starts from the process's refundAmount; the approver may lower it
    required: true
  - id: approved
    label: Approve the refund?
    dataType: bool
    required: true
```

### Headers, notices and web components: display elements

A form is more than its questions: a heading that says what the task is about, a warning about a
policy, the guest's own words, a picture, a widget your team already has. Those go in the same ordered
`fields` list, as entries with an **`element`**. A display element is **shown, never asked**: it is
never submitted (a value posted under its id is dropped), never becomes a process variable, and cannot
be `required` or an `output`. It still needs an `id`, unique within the form.

| `element` | Properties | Renders |
|---|---|---|
| `header` | `text`, `level` (1–4, default 2) | A heading |
| `paragraph` | `text` | Plain text |
| `markdown` | `text` | Markdown, sanitized |
| `quote` | `text`, `description` (who said it) | A quotation |
| `notice` | `text`, `theme` (`info` default, `success`, `warning`, `error`) | A callout |
| `badge` | `text`, `theme` (as a notice's) | A short label, as a pill |
| `card` | `label` (title), `description` (subtitle), `text` (body, Markdown) | A card |
| `divider` | — | A horizontal rule |
| `image` | `src` (relative to this server, or http(s)), `label` (alt text) | A picture |
| `component` | `tag`, `attributes`, `answer` | A web component the operator registered (below) |

**What the server checks in an answer.** Whatever the browser did, completing a task checks every answer against its field: a `required` one must be there, the value must read as the field's `dataType` (`integer`, `number`, `money`, `bool`, `date`, `time`, `dateTime` — an `integer` that reads `five` is refused) and, when the field declares `options`, be one of them. A refused answer leaves the task open: the console shows the message, REST answers 400.

**Process variables in the text.** `${name}` in a `text` (or in a component's attribute value) is
replaced by the task's process variable of that name, empty when there is none. It is always shown
**as text**: a variable never becomes markup, a script or an expression, whatever it contains — in a
`markdown` element its value is escaped, so `<b>` in a guest's name reads as `<b>`. A variable that is
still encrypted is not shown. `$${name}` is the literal text `${name}`, and stays literal text: neither it nor a variable's value written right after a `$` is ever evaluated by the page.

**Process variables in an image's url.** `${name}` in an `image`'s `src` is replaced by the variable
too, **URL-encoded** (so a `/` or a `?` in it cannot change the path or add a query), and the address
it makes must then be relative to this server or `https://` — otherwise a warning is shown instead of
the image. A variable can fill a part of the address, never decide which host the browser loads from
(the browser would send the person's cookies and IP address there) nor downgrade it to plain http:
`src: /maps/${room}.png` works, `src: ${pictureUrl}` does not. An address without a variable is used as
written.

```yaml
name: Booking approval
fields:
  - id: title
    element: header
    text: Booking ${bookingId} for ${guest}
  - id: policy
    element: notice
    theme: warning
    text: Bookings over 5 rooms need a deposit of 30%.
  - id: request
    element: quote
    text: We arrive late, around midnight. Please keep the rooms.
    description: the guest, by email
  - id: checklist
    element: markdown
    text: "**Before approving**\n\n- deposit received\n- group rate applied"
  - id: line
    element: divider
  - id: score
    element: component
    tag: star-rating
    attributes:
      value: ${loyaltyScore}
      max: "5"
  - id: approved
    label: Approve this booking
    dataType: bool
    required: true
```

### Side by side: `row`

Consecutive entries with the same `row` are laid out **side by side**, sharing the width equally and
wrapping onto the next line when the screen is too narrow for them; every other entry takes a line of
its own. Any entry may have one: input fields, outputs and display elements alike. Rows are about what
is next to what, so they group **consecutive** entries only: an entry with another row (or none) in
between starts a new one.

```yaml
name: Guest details
fields:
  - id: firstName
    label: First name
    dataType: string
    row: name
  - id: lastName
    label: Last name
    dataType: string
    row: name
  - id: vip
    element: badge
    text: VIP
    theme: success
    row: status
  - id: stay
    element: card
    label: Stay ${bookingId}
    description: ${checkIn} to ${checkOut}
    text: "**Room** ${room} · ${guests} guests"
    row: status
```

#### Web components and who decides what they load

A `component` element shows a custom element (its `tag` must contain a hyphen) with the `attributes`
the definition gives it. The definition never says where the element's **script** comes from: the
operator registers each tag with the JavaScript module that defines it, and only a registered tag is
rendered.

```properties
forms.web-components.star-rating=/components/star-rating.js
```

The module url is relative to the application (served from its static resources) or `https://`. A tag
that is not registered (or a framework element, `mateu-*`) shows a warning in its place instead. The
schema refuses event-handler attributes (`on…`), `style`, and the attributes that load or run code
(`import`, `src`, `srcset`, `href`, `srcdoc`, `formaction`, `action`, `is`, `slot`). So whoever may edit
a form decides what a task page shows, but never what code it runs: that list is the operator's.

#### Web components that answer

A `component` with **`answer: true`** is a question, not a decoration: the custom element produces the
answer, which is submitted under the entry's `id` and becomes the process variable of that name, like
an input field's. It may have a `label` and a `description`, be `required`, declare a `dataType`
(`string` by default; `integer`, `number`, `bool`, `date`, `time` or `dateTime`) and `options`. Its `id`
must be a plain name (letters, digits and `_`).

```yaml
name: Stay feedback
fields:
  - id: rating
    element: component
    tag: star-rating
    answer: true
    label: How was the stay?
    dataType: integer
    required: true
    attributes:
      max: "5"
  - id: comment
    label: Anything to add?
    dataType: string
    stereotype: textarea
```

The contract with the element is two things:

- it **receives** the current answer in its `value` attribute (the answer already saved, else the
  process variable of the same id, else nothing), kept up to date as the answer changes;
- it **reports** a new answer by dispatching a `value-changed` event whose `detail.value` is the value
  (`detail` itself may be the value, a string, number or boolean).

```js
this.dispatchEvent(new CustomEvent("value-changed", { detail: { value: 4 }, bubbles: true, composed: true }));
```

The element only listens while the person may answer (they hold the open task); otherwise it gets a
`readonly` attribute. What it reports is **checked on the server** like any submitted value — the
element is code running in the browser, not a trusted source: a `required` one must have an answer, the
value must be a valid `dataType` (an `integer` that reads `five` is refused) and, with `options`, one of
them. The same rules apply when the task is completed over REST. The security model above does not
change: the tag must be registered by the operator, and the attribute list is filtered the same way.
On the *Tasks v2* page an answering component is shown read-only; it is answered on the task's own page.

## Loading form definitions

Forms reach the engine two ways: from **directories on disk**, and from **Git repositories**. Both
run at startup, and both work the same in memory and in JPA mode. (There is no classpath loading
for forms — a `src/main/resources/forms/` directory is not read, unlike `classpath:/workflows/` on
the engine side.)

Every form is **validated when it is stored**, whichever store holds it (memory, JPA or MongoDB) and however it arrives (directory, Git, the editor, MCP): against the form schema — at least one field, known `dataType`s and stereotypes — and for duplicate field ids. An import skips an invalid file and reports why; the others are imported.

A Git import can also be re-run on demand with the MCP tool `importFormsFromGit` ("Import the
latest form definitions from Git") or by a webhook.

## Drawing a form

A `*.form.yaml` only defines a form: what is asked. Its entries are shown one under another, or side by side
with [`row`](#side-by-side-row). To arrange them any further, put a `.ui.yaml` with the same name next to it:

```
forms/
  booking-approval.form.yaml   # what is asked
  booking-approval.ui.yaml     # how it looks
```

```yaml
layout:
  type: FormLayout
  maxColumns: 2
  content:
    - type: Card
      title: { type: Text, text: Decision }
      content: { type: FormField, id: approved, label: Approve this booking, dataType: bool }
    - { type: FormField, id: comment, label: Comment, dataType: string }
```

A `.ui.yaml` is a [Mateu](https://github.com/miguelperezcolom/mateu) UI, of any kind. The engine reads only the one
named after a form, with that form, and ignores the rest. `layout:` can be left out, with its tree as the whole file, as Mateu's editor writes it. In both IDE plugins, **EventConductor: Draw with Mateu** on
a form creates it, with every entry of the form in it, and opens it; with Mateu's plugin installed that is its
visual editor.

- **The form decides.** A `FormField` in the drawing is a reference by `id`. The label, the type, whether it is
  required or read-only come from the form; what the drawing says of them is for the editor's canvas.
- **Nothing gets lost.** An entry of the form that the drawing leaves out is shown below it.
- **It only arranges.** `VerticalLayout`, `HorizontalLayout`, `FormLayout`, `FormRow`, `FormSection`,
  `FormSubSection`, `Card`, `TabLayout`, `AccordionLayout` and `Details`, with `Text` and `Separator` between them.
  Anything else — a button, a listing, a custom element — or a field the form does not have is an error, in the import
  and in the Maven plugin's `validate`. Styles are not applied, and text is shown as written.

Editing a form in the admin UI keeps its drawing. Removing the `.ui.yaml` removes it on the next import.

## Importing from a directory

```yaml
forms:
  directory-import:
    directories:
      - /definitions/forms
```

or, in the standalone app, `FORMS_DEFINITIONS_DIRS=/definitions/forms` (comma-separated).

Each directory is scanned recursively for `.json` / `.yaml` / `.yml` / `.form.yaml` files, and every
file that has both `name` and `fields` is imported — so a directory holding workflow definitions
next to forms is harmless. A `*.form.yaml` (or `.ecform`) says by its name that it is a form: without
those two it is an error. A directory that is not there is reported as an error rather than passed
over in silence.

Forms removed from the directory are **deleted** on the next import, tracked separately per
directory, and only ever forms that this import created.

:::tip[Directory or Git?]
Git import reads what is **committed**; a directory is read as it is. Point the engine at a
directory while authoring a form, at a repository when shipping it.
:::

## Importing from Git

The forms engine can clone one or more Git repositories at startup and import every `.json` / `.yaml` / `.yml` / `.form.yaml` file that contains a valid form definition (i.e. has both `name` and `fields` fields).

### Configuration

```yaml
forms:
  git-import:
    repositories:
      - url: https://github.com/your-org/form-defs.git
        branch: main          # optional, defaults to "main"
        username: my-user     # optional — for HTTPS with token auth
        password: ghp_xxx     # optional — personal access token
```

Multiple repositories are supported. Each is cloned into a temporary directory, scanned recursively, and deleted immediately after import.

### Startup import

Repositories are imported automatically on startup by `FormGitImportRunner`. If a definition with the same ID already exists it is overwritten (upsert). Definitions without an `id` get one assigned automatically.

### GitHub webhook

To re-import form definitions automatically after a push or merge, configure the forms engine as a GitHub webhook receiver.

**`application.yml`:**

```yaml
forms:
  git-import:
    webhook-secret: mysecret   # same value you set in GitHub repo settings; without it, see below
    repositories:
      - url: https://github.com/your-org/form-defs.git
        branch: main
```

**GitHub setup:** in your definitions repository go to *Settings → Webhooks → Add webhook* and fill in:

| Field | Value |
|---|---|
| Payload URL | `https://your-server/forms/webhooks/github` |
| Content type | `application/json` |
| Secret | same value as `forms.git-import.webhook-secret` |
| Events | *Just the push event* |

**Behaviour:**

- The endpoint responds **202 Accepted** immediately so GitHub's 10-second delivery timeout is never hit.
- The import runs in the background; progress is logged at `INFO` level.
- If `webhook-secret` is set, the `X-Hub-Signature-256` header is verified using HMAC-SHA256. Requests with a missing or invalid signature are rejected with `401 Unauthorized`.
- If `webhook-secret` is blank, the webhook is refused with `401 Unauthorized` (since 2.28.0) unless the application is protected by Spring Security or `workflow.message-api.allow-anonymous=true` — the same rule as the engine's REST API.
- A body over `workflow.rest.max-body-bytes` (16 MiB) is refused unread with `413`.

## Visual form editor

The platform UI includes a **visual form editor** for building forms without writing the definition by hand: add and reorder fields, set their data type and stereotype, and — for the stereotypes that pick from a list — edit the value/label pairs of their choices, add display elements (headers, paragraphs, Markdown, quotes, notices, badges, cards, dividers, images, web components — including ones that answer) from *Add element*, put entries side by side with *Row*, with a live preview that renders the form as the user will see it. Changes are persisted back as JSON definitions as you make them.

Open it from the management UI under **Form definitions**: a definition's detail has **Visual editor**, and the list has **New in visual editor**, which creates a form (with a heading, so it is valid from the first save) and opens it. A form imported from git or a directory is replaced by the next import of its file — the editor says so above the canvas: to keep a change to one, commit the form where its definition lives.
