import { customElement, property, state } from "lit/decorators.js";
import { css, html, LitElement, nothing } from "lit";
import { neutralButtonStyles, iconPlus, iconClose, iconUp, iconDown } from "./neutralChrome";

// ── Domain types ─────────────────────────────────────────────────────────────

/**
 * Field data types, kept in sync with the engine's form schema
 * (modules/forms-engine/src/main/resources/form-schema.json → $defs/Field/properties/dataType).
 */
const DATA_TYPES = [
    "integer", "string", "number", "date", "time", "dateTime", "bool", "array", "file",
    "status", "money", "component", "menu", "range", "action", "actionGroup", "dateRange",
] as const;
type DataType = typeof DATA_TYPES[number];

/**
 * Visual / input stereotypes, kept in sync with the engine's form schema
 * (…/form-schema.json → $defs/Field/properties/stereotype). Default is "regular".
 */
const STEREOTYPES = [
    "regular", "radio", "checkbox", "textarea", "toggle", "combobox", "select", "email",
    "password", "richText", "listBox", "html", "markdown", "image", "icon", "link", "money",
    "grid", "color", "choice", "popover", "slider", "button", "stars",
] as const;
type Stereotype = typeof STEREOTYPES[number];
const DEFAULT_STEREOTYPE: Stereotype = "regular";

/**
 * Stereotypes that pick from a fixed list, and so are the ones a field's choices are for. Kept in
 * sync with the engine's form schema (…/form-schema.json → $defs/Field/properties/options).
 */
const OPTION_STEREOTYPES: readonly Stereotype[] = ["radio", "select", "combobox", "listBox", "choice"];

/** One choice of a field that picks from a list: what is submitted, and what the user reads. */
interface FormOption {
    value: string;
    label?: string | null;
}

/**
 * Where a field's choices are fetched from instead of listing them: a REST endpoint the browser
 * calls as the form renders (…/form-schema.json → $defs/Field/properties/optionsSource).
 */
interface FormOptionsSource {
    url: string;
    method?: string | null;
    headers?: Record<string, string> | null;
    body?: string | null;
    itemsPath?: string | null;
    valuePath?: string | null;
    labelPath?: string | null;
    proxy?: boolean | null;
}

/**
 * Display elements: shown, never asked — never submitted, never a process variable. Kept in sync with
 * the engine's form schema (…/form-schema.json → $defs/Field/properties/element).
 */
const ELEMENTS = ["header", "paragraph", "markdown", "quote", "notice", "badge", "card", "divider", "image", "component"] as const;
type ElementKind = typeof ELEMENTS[number];
const ELEMENT_LABELS: Record<ElementKind, string> = {
    header: "Header", paragraph: "Paragraph", markdown: "Markdown", quote: "Quote", notice: "Notice",
    badge: "Badge", card: "Card", divider: "Divider", image: "Image", component: "Web component",
};
/** The elements whose content is a text, which may show process variables as ${name}. */
const TEXT_ELEMENTS: readonly ElementKind[] = ["header", "paragraph", "markdown", "quote", "notice", "badge", "card"];
/** The data types a web component that answers may report (as text). */
const ANSWER_TYPES = ["string", "integer", "number", "bool", "date", "time", "dateTime"] as const;
const NOTICE_THEMES = ["info", "success", "warning", "error"] as const;

interface FormField {
    id: string;
    label?: string | null;
    dataType?: DataType | null;
    /** Set for a display element; absent for an input field. */
    element?: ElementKind | null;
    text?: string | null;
    level?: number | null;
    theme?: string | null;
    tag?: string | null;
    attributes?: Record<string, string> | null;
    src?: string | null;
    /** Entries with the same row, one after another, are shown side by side. */
    row?: string | null;
    /** A web component that answers like an input field (submitted under its id). */
    answer?: boolean | null;
    stereotype?: Stereotype | null;
    required?: boolean | null;
    description?: string | null;
    /** Shown, not asked: displays the process variable of the same id, read-only, never submitted. */
    output?: boolean | null;
    options?: FormOption[] | null;
    optionsSource?: FormOptionsSource | null;
}

interface FormDefinition {
    id?: string | null;
    name: string;
    description?: string | null;
    fields: FormField[];
    /** Who may work on a task showing this form: OAuth scopes / roles the caller must hold (all of them). */
    requiredScopes?: string[];
    requiredRoles?: string[];
}

/** "a, b , c" → ["a","b","c"]: a comma-separated list typed in an input. */
function parseList(text: string): string[] {
    return text.split(",").map(s => s.trim()).filter(Boolean);
}

const EMPTY_FORM: FormDefinition = { name: "New Form", fields: [] };

/** A blank field with a fresh id unique within the current set. */
function newField(existing: FormField[]): FormField {
    let n = existing.length + 1;
    const ids = new Set(existing.map(f => f.id));
    while (ids.has("field" + n)) n++;
    return { id: "field" + n, label: "Field " + n, dataType: "string", stereotype: "regular", required: false };
}

/** A new display element of the given kind, with a fresh id and content that reads as a placeholder. */
function newElement(existing: FormField[], kind: ElementKind): FormField {
    let n = 1;
    const ids = new Set(existing.map(f => f.id));
    while (ids.has(kind + n)) n++;
    const id = kind + n;
    switch (kind) {
        case "header": return { id, element: kind, text: "Section title", level: 2 };
        case "notice": return { id, element: kind, text: "Something the person should know", theme: "info" };
        case "badge": return { id, element: kind, text: "New", theme: "info" };
        case "card": return { id, element: kind, label: "Card title", text: "What the card says, in **Markdown**" };
        case "image": return { id, element: kind, src: "/images/example.png", label: "Describe the image" };
        case "component": return { id, element: kind, tag: "my-component", attributes: {} };
        case "divider": return { id, element: kind };
        default: return { id, element: kind, text: kind === "markdown" ? "Some **Markdown** text" : "Some text" };
    }
}

/** "a=1\nb=${x}" ⇄ { a: "1", b: "${x}" }: a component's attributes, one per line. */
function attributesToText(attributes: Record<string, string> | null | undefined): string {
    return Object.entries(attributes ?? {}).map(([k, v]) => k + "=" + v).join("\n");
}
function textToAttributes(text: string): Record<string, string> {
    const out: Record<string, string> = {};
    for (const line of text.split("\n")) {
        const at = line.indexOf("=");
        if (at > 0) out[line.slice(0, at).trim()] = line.slice(at + 1).trim();
    }
    return out;
}

// ── Component ─────────────────────────────────────────────────────────────────

@customElement("eventconductor-form-editor")
export class EventConductorFormEditor extends LitElement {

    /** JSON string of the FormDefinition. */
    @property() value = '{"name":"New Form","fields":[]}';

    /** When true, all editing interactions are disabled — the editor becomes a read-only view. */
    @property({ type: Boolean }) readOnly = false;

