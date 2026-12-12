---
title: OpenAPI Operations as Steps
description: An HTTP_CALL that names an OpenAPI document and an operationId. Expanded on import into a plain HTTP_CALL, checked against the operation's parameters, body and response, and pinned to a hash of the document.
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

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `workflow.specs.directories` | — | Directories searched for `openapi:` / `asyncapi:` references after the workflow's own folder. |
| `workflow.specs.allow-urls` | `true` | Allow `https://` references (fetched with the SSRF guard; `http://` is always refused). |
