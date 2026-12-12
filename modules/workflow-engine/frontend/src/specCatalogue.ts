// OpenAPI / AsyncAPI documents as the step panel's pickers need them. The import (the engine) is the authority:
// it expands the step and checks it; this only lists operations and their fields the way the expansion names them
// (the connector generator's rules: a parameter or body property keeps its name when it is an identifier, else
// it is camel-cased; a clash takes its location as prefix).
import type {ConnectorCatalogueEntry, ConnectorField, ConnectorOperationEntry} from "./dataMapping";

type Json = Record<string, unknown>;
const INPUT_NAME = /^[A-Za-z_][A-Za-z0-9_]{0,99}$/;
const METHODS = ["get", "put", "post", "delete", "options", "head", "patch", "trace"];
const RESERVED_HEADERS = new Set(["authorization", "content-type", "accept"]);

const obj = (value: unknown): Json => (value && typeof value === "object" && !Array.isArray(value) ? value as Json : {});

/** A local $ref ({@code #/components/...}) followed, a few hops at most. */
export function deref(doc: Json, node: unknown): Json {
    let current = obj(node);
    for (let hop = 0; hop < 10 && typeof current.$ref === "string"; hop++) {
        const ref = current.$ref as string;
        if (!ref.startsWith("#/")) return current;
        let target: unknown = doc;
        for (const part of ref.slice(2).split("/")) target = obj(target)[part.replace(/~1/g, "/").replace(/~0/g, "~")];
        current = obj(target);
    }
    return current;
}

function words(raw: string): string[] { return raw.split(/[^A-Za-z0-9]+/).filter(Boolean); }

/** The generator's Names.identifier. */
export function identifier(raw: string | undefined): string {
    if (!raw || !raw.trim()) return "value";
    if (INPUT_NAME.test(raw)) return raw;
    const parts = words(raw);
    if (!parts.length) return "value";
    const name = parts[0].toLowerCase() + parts.slice(1).map(w => w[0].toUpperCase() + w.slice(1)).join("");
    return (/^[0-9]/.test(name) ? "_" + name : name).slice(0, 100);
}

function unique(name: string, taken: Set<string>): string {
    let candidate = name;
    for (let i = 2; taken.has(candidate); i++) candidate = name.slice(0, 100 - String(i).length - 1) + "_" + i;
    taken.add(candidate);
    return candidate;
}

function claim(raw: string, location: string, taken: Set<string>): string {
    const name = identifier(raw);
    if (!taken.has(name)) { taken.add(name); return name; }
    return unique(identifier(location + "_" + name), taken);
}

function typeOf(doc: Json, schema: unknown): string | undefined {
    const resolved = deref(doc, schema);
    const type = resolved.type;
    if (typeof type === "string") return type;
    if (Array.isArray(type)) return type.find(t => t !== "null") as string | undefined;
    if (resolved.properties) return "object";
    return undefined;
}

function field(doc: Json, schema: unknown, required: boolean, description?: unknown): ConnectorField {
    const resolved = deref(doc, schema);
    const result: ConnectorField = {};
    const type = typeOf(doc, schema);
    if (type) result.type = type;
    if (required) result.required = true;
    const text = typeof description === "string" ? description : typeof resolved.description === "string" ? resolved.description : undefined;
    if (text) result.description = text;
    if (resolved.default !== undefined) result.default = resolved.default;
    return result;
}

function isJson(mediaType: string): boolean { return /^application\/([\w.+-]*\+)?json/i.test(mediaType) || mediaType.toLowerCase() === "application/json"; }