    /**
     * Drops the expand button. Inside an IDE editor pane the component already fills everything it
     * is allowed to fill, so "expand" either does nothing visible or fights the host's own layout.
     * The app, where the editor sits in a page among other things, leaves it on. Mirrors the graph.
     */
    @property({ type: Boolean, attribute: "no-expand" }) noExpand = false;

    /** Reflected so `:host([dark])` maps the theme onto the host's Lumo dark palette. */
    @property({ type: Boolean, reflect: true }) dark = false;

    @state() private form: FormDefinition = { name: "New Form", fields: [] };
    /** Which field row is expanded for editing (its id), or null when the list is collapsed. */
    @state() private editingId: string | null = null;
    /** Split view: show the live preview beside the editor. Off in a very narrow host. */
    @state() private showPreview = true;
    @state() private fullscreen = false;

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    updated(changed: Map<string, unknown>) {
        if (changed.has("value")) {
            try {
                const parsed = JSON.parse(this.value) as FormDefinition;
                this.form = normalise(parsed);
            } catch {
                /* keep previous — a transient invalid value must not blank the editor */
            }
        }
    }

    // ── Mutation helpers ──────────────────────────────────────────────────────

    /** Serialise the current form back out in the schema's JSON shape and notify the host. */
    private emit() {
        const json = JSON.stringify(serialise(this.form), null, 2);
        this.dispatchEvent(new CustomEvent("value-changed", { detail: { value: json }, bubbles: true, composed: true }));
    }

    private updateForm(patch: Partial<FormDefinition>) {
        this.form = { ...this.form, ...patch };
        this.emit();
    }

    private updateField(index: number, patch: Partial<FormField>) {
        const fields = this.form.fields.map((f, i) => (i === index ? { ...f, ...patch } : f));
        this.form = { ...this.form, fields };
        this.emit();
    }

    /** Every option edit goes through here, so one path patches the list and emits. */
    private updateOptions(fieldIndex: number, mutate: (options: FormOption[]) => FormOption[]) {
        if (this.readOnly) return;
        const field = this.form.fields[fieldIndex];
        this.updateField(fieldIndex, { options: mutate([...(field.options ?? [])]) });
    }

    private addOption(fieldIndex: number) {
        this.updateOptions(fieldIndex, options => [...options, { value: "" }]);
    }

    private updateOption(fieldIndex: number, index: number, patch: Partial<FormOption>) {
        this.updateOptions(fieldIndex, options =>
            options.map((option, j) => (j === index ? { ...option, ...patch } : option)));
    }

    private removeOption(fieldIndex: number, index: number) {
        this.updateOptions(fieldIndex, options => options.filter((_, j) => j !== index));
    }

    private moveOption(fieldIndex: number, index: number, delta: number) {
        this.updateOptions(fieldIndex, options => {
            const to = index + delta;
            if (to < 0 || to >= options.length) return options;
            const [moved] = options.splice(index, 1);
            options.splice(to, 0, moved);
            return options;
        });
    }

    private addField() {
        if (this.readOnly) return;
        const field = newField(this.form.fields);
        this.form = { ...this.form, fields: [...this.form.fields, field] };
        this.editingId = field.id;
        this.emit();
    }

    private addElement(kind: string) {
        if (this.readOnly || !(ELEMENTS as readonly string[]).includes(kind)) return;
        const element = newElement(this.form.fields, kind as ElementKind);
        this.form = { ...this.form, fields: [...this.form.fields, element] };
        this.editingId = element.id;
        this.emit();
    }

    private removeField(index: number) {
        if (this.readOnly) return;
        const removed = this.form.fields[index];
        this.form = { ...this.form, fields: this.form.fields.filter((_, i) => i !== index) };
        if (this.editingId === removed?.id) this.editingId = null;
        this.emit();
    }

    private moveField(index: number, delta: number) {
        if (this.readOnly) return;
        const target = index + delta;
        if (target < 0 || target >= this.form.fields.length) return;
        const fields = [...this.form.fields];
        const [f] = fields.splice(index, 1);
        fields.splice(target, 0, f);
        this.form = { ...this.form, fields };
        this.emit();
    }

    private toggleEditing(id: string) {
        this.editingId = this.editingId === id ? null : id;
    }

    private toggleFullscreen() {
        if (this.fullscreen) {
            if (document.fullscreenElement === this) document.exitFullscreen();
        } else {
            this.requestFullscreen?.().catch(() => { /* not allowed here — leave inline */ });
        }
    }

    connectedCallback() {
        super.connectedCallback();
        this.fsHandler = () => { this.fullscreen = document.fullscreenElement === this; };
        document.addEventListener("fullscreenchange", this.fsHandler);
    }

    disconnectedCallback() {
        super.disconnectedCallback();
        if (this.fsHandler) document.removeEventListener("fullscreenchange", this.fsHandler);
    }

    private fsHandler?: () => void;

    // ── Render ────────────────────────────────────────────────────────────────

    render() {
        const ro = this.readOnly;
        return html`
            <div class="root ${this.fullscreen ? "fullscreen" : ""}">
                <div class="viewbar">
                    <span class="title">Form editor</span>
                    <span class="spacer"></span>
                    <button class="vbtn" @click="${() => (this.showPreview = !this.showPreview)}"
                            title="${this.showPreview ? "Hide preview" : "Show preview"}">
                        ${this.showPreview ? "Hide preview" : "Show preview"}
                    </button>
                    ${this.noExpand ? nothing : html`
                        <button class="vbtn" @click="${() => this.toggleFullscreen()}"
                                title="${this.fullscreen ? "Exit full screen" : "Full screen"}">
                            ${this.fullscreen ? "Exit" : "Expand"}
                        </button>`}
                </div>
                <div class="body ${this.showPreview ? "split" : ""}">
                    <div class="editor">
                        ${this.renderFormMeta(ro)}
                        ${this.renderFieldList(ro)}
                    </div>
                    ${this.showPreview ? html`<div class="preview">${this.renderPreview()}</div>` : nothing}
                </div>
            </div>`;
    }

    private renderFormMeta(ro: boolean) {
        return html`
            <div class="section">
                <label class="lbl">Name</label>
                <input class="inp" ?readonly="${ro}" .value="${this.form.name ?? ""}"
                       @input="${(e: Event) => this.updateForm({ name: (e.target as HTMLInputElement).value })}"/>
                <label class="lbl">Description</label>
                <textarea class="inp" rows="2" ?readonly="${ro}" .value="${this.form.description ?? ""}"
                          @input="${(e: Event) => this.updateForm({ description: (e.target as HTMLTextAreaElement).value })}"></textarea>
                <label class="lbl" title="Who may work on a task showing this form: a caller must hold every one of these roles. Comma-separated; empty means anyone.">Required roles</label>
                <input class="inp" ?readonly="${ro}" placeholder="e.g. reception, admin" .value="${(this.form.requiredRoles ?? []).join(", ")}"
                       @change="${(e: Event) => this.updateForm({ requiredRoles: parseList((e.target as HTMLInputElement).value) })}"/>
                <label class="lbl" title="A caller must hold every one of these OAuth scopes to work on the task. Comma-separated; empty means anyone.">Required scopes</label>
                <input class="inp" ?readonly="${ro}" placeholder="e.g. bookings:write" .value="${(this.form.requiredScopes ?? []).join(", ")}"
                       @change="${(e: Event) => this.updateForm({ requiredScopes: parseList((e.target as HTMLInputElement).value) })}"/>
            </div>`;
    }

