# Form content elements: headers, notices, quotes, web components

Owner request (2026-12-17): forms should carry more than questions — web components, headers, quotes,
notices… "un poco lo mismo que ya soporta mateu".

## What Mateu offers, and what we take

Mateu renders non-input content with `Text` (h1–h6, p), `Markdown` (sanitized), `Notice`
(info/success/warning/danger), `Separator`, `Image`, `Badge`, `Card`… and custom web components through
`Element` with an `import` attribute (the module is loaded the first time the tag is used). In Mateu the
author of a screen is the developer; here it is whoever edits a form definition, so the set is smaller
and every element is constrained: header, paragraph, markdown, quote, notice, divider, image, component.
Badges, cards and layouts are left out until someone needs them.

## Model

A form keeps its ordered `fields` list. An entry with `element` set is a display element; without it, an
input field exactly as before (backward compatible: no existing definition changes meaning).

| `element` | properties |
|---|---|
| header | `text`, `level` 1–4 (default 2) |
| paragraph | `text` |
| markdown | `text` |
| quote | `text`, `description` (attribution) |
| notice | `text`, `theme` info/success/warning/error |
| divider | — |
| image | `src` (relative or http(s)), `label` (alt) |
| component | `tag` (custom element name, with a hyphen), `attributes` (map) |

Rules (schema + `Field.asks()`): a display element needs an `id` (unique, it is also the JPA key) but no
`label`/`dataType`; it is never required, never an output, has no options; it is never submitted (a
value posted under its id is dropped by `FormSubmission`), never prefilled, never validated.

Persistence: one JSON column `field_entity.display_element` (forms Flyway `V11`), like `options`.

## Text and variables

`${name}` → the task's process variable (unsealed only), replaced **server-side** (`FormDisplay`). The web
renderer itself interpolates `${…}` in the texts it receives, so everything sent is escaped for it
(`\` → `\\`, `${` → `\${`, which Mateu ≥ 3.0.0 reads as literals): neither the author's text nor a value is
ever evaluated. In Markdown a value is backslash-escaped (Markdown specials), so it reads as text; the
author's own Markdown is rendered by Mateu's sanitizing Markdown element.

## Web components: the security model

- The definition names only the `tag` and its `attributes`.
- The script is the operator's: `forms.web-components.<tag>=<module url>` (relative to the application or
  `https://`). The server adds the `import` attribute from that registry; an unregistered tag, a
  framework tag (`mateu-*`) or a non-https absolute module renders a warning notice instead.
- Attributes: names `^[a-z][a-z0-9-]*$`; `on…`, `style`, `import`, `src`, `srcset`, `href`, `srcdoc`,
  `formaction`, `action`, `is`, `slot` refused by the schema and filtered again at render (a stored form
  outlives the schema it was saved under). Values are interpolated like text (escaped).
- So editing a form decides what a task page *shows*, never what code it *runs*.

## Editors

- Visual form editor (`eventconductor-form-editor`): *Add element* palette, per-kind properties, preview.
- The admin console's generic CRUD cannot edit a map nested in a row, and Mateu's instance factory
  drops one when it rebuilds the saved form; `Forms.keepComponentAttributes` restores each component's
  stored attributes by entry id when a save from there carries none.

## Not done (yet)

- Binding a component's events back into answers (a component that *asks*): today components only show.
- Badges/cards/columns layouts.
- Interpolation in `image.src` (kept literal on purpose).