/** One OpenAPI operation as a connector operation: its inputs (parameters, body properties) and outputs. */
function openApiOperation(doc: Json, path: string, method: string, item: Json, op: Json): ConnectorOperationEntry | null {
    const operationId = typeof op.operationId === "string" ? op.operationId : "";
    if (!operationId) return null;
    const input: Record<string, ConnectorField> = {};
    const taken = new Set<string>();
    const byKey = new Map<string, Json>();
    for (const source of [item.parameters, op.parameters]) {
        if (!Array.isArray(source)) continue;
        for (const node of source) {
            const parameter = deref(doc, node);
            byKey.set(String(parameter.in) + ":" + String(parameter.name), parameter);
        }
    }
    const pathNames = new Set<string>();
    for (const parameter of byKey.values()) {
        const name = typeof parameter.name === "string" ? parameter.name : "";
        const where = String(parameter.in ?? "");
        if (!name) continue;
        if (where === "header" && RESERVED_HEADERS.has(name.toLowerCase())) continue;
        if (!["path", "query", "header"].includes(where)) continue;
        const schema = parameter.schema ?? Object.values(obj(parameter.content)).map(c => obj(c).schema)[0];
        input[claim(name, where, taken)] = field(doc, schema, where === "path" || parameter.required === true, parameter.description);
        if (where === "path") pathNames.add(name);
    }
    for (const match of path.matchAll(/\{([^}/]+)}/g)) {
        if (!pathNames.has(match[1])) { input[claim(match[1], "path", taken)] = {required: true}; pathNames.add(match[1]); }
    }
    const body = deref(doc, op.requestBody);
    const content = obj(body.content);
    const mediaTypes = Object.keys(content);
    const mediaType = mediaTypes.find(t => t.toLowerCase() === "application/json") ?? mediaTypes.find(isJson)
        ?? mediaTypes.find(t => t.toLowerCase() === "application/x-www-form-urlencoded")
        ?? mediaTypes.find(t => t.toLowerCase().startsWith("text/"));
    if (mediaType) {
        const schema = deref(doc, obj(content[mediaType]).schema);
        const properties = obj(schema.properties);
        const requiredNames = new Set(Array.isArray(schema.required) ? schema.required.map(String) : []);
        const structured = (isJson(mediaType) || mediaType.toLowerCase() === "application/x-www-form-urlencoded")
            && Object.keys(properties).length > 0 && !schema.oneOf && !schema.anyOf;
        if (structured) {
            for (const [name, propertySchema] of Object.entries(properties)) {
                if (deref(doc, propertySchema).readOnly === true) continue;
                input[claim(name, "body", taken)] = field(doc, propertySchema, body.required === true && requiredNames.has(name));
            }
        } else {
            input[claim("body", "request", taken)] = {...field(doc, obj(content[mediaType]).schema, body.required === true), description: "The request body."};
        }
    }
    const output: Record<string, ConnectorField> = {};
    const responses = obj(op.responses);
    const success = Object.keys(responses).sort().find(code => /^2(\d\d|XX)$/i.test(code));
    if (success) {
        const responseContent = obj(deref(doc, responses[success]).content);
        const json = Object.keys(responseContent).find(isJson);
        if (json) {
            const schema = deref(doc, obj(responseContent[json]).schema);
            const properties = obj(schema.properties);
            if (!Object.keys(properties).length || schema.oneOf || schema.anyOf) {
                output.result = {...field(doc, obj(responseContent[json]).schema, false), description: "The response body."};
            } else {
                const outTaken = new Set<string>();
                const required = new Set(Array.isArray(schema.required) ? schema.required.map(String) : []);
                const ordered = [...Object.keys(properties).filter(n => required.has(n)), ...Object.keys(properties).filter(n => !required.has(n))]
                    .filter(n => deref(doc, properties[n]).writeOnly !== true);
                for (const name of ordered) output[unique(identifier(name), outTaken)] = field(doc, properties[name], false);
            }
        }
    }
    return {name: operationId, title: typeof op.summary === "string" ? op.summary : undefined,
        description: typeof op.description === "string" ? op.description : undefined,
        method: method.toUpperCase(), path, input, output};
}

const AUTH_TYPES: Record<string, string> = {basic: "basic", bearer: "bearer"};

/** An OpenAPI 3.x document as a one-connector catalogue: its operations with an operationId. */
export function openApiCatalogue(document: unknown): ConnectorCatalogueEntry | null {
    const doc = obj(document);
    if (typeof doc.openapi !== "string" || !doc.openapi.startsWith("3.")) return null;
    const operations: ConnectorOperationEntry[] = [];
    for (const [path, rawItem] of Object.entries(obj(doc.paths))) {
        const item = deref(doc, rawItem);
        for (const method of METHODS) {
            if (!item[method]) continue;
            const operation = openApiOperation(doc, path, method, item, obj(item[method]));
            if (operation) operations.push(operation);
        }
    }
    const authTypes = new Set<string>();
    for (const scheme of Object.values(obj(obj(doc.components).securitySchemes)).map(s => deref(doc, s))) {
        if (scheme.type === "http" && typeof scheme.scheme === "string" && AUTH_TYPES[scheme.scheme.toLowerCase()]) authTypes.add(AUTH_TYPES[scheme.scheme.toLowerCase()]);
        if (scheme.type === "apiKey") authTypes.add("api-key");
        if (scheme.type === "oauth2") {
            const flows = obj(scheme.flows);
            if (flows.clientCredentials) authTypes.add("oauth2-client-credentials");
            if (flows.authorizationCode) authTypes.add("oauth2-authorization-code");
        }
    }
    const info = obj(doc.info);
    return {id: "openapi", version: 1, title: typeof info.title === "string" ? info.title : undefined,
        description: typeof info.description === "string" ? info.description : undefined,
        authTypes: [...authTypes], operations};
}