    private renderFieldList(ro: boolean) {
        return html`
            <div class="section">
                <div class="section-head">
                    <span class="lbl">Fields (${this.form.fields.length})</span>
                    ${ro ? nothing : html`
                        <span class="add-group">
                            <select class="inp add-element" title="Add a display element: shown, never asked"
                                    @change="${(e: Event) => { const sel = e.target as HTMLSelectElement; this.addElement(sel.value); sel.value = ""; }}">
                                <option value="" selected>+ Add element…</option>
                                ${ELEMENTS.map(k => html`<option value="${k}">${ELEMENT_LABELS[k]}</option>`)}
                            </select>
                            <button class="nbtn primary" @click="${() => this.addField()}">
                                ${iconPlus} Add field
                            </button>
                        </span>`}
                </div>
                ${this.form.fields.length === 0
                    ? html`<div class="empty">No fields yet.${ro ? "" : " Use “Add field” to start."}</div>`
                    : this.form.fields.map((f, i) => this.renderFieldRow(f, i, ro))}
            </div>`;
    }

    private renderFieldRow(f: FormField, i: number, ro: boolean) {
        const open = this.editingId === f.id;
        return html`
            <div class="field-row ${open ? "open" : ""}">
                <div class="field-head" @click="${() => this.toggleEditing(f.id)}">
                    <span class="field-caret">${open ? "▾" : "▸"}</span>
                    <span class="field-name">${f.element ? elementTitle(f) : (f.label || f.id)}</span>
                    <span class="field-meta">${f.element ? ELEMENT_LABELS[f.element] + (f.element === "component" && f.answer ? " · answers" : " · shown, not asked") + (f.row ? " · row " + f.row : "") : html`${f.dataType}${f.stereotype && f.stereotype !== DEFAULT_STEREOTYPE ? " · " + f.stereotype : ""}${f.required ? " · required" : ""}${f.output ? " · output" : ""}`}</span>
                    <span class="spacer"></span>
                    ${ro ? nothing : html`
                        <button class="icon-btn" title="Move up" ?disabled="${i === 0}"
                                @click="${(e: Event) => { e.stopPropagation(); this.moveField(i, -1); }}">${iconUp}</button>
                        <button class="icon-btn" title="Move down" ?disabled="${i === this.form.fields.length - 1}"
                                @click="${(e: Event) => { e.stopPropagation(); this.moveField(i, 1); }}">${iconDown}</button>
                        <button class="icon-btn danger" title="Remove"
                                @click="${(e: Event) => { e.stopPropagation(); this.removeField(i); }}">${iconClose}</button>`}
                </div>
                ${open ? this.renderFieldEditor(f, i, ro) : nothing}
            </div>`;
    }

    private renderFieldEditor(f: FormField, i: number, ro: boolean) {
        if (f.element) return this.renderElementEditor(f, i, ro);
        return html`
            <div class="field-body">
                <div class="grid2">
                    <div>
                        <label class="lbl">ID</label>
                        <input class="inp" ?readonly="${ro}" .value="${f.id}"
                               @input="${(e: Event) => this.updateField(i, { id: (e.target as HTMLInputElement).value })}"/>
                    </div>
                    <div>
                        <label class="lbl">Label</label>
                        <input class="inp" ?readonly="${ro}" .value="${f.label}"
                               @input="${(e: Event) => this.updateField(i, { label: (e.target as HTMLInputElement).value })}"/>
                    </div>
                    <div>
                        <label class="lbl">Data type</label>
                        <select class="inp" ?disabled="${ro}" .value="${f.dataType}"
                                @change="${(e: Event) => this.updateField(i, { dataType: (e.target as HTMLSelectElement).value as DataType })}">
                            ${DATA_TYPES.map(t => html`<option value="${t}" ?selected="${t === f.dataType}">${t}</option>`)}
                        </select>
                    </div>
                    <div>
                        <label class="lbl">Stereotype</label>
                        <select class="inp" ?disabled="${ro}" .value="${f.stereotype ?? DEFAULT_STEREOTYPE}"
                                @change="${(e: Event) => this.updateField(i, { stereotype: (e.target as HTMLSelectElement).value as Stereotype })}">
                            ${STEREOTYPES.map(s => html`<option value="${s}" ?selected="${s === (f.stereotype ?? DEFAULT_STEREOTYPE)}">${s}</option>`)}
                        </select>
                    </div>
                </div>
                <label class="checkline">
                    <input type="checkbox" ?disabled="${ro || !!f.output}" .checked="${!!f.required && !f.output}"
                           @change="${(e: Event) => this.updateField(i, { required: (e.target as HTMLInputElement).checked })}"/>
                    Required
                </label>
                <label class="checkline" title="Shows the process variable of the same id, read-only; never submitted">
                    <input type="checkbox" ?disabled="${ro}" .checked="${!!f.output}"
                           @change="${(e: Event) => {
                               const output = (e.target as HTMLInputElement).checked;
                               // An output is never submitted, so it cannot be required.
                               this.updateField(i, output ? { output, required: false } : { output });
                           }}"/>
                    Output (shows the process variable, read-only)
                </label>
                <label class="lbl">Description</label>
                <textarea class="inp" rows="2" ?readonly="${ro}" .value="${f.description ?? ""}"
                          @input="${(e: Event) => this.updateField(i, { description: (e.target as HTMLTextAreaElement).value })}"></textarea>
                ${this.renderRow(f, i, ro)}
                ${OPTION_STEREOTYPES.includes(f.stereotype ?? DEFAULT_STEREOTYPE)
                    ? this.renderChoices(f, i, ro) : nothing}
            </div>`;
    }

    /** The row an entry shares with its neighbours: same name, one after another → side by side. */
    private renderRow(f: FormField, i: number, ro: boolean) {
        return html`
            <label class="lbl">Row</label>
            <input class="inp" placeholder="(a line of its own)" ?readonly="${ro}" .value="${f.row ?? ""}"
                   @input="${(e: Event) => this.updateField(i, { row: (e.target as HTMLInputElement).value })}"/>
            <div class="hint">Entries with the same row, one after another, are shown side by side (wrapping on a narrow screen).</div>`;
    }

