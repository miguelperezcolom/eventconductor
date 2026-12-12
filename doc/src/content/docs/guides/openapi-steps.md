---
title: OpenAPI Operations as Steps and Triggers
description: An HTTP_CALL that names an OpenAPI document and an operationId, expanded on import into a plain HTTP_CALL, checked against the operation and pinned to a hash of the document. And triggers that serve an operation as an HTTP endpoint that starts a process.
---

If the service you call publishes an OpenAPI 3.x document, an [`HTTP_CALL`](/guides/http-calls/) can name the document and an operation of it. You don't have to write the URL and body by hand, and you don't have to generate a [connector](/guides/connectors/) first:

```yaml
- id: reserve
  type: HTTP_CALL
  name: Reserve the room
  http:
    openapi: specs/reservations.yaml      # next to this file, or https://…
    operationId: createReservation
    auth: { credential: reservations }
    input:
      propertyId: "${hotelId}"
      guest: { name: "${guestName}", email: "${guestEmail}" }
      arrival: "${arrival}"
      departure: "${departure}"
    output:
      reservationId: reservationId          # an output of the operation…
      reservationStatus: body.status        # …or a path into the response
```

## What happens on import

On every import path (classpath, directory, Git, the deployment API, IDE test runs), the engine does the following:

1. **Reads the document.** It looks in these places, in order:
   1. documents the IDE attached to a test run;
   2. an `https://` URL, fetched with the same SSRF guard as the connector generator (`workflow.specs.allow-urls`);
   3. a path relative to the workflow file, which must stay inside its directory or Git source;
   4. `workflow.specs.directories`;
   5. `classpath:specs/`.

   If the document is in none of these places, the import fails and the error says where the engine looked.
2. **Builds the operation the way [`generate-connector`](/guides/connectors/#generating-a-connector-from-openapi) does.** Path, query and header parameters and the properties of a JSON body become inputs. Each keeps its name when that name is an identifier; otherwise it becomes camelCase (`dry-run` → `dryRun`). The top-level properties of the 2xx JSON response become outputs.
3. **Checks the step.** It must give every required input and no unknown one, and literals must have the right type. An `output` path into the body (`body.room.number`) must exist in the response schema. The path check is skipped when the schema leaves the shape open (`additionalProperties`, `oneOf`/`anyOf`/`allOf`).
4. **Expands the step into a plain HTTP_CALL:** method, URL or connection path, query, headers and body. The step keeps `openapi` and `operationId` and gains `openapiSha256`, the SHA-256 of the document's canonical JSON. Reformatting the YAML doesn't change the hash; changing the API mints a new definition version.

A step can't give both `openapi` and `operation`, and it can't set method, url, path, query, headers or body next to `openapi`.

The base URL is the document's first server. With `connection: <name>`, the request goes to that [HTTP worker connection](/guides/http-workers/) instead, which is how tests point at a stub.

## In the editor

In the HTTP_CALL panel, the operation select has an **Operation of an OpenAPI document** entry. Choose it, name the document, and pick an operation from the list. The inputs and outputs then appear as tables, the same as for a connector operation.

Where the document comes from depends on the editor:
- **Console:** the engine reads the document (`GET /api/workflow-specs?location=`, under the console's access rule).
- **IntelliJ and VS Code:** the IDE reads the document next to the workflow file. **Run workflow** sends the documents the definition refers to along with the test run, so a document that exists only in your project still works.

Deploying through `PUT /workflow/api/definitions/{id}` doesn't attach files. Use a URL, `workflow.specs.directories` or the classpath for deployed definitions.

## Starting a process from an operation (OpenAPI trigger)

A trigger can name an operation too. The engine then **serves** that operation: a request to it starts a process.

```yaml
triggers:
  - id: book
    openapi: specs/bookings.yaml
    operationId: createBooking            # POST /hotels/{hotel}/bookings
    businessKey: "booking-${path.hotel}-${body.reference}"   # optional
    variables:                            # optional; none means the body's top-level members
      hotel: "${path.hotel}"
      guest: "${body.guest}"
      nights: "${body.nights}"
```

The endpoint is `<method> /workflow/api/openapi/<workflow id><the operation's path>`, for example `POST /workflow/api/openapi/book-room/hotels/PMI-1/bookings`. It is off unless `workflow.openapi-triggers.enabled=true`.

On import, the trigger gains `api`, which holds the operation's method, path, parameters, request body, success response and security, plus `openapiSha256`. The document isn't read again at run time. An OpenAPI trigger needs an `id`. It can't also have `destination`, `type`, `poll` or `filter`.

Each request goes through these steps:

1. **Security.** The request must meet one of the operation's security requirements: the operation's own `security`, or else the document's.
   - `apiKey` (header, query or cookie): the value must be one of `workflow.openapi-triggers.api-keys.<name>`, given as the key itself or as `{sha256}<hex>`. The process starts as the engine itself, as it does for event triggers.
   - `http` `basic` / `bearer`, `oauth2`, `openIdConnect`: the caller the application authenticated, with HTTP Basic or an OAuth2 bearer token. The caller must hold the requirement's scopes and `workflow.openapi-triggers.required-roles`. The process starts as that caller, so the definition's `requiredScopes`/`requiredRoles` apply too.
   - An operation that declares no security, or `security: []`, is served anonymously only with `workflow.openapi-triggers.allow-anonymous=true`. Any other scheme type fails the import.
2. **Validation.** Required parameters must be present. Path, query, header and cookie parameters, converted to their schema's type, are checked against their schemas. The JSON body is checked against the request body schema; OpenAPI 3.0 is checked as draft-07 with `nullable`, 3.1 as 2020-12. Every problem is answered at once as a 400 problem with `errors`. A content type the operation doesn't accept gets 415.
3. **Mapping.** `businessKey` and `variables` are templates over `path`, `query`, `headers` (the declared ones, lower-cased), `body` (also `data`) and `idempotencyKey`.

   Without a `businessKey`, an `Idempotency-Key` header gives `<workflow>-api-<trigger>-<hash>`. A retry with the same key therefore finds the process it started instead of starting another.
4. **Answer.**
   - **Asynchronous** (default): 202 with `processId`, plus `Location: /workflow/api/processes/<id>`.
   - **Synchronous:** a definition with [`syncInvocation.enabled`](/guides/synchronous-invocation/) is invoked synchronously. Its `REPLY` is the response, with the operation's success status (201 for a `"201"` response). The reply is checked against the response schema, and a reply that doesn't fit is a 502. If the deadline passes first (`Prefer: wait=<s>` to set it), the answer is 202 and the process carries on.

Your application's own security filter chain must let `/workflow/api/openapi/**` through to the engine when callers use API keys.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `workflow.specs.directories` | — | Directories searched for `openapi:` / `asyncapi:` references after the workflow's own folder. |
| `workflow.specs.allow-urls` | `true` | Allow `https://` references (fetched with the SSRF guard; `http://` is always refused). |
| `workflow.openapi-triggers.enabled` | `false` | Serve the OpenAPI triggers' endpoints. |
| `workflow.openapi-triggers.api-keys.<name>` | — | Keys accepted for an `apiKey` scheme (plain or `{sha256}<hex>`); the name is what the audit log says. |
| `workflow.openapi-triggers.required-roles` | — | Roles an authenticated caller needs besides the requirement's scopes. |
| `workflow.openapi-triggers.allow-anonymous` | `false` | Serve operations without security without credentials. |
| `workflow.openapi-triggers.max-body-bytes` | `1048576` | Largest request body. |