    /** A display element's own properties: only what its kind uses. */
    private renderElementEditor(f: FormField, i: number, ro: boolean) {
        const kind = f.element as ElementKind;
        const val = (e: Event) => (e.target as HTMLInputElement).value;
        return html`
            <div class="field-body">
                <div class="grid2">
                    <div>
                        <label class="lbl">ID</label>
                        <input class="inp" ?readonly="${ro}" .value="${f.id}"
                               @input="${(e: Event) => this.updateField(i, { id: val(e) })}"/>
                    </div>
                    <div>
                        <label class="lbl">Element</label>
                        <select class="inp" ?disabled="${ro}" .value="${kind}"
                                @change="${(e: Event) => this.updateField(i, { element: val(e) as ElementKind })}">
                            ${ELEMENTS.map(k => html`<option value="${k}" ?selected="${k === kind}">${ELEMENT_LABELS[k]}</option>`)}
                        </select>
                    </div>
                    ${kind === "header" ? html`
                        <div>
                            <label class="lbl">Level</label>
                            <select class="inp" ?disabled="${ro}" .value="${String(f.level ?? 2)}"
                                    @change="${(e: Event) => this.updateField(i, { level: Number(val(e)) })}">
                                ${[1, 2, 3, 4].map(l => html`<option value="${l}" ?selected="${l === (f.level ?? 2)}">${"H" + l}</option>`)}
                            </select>
                        </div>` : nothing}
                    ${kind === "notice" || kind === "badge" ? html`
                        <div>
                            <label class="lbl">Tone</label>
                            <select class="inp" ?disabled="${ro}" .value="${f.theme ?? "info"}"
                                    @change="${(e: Event) => this.updateField(i, { theme: val(e) })}">
                                ${NOTICE_THEMES.map(t => html`<option value="${t}" ?selected="${t === (f.theme ?? "info")}">${t}</option>`)}
                            </select>
                        </div>` : nothing}
                </div>
                ${TEXT_ELEMENTS.includes(kind) ? html`
                    <label class="lbl">Text</label>
                    <textarea class="inp" rows="${kind === "markdown" ? 5 : 2}" ?readonly="${ro}" .value="${f.text ?? ""}"
                              @input="${(e: Event) => this.updateField(i, { text: (e.target as HTMLTextAreaElement).value })}"></textarea>
                    <div class="hint">\${name} shows the process variable of that name, always as text.</div>` : nothing}
                ${kind === "card" ? html`
                    <label class="lbl">Title</label>
                    <input class="inp" ?readonly="${ro}" .value="${f.label ?? ""}"
                           @input="${(e: Event) => this.updateField(i, { label: val(e) })}"/>
                    <label class="lbl">Subtitle</label>
                    <input class="inp" ?readonly="${ro}" .value="${f.description ?? ""}"
                           @input="${(e: Event) => this.updateField(i, { description: val(e) })}"/>` : nothing}
                ${kind === "quote" ? html`
                    <label class="lbl">Who said it</label>
                    <input class="inp" ?readonly="${ro}" .value="${f.description ?? ""}"
                           @input="${(e: Event) => this.updateField(i, { description: val(e) })}"/>` : nothing}
                ${kind === "image" ? html`
                    <label class="lbl">Image url</label>
                    <input class="inp" placeholder="/images/map.png" ?readonly="${ro}" .value="${f.src ?? ""}"
                           @input="${(e: Event) => this.updateField(i, { src: val(e) })}"/>
                    <label class="lbl">Alt text</label>
                    <input class="inp" ?readonly="${ro}" .value="${f.label ?? ""}"
                           @input="${(e: Event) => this.updateField(i, { label: val(e) })}"/>
                    <div class="hint">Relative to this server, or http(s). \${name} puts a process variable in it, URL-encoded; the address must then be on this server or https.</div>` : nothing}
                ${kind === "component" ? html`
                    <label class="lbl">Custom element tag</label>
                    <input class="inp" placeholder="star-rating" ?readonly="${ro}" .value="${f.tag ?? ""}"
                           @input="${(e: Event) => this.updateField(i, { tag: val(e) })}"/>
                    <label class="lbl">Attributes (one name=value per line)</label>
                    <textarea class="inp" rows="3" ?readonly="${ro}" .value="${attributesToText(f.attributes)}"
                              @change="${(e: Event) => this.updateField(i, { attributes: textToAttributes((e.target as HTMLTextAreaElement).value) })}"></textarea>
                    <div class="hint">The script that defines the tag is the operator's to register (forms.web-components.&lt;tag&gt;); a tag that is not registered is not shown. No on… handlers, style, src or href.</div>
                    <label class="checkline" title="The element reports its value with a value-changed event (detail.value); it is submitted under this entry's id">
                        <input type="checkbox" ?disabled="${ro}" .checked="${!!f.answer}"
                               @change="${(e: Event) => {
                                   const answer = (e.target as HTMLInputElement).checked;
                                   this.updateField(i, answer ? { answer, dataType: f.dataType ?? "string" } : { answer, required: false });
                               }}"/>
                        Answers (its value is submitted, like an input field's)
                    </label>
                    ${f.answer ? html`
                        <div class="grid2">
                            <div>
                                <label class="lbl">Label</label>
                                <input class="inp" ?readonly="${ro}" .value="${f.label ?? ""}"
                                       @input="${(e: Event) => this.updateField(i, { label: val(e) })}"/>
                            </div>
                            <div>
                                <label class="lbl">Data type</label>
                                <select class="inp" ?disabled="${ro}" .value="${f.dataType ?? "string"}"
                                        @change="${(e: Event) => this.updateField(i, { dataType: val(e) as DataType })}">
                                    ${ANSWER_TYPES.map(t => html`<option value="${t}" ?selected="${t === (f.dataType ?? "string")}">${t}</option>`)}
                                </select>
                            </div>
                        </div>
                        <label class="checkline">
                            <input type="checkbox" ?disabled="${ro}" .checked="${!!f.required}"
                                   @change="${(e: Event) => this.updateField(i, { required: (e.target as HTMLInputElement).checked })}"/>
                            Required
                        </label>
                        <div class="hint">The id is the name the answer is submitted under: letters, digits and _ only.</div>` : nothing}` : nothing}
                ${this.renderRow(f, i, ro)}
            </div>`;
    }

    /**
     * The choices a picking field offers. Shown only for the stereotypes that take them, so the
     * panel says what the field actually has: switching a field to "radio" is what reveals it.
     */
    private renderChoices(f: FormField, i: number, ro: boolean) {
        const options = f.options ?? [];
        const fromRest = !!f.optionsSource;
        return html`
            <div class="choices">
                <div class="section-head">
                    <span class="lbl">Choices</span>
                    <select class="inp mode" ?disabled="${ro}" .value="${fromRest ? "rest" : "fixed"}"
                            @change="${(e: Event) => this.setChoicesMode(i, (e.target as HTMLSelectElement).value)}">
                        <option value="fixed" ?selected="${!fromRest}">listed here</option>
                        <option value="rest" ?selected="${fromRest}">from a REST endpoint</option>
                    </select>
                </div>
                ${fromRest ? this.renderOptionsSource(f.optionsSource!, i, ro) : this.renderFixedChoices(options, i, ro)}
            </div>`;
    }

    /** The endpoint descriptor. A field declares this or its own list, never both. */
    private renderOptionsSource(source: FormOptionsSource, i: number, ro: boolean) {
        const patch = (p: Partial<FormOptionsSource>) =>
            this.updateField(i, { optionsSource: { ...source, ...p }, options: undefined });
        return html`
            <label class="lbl">URL</label>
            <input class="inp" placeholder="https://api.example.com/countries" ?readonly="${ro}"
                   .value="${source.url ?? ""}"
                   @input="${(e: Event) => patch({ url: (e.target as HTMLInputElement).value })}"/>
            <div class="grid2">
                <div>
                    <label class="lbl">Items path</label>
                    <input class="inp" placeholder="(response root)" ?readonly="${ro}"
                           .value="${source.itemsPath ?? ""}"
                           @input="${(e: Event) => patch({ itemsPath: (e.target as HTMLInputElement).value })}"/>
                </div>
                <div>
                    <label class="lbl">Method</label>
                    <input class="inp" placeholder="GET" ?readonly="${ro}" .value="${source.method ?? ""}"
                           @input="${(e: Event) => patch({ method: (e.target as HTMLInputElement).value })}"/>
                </div>
                <div>
                    <label class="lbl">Value path</label>
                    <input class="inp" placeholder="value" ?readonly="${ro}" .value="${source.valuePath ?? ""}"
                           @input="${(e: Event) => patch({ valuePath: (e.target as HTMLInputElement).value })}"/>
                </div>
                <div>
                    <label class="lbl">Label path</label>
                    <input class="inp" placeholder="label" ?readonly="${ro}" .value="${source.labelPath ?? ""}"
                           @input="${(e: Event) => patch({ labelPath: (e.target as HTMLInputElement).value })}"/>
                </div>
            </div>
            <label class="checkline">
                <input type="checkbox" ?disabled="${ro}" .checked="${!!source.proxy}"
                       @change="${(e: Event) => patch({ proxy: (e.target as HTMLInputElement).checked })}"/>
                Fetch through the server (no CORS, secrets stay server-side)
            </label>
            <div class="hint">${source.proxy
                ? "The server calls the endpoint. A ${secret.X} placeholder in the url or a header is resolved there and never reaches the browser."
                : "The browser calls the endpoint: it must be reachable from there and allow CORS, and a header written here is one the browser can read."}</div>`;
    }

    private renderFixedChoices(options: FormOption[], i: number, ro: boolean) {
        return html`
            <div class="section-head">
                <span class="lbl">${options.length} listed</span>
                ${ro ? nothing : html`
                    <button class="nbtn" @click="${() => this.addOption(i)}">${iconPlus} Add choice</button>`}
            </div>
                ${options.length === 0
                    ? html`<div class="empty">No choices yet.${ro ? "" : " The field will render empty."}</div>`
                    : options.map((option, j) => html`
                        <div class="choice-row">
                            <input class="inp" placeholder="value" ?readonly="${ro}" .value="${option.value ?? ""}"
                                   @input="${(e: Event) => this.updateOption(i, j, { value: (e.target as HTMLInputElement).value })}"/>
                            <input class="inp" placeholder="${option.value || "label"}" ?readonly="${ro}"
                                   .value="${option.label ?? ""}"
                                   @input="${(e: Event) => this.updateOption(i, j, { label: (e.target as HTMLInputElement).value })}"/>
                            ${ro ? nothing : html`
                                <button class="icon-btn" title="Move up" ?disabled="${j === 0}"
                                        @click="${() => this.moveOption(i, j, -1)}">${iconUp}</button>
                                <button class="icon-btn" title="Move down" ?disabled="${j === options.length - 1}"
                                        @click="${() => this.moveOption(i, j, 1)}">${iconDown}</button>
                                <button class="icon-btn danger" title="Remove"
                                        @click="${() => this.removeOption(i, j)}">${iconClose}</button>`}
                        </div>`)}`;
    }

    /** Switching mode drops the other side, so the saved field only ever carries one of the two. */
    private setChoicesMode(index: number, mode: string) {
        if (this.readOnly) return;
        this.updateField(index, mode === "rest"
            ? { optionsSource: { url: "", valuePath: "value", labelPath: "label" }, options: undefined }
            : { optionsSource: undefined, options: [] });
    }

    // ── Live preview ───────────────────────────────────────────────────────────

    /** A faithful "what the user will see" render of the form as real (inert) inputs. */
    private renderPreview() {
        return html`
            <div class="preview-card">
                <div class="preview-title">${this.form.name || "Untitled form"}</div>
                ${this.form.description ? html`<div class="preview-desc">${this.form.description}</div>` : nothing}
                ${this.form.fields.length === 0
                    ? html`<div class="empty">Add fields to see the form preview.</div>`
                    : groupRows(this.form.fields).map(group => group.length === 1 && !group[0].row
                        ? this.renderPreviewField(group[0])
                        : html`<div class="pv-row">${group.map(f => html`<div class="pv-cell">${this.renderPreviewField(f)}</div>`)}</div>`)}
            </div>`;
    }

    /** A display element as the task page will show it; ${name} is drawn as a placeholder chip. */
    private renderPreviewElement(f: FormField) {
        // ${name} is left as written: the author sees where a process variable will go.
        const text = f.text ?? "";
        switch (f.element) {
            case "header": {
                const l = f.level ?? 2;
                return l === 1 ? html`<h1 class="pv-h">${text}</h1>` : l === 3 ? html`<h3 class="pv-h">${text}</h3>`
                    : l === 4 ? html`<h4 class="pv-h">${text}</h4>` : html`<h2 class="pv-h">${text}</h2>`;
            }
            case "paragraph": return html`<p class="pv-p">${text}</p>`;
            case "markdown": return html`<div class="pv-p pv-md" title="Rendered as Markdown on the task page">${text}</div>`;
            case "quote": return html`<blockquote class="pv-quote">${text}${f.description ? html`<div class="pv-cite">— ${f.description}</div>` : nothing}</blockquote>`;
            case "notice": return html`<div class="pv-notice ${f.theme ?? "info"}">${text}</div>`;
            case "badge": return html`<span class="pv-badge ${f.theme ?? "info"}">${text}</span>`;
            case "card": return html`<div class="pv-card"><div class="pv-card-title">${f.label ?? ""}</div>${
                f.description ? html`<div class="pv-card-sub">${f.description}</div>` : nothing}${
                text ? html`<div class="pv-p pv-md">${text}</div>` : nothing}</div>`;
            case "divider": return html`<hr class="pv-hr"/>`;
            case "image": return html`<div class="pv-image" title="${f.src ?? ""}">🖼 ${f.label || f.src || "image"}</div>`;
            case "component": {
                const tag = html`<div class="pv-component">&lt;${f.tag || "my-component"}&gt;${
                    Object.keys(f.attributes ?? {}).length ? " " + Object.entries(f.attributes ?? {}).map(([k, v]) => k + "=\"" + v + "\"").join(" ") : ""}${
                    f.answer ? html` <span class="pv-answers">answers → ${f.id}</span>` : nothing}</div>`;
                return f.answer ? html`<div class="pv-field"><label class="pv-label">${f.label || f.id}${
                    f.required ? html`<span class="pv-req">*</span>` : nothing}</label>${tag}</div>` : tag;
            }
            default: return nothing;
        }
    }

    private renderPreviewField(f: FormField) {
        if (f.element) return this.renderPreviewElement(f);
        const label = html`<label class="pv-label">${f.label || f.id}${f.required && !f.output ? html`<span class="pv-req">*</span>` : nothing}</label>`;
        // An output reads as the value it will show, not as an input.
        const control = f.output
            ? html`<div class="pv-output">\${${f.id || "variable"}}</div>`
            : this.renderPreviewControl(f);
        return html`
            <div class="pv-field">
                ${label}
                ${control}
                ${f.description ? html`<div class="pv-hint">${f.description}</div>` : nothing}
            </div>`;
    }

    /** Maps dataType + stereotype to the closest real input, so the preview reads like the form. */
    private renderPreviewControl(f: FormField) {
        const s = f.stereotype ?? DEFAULT_STEREOTYPE;
        const ph = f.label || f.id;
        // Boolean-ish first: bool + toggle/checkbox render as a checkbox.
        if (f.dataType === "bool" || s === "checkbox" || s === "toggle") {
            return html`<input class="pv-check" type="checkbox" disabled/>`;
        }
        if (s === "textarea" || s === "richText" || s === "html" || s === "markdown" || f.dataType === "component") {
            return html`<textarea class="pv-inp" rows="3" disabled placeholder="${ph}"></textarea>`;
        }
        if (f.optionsSource) {
            return html`<select class="pv-inp" disabled><option>${
                f.optionsSource.url ? "From " + f.optionsSource.url : "From a REST endpoint…"}</option></select>`;
        }
        const options = (f.options ?? []).filter(option => option?.value);
        if (s === "select" || s === "combobox" || s === "listBox" || s === "choice" || s === "menu"
            || f.dataType === "status" || f.dataType === "menu") {
            return html`<select class="pv-inp" disabled>
                ${options.length === 0
                    ? html`<option>Select…</option>`
                    : options.map(option => html`<option>${option.label || option.value}</option>`)}
            </select>`;
        }
        if (s === "radio") {
            // Placeholders only until the field declares its own: an empty radio group would read
            // as "this field has nothing to pick", which is the one thing it never means.
            const choices = options.length === 0
                ? [{ value: "a", label: "Option A" }, { value: "b", label: "Option B" }]
                : options;
            return html`<div class="pv-radio">${choices.map(option =>
                html`<label><input type="radio" disabled/> ${option.label || option.value}</label>`)}</div>`;
        }
        if (s === "slider" || s === "range" || f.dataType === "range") {
            return html`<input class="pv-inp" type="range" disabled/>`;
        }
        if (s === "color" || f.dataType === "status" && s === "color") {
            return html`<input class="pv-inp" type="color" disabled/>`;
        }
        if (s === "button" || f.dataType === "action" || f.dataType === "actionGroup") {
            return html`<button class="pv-inp pv-btn" disabled>${ph}</button>`;
        }
        if (s === "stars") {
            return html`<div class="pv-stars">★★★☆☆</div>`;
        }
        if (f.dataType === "file" || s === "image") {
            return html`<input class="pv-inp" type="file" disabled/>`;
        }
        // Native input types by dataType, honouring email/password stereotypes.
        const type = f.dataType === "integer" || f.dataType === "number" || f.dataType === "money" ? "number"
            : f.dataType === "date" ? "date"
            : f.dataType === "time" ? "time"
            : f.dataType === "dateTime" ? "datetime-local"
            : f.dataType === "dateRange" ? "date"
            : s === "email" ? "email"
            : s === "password" ? "password"
            : s === "link" ? "url"
            : "text";
        return html`<input class="pv-inp" type="${type}" disabled placeholder="${ph}"/>`;
    }

    // ── Styles ────────────────────────────────────────────────────────────────

    static styles = [neutralButtonStyles, css`
        :host {
            display: block;
            height: 100%;
            font-family: var(--lumo-font-family, system-ui, sans-serif);
            /* Themeable palette (modux-style). Light defaults; :host([dark]) maps onto Lumo. Kept
               identical to eventconductor-workflow-graph so the two dress alike in either host. */
            --ec-canvas-bg: #f8fafc;
            --ec-surface: #ffffff;
            --ec-border: #e2e8f0;
            --ec-text: #1e293b;
            --ec-text-dim: #64748b;
            --ec-text-faint: #94a3b8;
            --ec-primary: #2563eb;
            --ec-hover: #f1f5f9;
            --ec-danger: #dc2626;
        }
        :host([dark]) {
            --ec-canvas-bg: var(--lumo-shade-5pct, #16181a);
            --ec-surface: var(--lumo-base-color, #1f2123);
            --ec-border: var(--lumo-contrast-20pct, #3a3d42);
            --ec-text: var(--lumo-body-text-color, #e8e9ea);
            --ec-text-dim: var(--lumo-secondary-text-color, #a8adb4);
            --ec-text-faint: var(--lumo-tertiary-text-color, #7d838b);
            --ec-primary: var(--lumo-primary-color, #60a5fa);
            --ec-hover: var(--lumo-contrast-10pct, #2a2e34);
            --ec-danger: var(--lumo-error-color, #f87171);
        }
        .root {
            display: flex; flex-direction: column; height: 100%;
            background: var(--ec-surface); color: var(--ec-text);
            border: 1px solid var(--ec-border); border-radius: 9px; overflow: hidden;
        }
        :host(:fullscreen) { width: 100vw; height: 100vh; }
        :host(:fullscreen) .root { border-radius: 0; border: none; }

        .viewbar {
            display: flex; align-items: center; gap: .5rem;
            padding: .4rem .6rem; border-bottom: 1px solid var(--ec-border);
            background: color-mix(in srgb, var(--ec-surface) 88%, transparent);
        }
        .viewbar .title { font-weight: 600; font-size: .9rem; color: var(--ec-text); }
        .spacer { flex: 1; }
        .vbtn {
            border: none; border-radius: 6px; background: transparent; color: var(--ec-text-dim);
            padding: .25rem .55rem; font: inherit; font-size: .82rem; cursor: pointer;
        }
        .vbtn:hover { background: var(--ec-hover); color: var(--ec-text); }

        .body { flex: 1; min-height: 0; overflow: auto; }
        .body.split { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
        .editor { padding: .8rem; min-width: 0; overflow: auto; }
        .preview {
            padding: .8rem; min-width: 0; overflow: auto;
            border-left: 1px solid var(--ec-border); background: var(--ec-canvas-bg);
        }

        .section { margin-bottom: 1rem; }
        .section-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: .4rem; }
        .lbl { display: block; font-size: .72rem; font-weight: 600; text-transform: uppercase;
               letter-spacing: .04em; color: var(--ec-text-dim); margin: .5rem 0 .2rem; }
        .inp {
            box-sizing: border-box; width: 100%; padding: .4rem .5rem;
            border: 1px solid var(--ec-border); border-radius: 6px;
            background: var(--ec-surface); color: var(--ec-text); font: inherit; font-size: .85rem;
        }
        .inp:focus { outline: none; border-color: var(--ec-primary); }
        .inp[readonly], .inp[disabled] { background: var(--ec-hover); color: var(--ec-text-dim); }
        select.inp { appearance: auto; }
        textarea.inp { resize: vertical; }
        .grid2 { display: grid; grid-template-columns: 1fr 1fr; gap: .2rem .6rem; }
        .checkline { display: flex; align-items: center; gap: .4rem; margin: .5rem 0 .2rem;
                     font-size: .85rem; color: var(--ec-text); }
        .empty { padding: .8rem; color: var(--ec-text-faint); font-size: .85rem; font-style: italic; }

        .field-row { border: 1px solid var(--ec-border); border-radius: 7px; margin-bottom: .4rem;
                     background: var(--ec-surface); overflow: hidden; }
        .field-row.open { border-color: var(--ec-primary); }
        .field-head { display: flex; align-items: center; gap: .4rem; padding: .45rem .5rem; cursor: pointer; }
        .field-head:hover { background: var(--ec-hover); }
        .field-caret { color: var(--ec-text-faint); width: 1rem; }
        .field-name { font-weight: 600; font-size: .85rem; color: var(--ec-text); }
        .field-meta { font-size: .72rem; color: var(--ec-text-dim); }
        .icon-btn {
            display: inline-flex; align-items: center; justify-content: center;
            width: 1.5rem; height: 1.5rem; padding: 0; border: none; border-radius: 5px;
            background: transparent; color: var(--ec-text-dim); cursor: pointer;
        }
        .icon-btn svg { width: 1rem; height: 1rem; }
        .icon-btn:hover { background: var(--ec-hover); color: var(--ec-text); }
        .icon-btn.danger:hover { color: var(--ec-danger); }
        .icon-btn:disabled { opacity: .35; cursor: default; background: transparent; }
        .field-body { padding: .2rem .6rem .6rem; border-top: 1px solid var(--ec-border); }
        .choices { margin-top: .5rem; padding-top: .4rem; border-top: 1px dashed var(--ec-border); }
        .choice-row { display: flex; align-items: center; gap: .3rem; margin-bottom: .25rem; }
        .choice-row .inp { flex: 1; min-width: 0; }
        .inp.mode { width: auto; margin: 0; padding: .1rem .3rem; font-size: .72rem; }
        .hint { font-size: .72rem; color: var(--ec-text-dim); margin-top: .35rem; }

        /* preview */
        .preview-card { max-width: 30rem; }
        .preview-title { font-size: 1.05rem; font-weight: 700; color: var(--ec-text); margin-bottom: .2rem; }
        .preview-desc { font-size: .85rem; color: var(--ec-text-dim); margin-bottom: .8rem; }
        .pv-field { margin-bottom: .8rem; }
        .pv-label { display: block; font-size: .8rem; font-weight: 600; color: var(--ec-text); margin-bottom: .25rem; }
        .pv-req { color: var(--ec-danger); margin-left: .15rem; }
        .pv-inp {
            box-sizing: border-box; width: 100%; padding: .4rem .5rem;
            border: 1px solid var(--ec-border); border-radius: 6px;
            background: var(--ec-surface); color: var(--ec-text); font: inherit; font-size: .85rem;
        }
        .pv-check { width: 1.1rem; height: 1.1rem; }
        .pv-btn { width: auto; cursor: default; background: var(--ec-primary); color: #fff; border: none; }
        .pv-radio { display: flex; gap: 1rem; font-size: .85rem; color: var(--ec-text); }
        .pv-stars { color: #f59e0b; font-size: 1.1rem; letter-spacing: .1rem; }
        .pv-output { padding: 6px 8px; border-radius: 6px; background: var(--ec-canvas-bg); color: var(--ec-text-dim); font-family: var(--lumo-font-family-monospace, ui-monospace, monospace); font-size: 12px; }
        .pv-hint { font-size: .75rem; color: var(--ec-text-faint); margin-top: .2rem; }
    
        /* display elements */
        .add-group { display: inline-flex; gap: .4rem; align-items: center; }
        .add-element { width: auto; padding: .25rem .4rem; }
        .pv-h { margin: .6rem 0 .3rem; color: var(--ec-text); }
        .pv-p { margin: .3rem 0; white-space: pre-line; color: var(--ec-text); }
        .pv-md { font-family: var(--lumo-font-family-monospace, ui-monospace, monospace); font-size: .85rem; color: var(--ec-text-dim); }
        .pv-quote { margin: .4rem 0; padding: .2rem .8rem; border-left: 4px solid var(--ec-border); color: var(--ec-text-dim); font-style: italic; white-space: pre-line; }
        .pv-cite { font-style: normal; font-size: .85rem; margin-top: .2rem; }
        .pv-notice { margin: .4rem 0; padding: .5rem .75rem; border-radius: 6px; background: #e0ecff; color: #1e3a8a; }
        .pv-notice.success { background: #e2f3e6; color: #22703a; }
        .pv-notice.warning { background: #fdf0dc; color: #925a13; }
        .pv-notice.error { background: #f6e0da; color: #a5502e; }
        .pv-hr { border: none; border-top: 1px solid var(--ec-border); margin: .6rem 0; }
        .pv-image, .pv-component { margin: .4rem 0; padding: .5rem .75rem; border: 1px dashed var(--ec-border); border-radius: 6px; color: var(--ec-text-dim); font-size: .85rem; }
        .pv-component { font-family: var(--lumo-font-family-monospace, ui-monospace, monospace); }
        .pv-answers { font-family: inherit; color: var(--ec-text); font-style: italic; }
        .pv-row { display: flex; flex-wrap: wrap; gap: 0 1rem; align-items: flex-start; }
        .pv-cell { flex: 1 1 10rem; min-width: min(10rem, 100%); }
        .pv-badge { display: inline-block; margin: .3rem .3rem .3rem 0; padding: .1rem .6rem; border-radius: 999px; font-size: .8rem; background: #e7ecf3; color: #33475b; }
        .pv-badge.success { background: #e2f3e6; color: #22703a; }
        .pv-badge.warning { background: #fdf0dc; color: #925a13; }
        .pv-badge.error { background: #f6e0da; color: #a5502e; }
        .pv-card { margin: .5rem 0; padding: .6rem .8rem; border: 1px solid var(--ec-border); border-radius: 8px; }
        .pv-card-title { font-weight: 600; }
        .pv-card-sub { color: var(--ec-text-dim); font-size: .85rem; }
    `];
}

// ── (de)serialisation ──────────────────────────────────────────────────────────

/** Fill in the shape the editor works with from a possibly-partial parsed value. */
/** A display element's title in the list: its text, tag or url, cut short. */
function elementTitle(f: FormField): string {
    const raw = f.element === "component" ? "<" + (f.tag ?? "") + ">"
        : f.element === "image" ? (f.label || f.src || "")
        : f.element === "divider" ? "———"
        : f.element === "card" ? (f.label || f.text || "")
        : (f.text ?? "");
    const oneLine = raw.replace(/\s+/g, " ").trim();
    return (oneLine.length > 48 ? oneLine.slice(0, 47) + "…" : oneLine) || f.id;
}

function normalise(parsed: FormDefinition | null): FormDefinition {
    if (!parsed || typeof parsed !== "object") return { ...EMPTY_FORM };
    return {
        id: parsed.id ?? undefined,
        name: parsed.name ?? "New Form",
        description: parsed.description ?? undefined,
        fields: Array.isArray(parsed.fields) ? parsed.fields.map(normaliseField) : [],
        requiredScopes: Array.isArray(parsed.requiredScopes) ? parsed.requiredScopes.map(String) : undefined,
        requiredRoles: Array.isArray(parsed.requiredRoles) ? parsed.requiredRoles.map(String) : undefined,
    };
}

function normaliseField(f: FormField): FormField {
    if (f?.element && (ELEMENTS as readonly string[]).includes(f.element)) {
        return {
            id: f.id ?? "",
            element: f.element,
            label: f.label ?? undefined,
            description: f.description ?? undefined,
            text: f.text ?? undefined,
            level: f.level ?? undefined,
            theme: f.theme ?? undefined,
            tag: f.tag ?? undefined,
            attributes: f.attributes ? { ...f.attributes } : undefined,
            src: f.src ?? undefined,
            row: f.row ?? undefined,
            answer: f.answer ?? undefined,
            dataType: f.answer && (ANSWER_TYPES as readonly string[]).includes(f.dataType ?? "") ? f.dataType : undefined,
            required: f.answer ? (f.required ?? undefined) : undefined,
            options: f.answer && Array.isArray(f.options)
                ? f.options.map(option => ({ value: option?.value ?? "", label: option?.label ?? undefined }))
                : undefined,
        };
    }
    return {
        id: f?.id ?? "",
        label: f?.label ?? "",
        dataType: (DATA_TYPES as readonly string[]).includes(f?.dataType ?? "") ? f.dataType : "string",
        stereotype: f?.stereotype ?? undefined,
        required: f?.required ?? undefined,
        description: f?.description ?? undefined,
        output: f?.output ?? undefined,
        options: Array.isArray(f?.options)
            ? f.options.map(option => ({ value: option?.value ?? "", label: option?.label ?? undefined }))
            : undefined,
        optionsSource: f?.optionsSource ? { ...f.optionsSource } : undefined,
        row: f?.row ?? undefined,
    };
}

/** Consecutive entries with the same row, together; every other entry alone. */
function groupRows(fields: FormField[]): FormField[][] {
    const groups: FormField[][] = [];
    for (const f of fields) {
        const last = groups[groups.length - 1];
        if (f.row && last && last[0].row === f.row) last.push(f);
        else groups.push([f]);
    }
    return groups;
}

/** Back to the schema's JSON shape: drop the editor's undefined/empty optionals cleanly. */
function serialise(form: FormDefinition): FormDefinition {
    const out: FormDefinition = { name: form.name ?? "", fields: (form.fields ?? []).map(serialiseField) };
    if (form.id) out.id = form.id;
    if (form.description != null && form.description !== "") out.description = form.description;
    // Kept whenever the form has them, empty included: an emptied list must reach the server as [] (a missing
    // key keeps what the form had); a form that never declared them stays without the keys.
    if (form.requiredScopes !== undefined) out.requiredScopes = form.requiredScopes;
    if (form.requiredRoles !== undefined) out.requiredRoles = form.requiredRoles;
    return out;
}

/** A display element in the schema's shape: its kind and only the properties that kind uses. */
function serialiseElement(f: FormField): FormField {
    const out: FormField = { id: f.id ?? "", element: f.element };
    const kind = f.element as ElementKind;
    if (TEXT_ELEMENTS.includes(kind)) out.text = f.text ?? "";
    if (kind === "header" && f.level && f.level !== 2) out.level = f.level;
    if ((kind === "notice" || kind === "badge") && f.theme && f.theme !== "info") out.theme = f.theme;
    if (kind === "card") { out.label = f.label ?? ""; if (f.description) out.description = f.description; if (!f.text) delete out.text; }
    if (kind === "quote" && f.description) out.description = f.description;
    if (kind === "image") { out.src = f.src ?? ""; if (f.label) out.label = f.label; }
    if (kind === "component") {
        out.tag = f.tag ?? "";
        if (f.attributes && Object.keys(f.attributes).length > 0) out.attributes = f.attributes;
        if (f.answer) {
            out.answer = true;
            if (f.label) out.label = f.label;
            if (f.dataType && f.dataType !== "string") out.dataType = f.dataType;
            if (f.required) out.required = true;
            const options = (f.options ?? []).filter(option => option.value);
            if (options.length > 0) out.options = options;
        }
    }
    if (f.row) out.row = f.row;
    return out;
}

function serialiseField(f: FormField): FormField {
    if (f.element) return serialiseElement(f);
    const out: FormField = { id: f.id ?? "", label: f.label ?? "", dataType: f.dataType ?? "string" };
    if (f.stereotype != null && f.stereotype !== "") out.stereotype = f.stereotype;
    if (f.output) out.output = true;
    else if (f.required) out.required = true;
    if (f.description != null && f.description !== "") out.description = f.description;
    if (f.row) out.row = f.row;
    // A choice with no value is one being typed, not one the form offers, and a label equal to the
    // value is the default — neither belongs in the saved definition.
    const options = (f.options ?? []).filter(option => option.value)
        .map(option => (option.label != null && option.label !== "" && option.label !== option.value
            ? { value: option.value, label: option.label }
            : { value: option.value }));
    if (options.length > 0) out.options = options;
    // A source with no url is one being typed. Blank optionals are dropped so the saved field takes
    // the engine's defaults rather than pinning them.
    const source = f.optionsSource;
    if (source?.url) {
        const kept: FormOptionsSource = { url: source.url };
        if (source.method) kept.method = source.method;
        if (source.headers && Object.keys(source.headers).length > 0) kept.headers = source.headers;
        if (source.body) kept.body = source.body;
        if (source.itemsPath) kept.itemsPath = source.itemsPath;
        if (source.valuePath) kept.valuePath = source.valuePath;
        if (source.labelPath) kept.labelPath = source.labelPath;
        if (source.proxy) kept.proxy = true;
        out.optionsSource = kept;
        delete out.options;
    }
    return out;
}
