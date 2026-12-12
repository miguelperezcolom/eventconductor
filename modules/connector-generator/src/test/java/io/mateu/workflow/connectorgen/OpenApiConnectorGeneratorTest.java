package io.mateu.workflow.connectorgen;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenApiConnectorGeneratorTest {

    static OpenApiSpec spec(String yaml) {
        return SpecLoader.parse(yaml, "test.yaml", null);
    }

    static GeneratedConnector generate(String yaml) {
        return OpenApiConnectorGenerator.generate(spec(yaml), GenerationOptions.defaults());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> operation(GeneratedConnector connector, String name) {
        return (Map<String, Object>) ((Map<String, Object>) connector.document().get("operations")).get(name);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> operations(GeneratedConnector connector) {
        return (Map<String, Object>) connector.document().get("operations");
    }

    static final String MINIMAL = """
            openapi: 3.0.0
            info: { title: Front Desk, version: "1" }
            servers: [{ url: "https://frontdesk.example.com/api/" }]
            paths:
              /guests/{guestId}:
                get:
                  operationId: getGuest
                  tags: [guests]
                  responses: { "200": { description: ok } }
              /rooms:
                get:
                  operationId: listRooms
                  tags: [rooms]
                  responses: { "200": { description: ok } }
              /rooms/{roomId}/notes:
                post:
                  tags: [rooms]
                  responses: { "201": { description: ok } }
            """;

    @Test
    void takesTheIdFromTheTitleAndTheBaseUrlFromTheFirstServer() {
        var connector = generate(MINIMAL);
        assertThat(connector.id()).isEqualTo("front-desk");
        assertThat(connector.fileName()).isEqualTo("front-desk.ecconnector.yaml");
        assertThat(connector.document()).containsEntry("baseUrl", "https://frontdesk.example.com/api")
                .containsEntry("version", 1).doesNotContainKey("auth");
        assertThat(operations(connector)).containsOnlyKeys("getGuest", "listRooms", "postRoomsByRoomIdNotes");
        // A {name} in the path no parameter declares is still a required input.
        assertThat(operation(connector, "getGuest")).containsEntry("path", "/guests/${guestId}")
                .containsEntry("input", Map.of("guestId", Map.of("type", "string", "required", true)));
    }

    @Test
    void filtersByOperationTagAndPath() {
        var byTag = OpenApiConnectorGenerator.generate(spec(MINIMAL), GenerationOptions.defaults().withTags(Set.of("rooms")));
        assertThat(operations(byTag)).containsOnlyKeys("listRooms", "postRoomsByRoomIdNotes");

        var byPath = OpenApiConnectorGenerator.generate(spec(MINIMAL), GenerationOptions.defaults().withPaths(List.of("/rooms*")));
        assertThat(operations(byPath)).containsOnlyKeys("listRooms", "postRoomsByRoomIdNotes");

        var exact = OpenApiConnectorGenerator.generate(spec(MINIMAL), GenerationOptions.defaults().withPaths(List.of("/rooms")));
        assertThat(operations(exact)).containsOnlyKeys("listRooms");

        var byName = OpenApiConnectorGenerator.generate(spec(MINIMAL),
                GenerationOptions.defaults().withOperations(Set.of("getGuest", "postRoomsByRoomIdNotes")));
        assertThat(operations(byName)).containsOnlyKeys("getGuest", "postRoomsByRoomIdNotes");

        var both = OpenApiConnectorGenerator.generate(spec(MINIMAL),
                GenerationOptions.defaults().withOperations(Set.of("getGuest", "listRooms")).withTags(Set.of("rooms")));
        assertThat(operations(both)).containsOnlyKeys("listRooms");
    }

    @Test
    void anUnknownOperationOrAnEmptySelectionIsAnError() {
        assertThatThrownBy(() -> OpenApiConnectorGenerator.generate(spec(MINIMAL),
                GenerationOptions.defaults().withOperations(Set.of("getGuest", "deleteGuest"))))
                .isInstanceOf(GenerationException.class)
                .hasMessageContaining("No operation [deleteGuest]")
                .hasMessageContaining("getGuest, listRooms, postRoomsByRoomIdNotes");
        assertThatThrownBy(() -> OpenApiConnectorGenerator.generate(spec(MINIMAL),
                GenerationOptions.defaults().withTags(Set.of("billing"))))
                .hasMessageContaining("No operation of test.yaml is left after the filters tags [billing]");
        assertThatThrownBy(() -> OpenApiConnectorGenerator.generate(spec(MINIMAL),
                GenerationOptions.defaults().withPaths(List.of("/billing/*"))))
                .hasMessageContaining("paths [/billing/*]");
    }

    @Test
    void optionsOverrideTheDocument() {
        var connector = OpenApiConnectorGenerator.generate(spec(MINIMAL), GenerationOptions.defaults()
                .withId("frontdesk").withVersion(3).withTitle("Front desk (staging)")
                .withBaseUrl("https://staging.frontdesk.example.com/api/"));
        assertThat(connector.document()).containsEntry("id", "frontdesk").containsEntry("version", 3)
                .containsEntry("title", "Front desk (staging)")
                .containsEntry("baseUrl", "https://staging.frontdesk.example.com/api");
        assertThat(connector.text()).contains("version: 3");
    }

    @Test
    void refusesWhatIsNotOpenApi3() {
        assertThatThrownBy(() -> generate("swagger: '2.0'\ninfo: {title: x}\npaths: {}"))
                .hasMessageContaining("is Swagger 2.0: convert it to OpenAPI 3 first");
        assertThatThrownBy(() -> generate("openapi: 2.5\ninfo: {title: x}"))
                .hasMessageContaining("is not an OpenAPI 3.x document");
        assertThatThrownBy(() -> generate("- just\n- a list"))
                .hasMessageContaining("is not an OpenAPI document");
        assertThatThrownBy(() -> generate("openapi: 3.0.0\ninfo: {title: x}\nservers: [{url: 'https://x.example'}]\npaths: {}"))
                .hasMessageContaining("defines no operations");
    }

    @Test
    void needsAnIdWhenTheTitleGivesNone() {
        var noTitle = MINIMAL.replace("title: Front Desk, ", "");
        assertThatThrownBy(() -> generate(noTitle)).hasMessageContaining("give one (id)");
        assertThatThrownBy(() -> OpenApiConnectorGenerator.generate(spec(MINIMAL), GenerationOptions.defaults().withId("Front Desk")))
                .hasMessageContaining("must be lower-case");
        assertThat(OpenApiConnectorGenerator.generate(spec(noTitle), GenerationOptions.defaults().withId("desk")).id())
                .isEqualTo("desk");
    }

    @Test
    void baseUrlFromServers() {
        var noServers = MINIMAL.replace("servers: [{ url: \"https://frontdesk.example.com/api/\" }]\n", "");
        assertThatThrownBy(() -> generate(noServers)).hasMessageContaining("lists no servers: give the API's base URL");
        var fetched = OpenApiConnectorGenerator.generate(new OpenApiSpec(spec(noServers).document(), "x",
                URI.create("https://docs.frontdesk.example.com/specs/openapi.yaml")), GenerationOptions.defaults());
        assertThat(fetched.document()).containsEntry("baseUrl", "https://docs.frontdesk.example.com");

        var relative = MINIMAL.replace("https://frontdesk.example.com/api/", "/api/v2");
        assertThatThrownBy(() -> generate(relative)).hasMessageContaining("is relative and the document is a file");
        var resolved = OpenApiConnectorGenerator.generate(new OpenApiSpec(spec(relative).document(), "x",
                URI.create("https://frontdesk.example.com/openapi.json")), GenerationOptions.defaults());
        assertThat(resolved.document()).containsEntry("baseUrl", "https://frontdesk.example.com/api/v2");

        var variableWithoutDefault = MINIMAL.replace("https://frontdesk.example.com/api/", "https://{tenant}.frontdesk.example.com")
                .replace("/api/\" }]", "\", variables: { tenant: { enum: [a] } } }]");
        assertThatThrownBy(() -> generate(variableWithoutDefault)).hasMessageContaining("{tenant} with no default");

        var plainHttp = MINIMAL.replace("https://frontdesk", "http://frontdesk");
        assertThat(generate(plainHttp).notes()).anyMatch(note -> note.contains("plain http"));

        assertThatThrownBy(() -> OpenApiConnectorGenerator.generate(spec(MINIMAL), GenerationOptions.defaults().withBaseUrl("ftp://x")))
                .hasMessageContaining("is not an http(s) URL");
        assertThatThrownBy(() -> OpenApiConnectorGenerator.generate(spec(MINIMAL),
                GenerationOptions.defaults().withBaseUrl("https://${tenant}.example.com")))
                .hasMessageContaining("may not contain a template");
    }

    static String secured(String schemes, String security) {
        return MINIMAL.replace("paths:", "security: " + security + "\ncomponents:\n  securitySchemes:\n" + schemes.indent(4) + "paths:");
    }

    @Test
    @SuppressWarnings("unchecked")
    void mapsSecuritySchemesToCredentialTypes() {
        var basic = generate(secured("b: { type: http, scheme: basic }", "[{ b: [] }]"));
        assertThat((Map<String, Object>) basic.document().get("auth")).containsEntry("types", List.of("basic"));
        assertThat(basic.text()).contains("b: a basic credential");

        var bearer = generate(secured("t: { type: http, scheme: Bearer, bearerFormat: JWT }", "[{ t: [] }]"));
        assertThat((Map<String, Object>) bearer.document().get("auth")).containsEntry("types", List.of("bearer"));
        assertThat(bearer.text()).contains("a bearer credential (the token, JWT)");

        var query = generate(secured("k: { type: apiKey, in: query, name: key }", "[{ k: [] }]"));
        assertThat(query.text()).contains("an api-key credential with header: key and in: query");

        var cookie = generate(secured("c: { type: apiKey, in: cookie, name: sid }", "[{ c: [] }]"));
        assertThat(cookie.document()).doesNotContainKey("auth");
        assertThat(cookie.notes()).anyMatch(note -> note.contains("in a cookie"));

        var digest = generate(secured("d: { type: http, scheme: digest }", "[{ d: [] }]"));
        assertThat(digest.document()).doesNotContainKey("auth");

        var oidc = generate(secured("o: { type: openIdConnect, openIdConnectUrl: 'https://id.example.com/.well-known/openid-configuration' }",
                "[{ o: [openid, profile] }]"));
        assertThat((Map<String, Object>) oidc.document().get("auth"))
                .containsEntry("types", List.of("oauth2-authorization-code", "bearer"))
                .containsEntry("scopes", List.of("openid", "profile"));

        var implicit = generate(secured("i: { type: oauth2, flows: { implicit: { authorizationUrl: 'https://x.example', scopes: {} } } }",
                "[{ i: [] }]"));
        assertThat((Map<String, Object>) implicit.document().get("auth")).containsEntry("types", List.of("bearer"));
        assertThat(implicit.notes()).anyMatch(note -> note.contains("implicit and password flows"));

        var mtls = generate(secured("m: { type: mutualTLS }", "[{ m: [] }]"));
        assertThat(mtls.document()).doesNotContainKey("auth");

        var undeclared = generate(secured("m: { type: mutualTLS }", "[{ nope: [] }]"));
        assertThat(undeclared.notes()).anyMatch(note -> note.contains("'nope' is required but not declared"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void schemesDeclaredButRequiredNowhereAreAllListed() {
        var connector = generate(secured("k: { type: apiKey, in: header, name: X-Key }", "[]"));
        assertThat((Map<String, Object>) connector.document().get("auth")).containsEntry("types", List.of("api-key"));
        assertThat(connector.notes()).anyMatch(note -> note.contains("no operation requires one"));
    }

    @Test
    void anOperationWithoutSecurityAddsNoAuth() {
        var connector = generate(MINIMAL.replace("info:", "components:\n  securitySchemes: {}\ninfo:"));
        assertThat(connector.document()).doesNotContainKey("auth");
    }

    @Test
    @SuppressWarnings("unchecked")
    void capsOutputsAndListsTheRest() {
        var connector = OpenApiConnectorGenerator.generate(SpecLoader.parse("""
                openapi: 3.0.0
                info: { title: Rooms, version: "1" }
                servers: [{ url: "https://rooms.example.com" }]
                paths:
                  /rooms/{id}:
                    get:
                      operationId: getRoom
                      responses:
                        "200":
                          content:
                            application/json:
                              schema:
                                type: object
                                required: [number]
                                properties:
                                  floor: { type: integer }
                                  view: { type: string }
                                  number: { type: string }
                                  secret: { type: string, writeOnly: true }
                """, "rooms.yaml", null), GenerationOptions.defaults().withMaxOutputs(2));
        var output = (Map<String, Object>) operation(connector, "getRoom").get("output");
        assertThat(output).containsOnlyKeys("number", "floor");
        assertThat(connector.notes()).anyMatch(note -> note.contains("not mapped: view"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void namesCollideIntoDistinctInputsAndOperations() {
        var connector = generate("""
                openapi: 3.0.0
                info: { title: Notes, version: "1" }
                servers: [{ url: "https://notes.example.com" }]
                paths:
                  /notes/{id}:
                    put:
                      operationId: save note!
                      parameters:
                        - { name: id, in: path, required: true, schema: { type: string } }
                        - { name: id, in: query, schema: { type: string } }
                        - { name: Authorization, in: header, schema: { type: string } }
                        - { name: Accept, in: header, schema: { type: string } }
                        - { name: 2fa-code, in: header, schema: { type: string } }
                      requestBody:
                        content:
                          application/json:
                            schema: { type: object, properties: { id: { type: string } } }
                      responses: { "204": { description: ok } }
                  /notes:
                    post:
                      operationId: save note?
                      requestBody:
                        content:
                          application/vnd.notes+json:
                            schema: { type: array, items: { type: string } }
                      responses: { "201": { description: ok } }
                """);
        assertThat(operations(connector)).containsOnlyKeys("save_note_", "save_note__2");
        var put = operation(connector, "save_note_");
        assertThat((Map<String, Object>) put.get("input")).containsOnlyKeys("id", "query_id", "_2faCode", "body_id");
        assertThat(put.get("query")).isEqualTo(Map.of("id", "${query_id}"));
        assertThat(put.get("headers")).isEqualTo(Map.of("2fa-code", "${_2faCode}"));
        assertThat(put.get("body")).isEqualTo(Map.of("id", "${body_id}"));
        assertThat(connector.notes()).anyMatch(note -> note.contains("Authorization header parameter is left out"));
        var post = operation(connector, "save_note__2");
        assertThat(post.get("body")).isEqualTo("${body}");
        assertThat((Map<String, Object>) post.get("input")).containsEntry("body", Map.of("type", "array", "description", "The request body."));
    }

    @Test
    @SuppressWarnings("unchecked")
    void bodiesThatAreNotJson() {
        var connector = generate("""
                openapi: 3.0.0
                info: { title: Forms, version: "1" }
                servers: [{ url: "https://forms.example.com" }]
                paths:
                  /free-form:
                    post:
                      operationId: freeForm
                      requestBody:
                        required: true
                        content:
                          application/x-www-form-urlencoded:
                            schema: { type: object }
                      responses: { "200": { description: ok } }
                  /xml:
                    post:
                      operationId: postXml
                      requestBody:
                        content:
                          application/xml:
                            schema: { type: object }
                      responses: { "200": { description: ok } }
                  /binary:
                    post:
                      operationId: upload
                      requestBody:
                        content:
                          application/octet-stream: {}
                      responses: { "200": { description: ok } }
                """);
        assertThat(operations(connector)).containsOnlyKeys("freeForm", "postXml");
        assertThat(operation(connector, "freeForm")).containsEntry("bodyTemplate", "${body}")
                .containsEntry("headers", Map.of("Content-Type", "application/x-www-form-urlencoded"));
        assertThat((Map<String, Object>) operation(connector, "freeForm").get("input"))
                .containsEntry("body", Map.of("type", "object", "required", true, "description", "The request body."));
        assertThat(operation(connector, "postXml")).containsEntry("bodyTemplate", "${body}")
                .containsEntry("headers", Map.of("Content-Type", "application/xml"));
        assertThat(connector.notes()).anyMatch(note -> note.contains("'upload' is left out: its request body"));

        assertThatThrownBy(() -> generate("""
                openapi: 3.0.0
                info: { title: Only uploads, version: "1" }
                servers: [{ url: "https://u.example.com" }]
                paths:
                  /binary:
                    post:
                      requestBody: { content: { application/octet-stream: {} } }
                      responses: { "200": { description: ok } }
                """)).hasMessageContaining("could be generated");
    }

    @Test
    void deprecatedOperationsAreKeptWhenAskedOrNamed() {
        var yaml = MINIMAL.replace("operationId: listRooms", "operationId: listRooms\n      deprecated: true");
        assertThat(operations(generate(yaml))).doesNotContainKey("listRooms");
        assertThat(operations(OpenApiConnectorGenerator.generate(spec(yaml), GenerationOptions.defaults().withIncludeDeprecated(true))))
                .containsKey("listRooms");
        assertThat(operations(OpenApiConnectorGenerator.generate(spec(yaml), GenerationOptions.defaults()
                .withOperations(Set.of("listRooms"))))).containsOnlyKeys("listRooms");
    }

    @Test
    void referencesAreLocalAndCyclesEnd() {
        var connector = generate("""
                openapi: 3.0.0
                info: { title: Loops, version: "1" }
                servers: [{ url: "https://loops.example.com" }]
                paths:
                  /a:
                    $ref: '#/components/pathItems/A'
                  /b:
                    get:
                      operationId: getB
                      parameters:
                        - $ref: '#/components/parameters/Missing'
                        - $ref: '#/components/parameters/Loop'
                      responses:
                        "200":
                          content:
                            application/json:
                              schema: { $ref: '#/components/schemas/Node' }
                components:
                  pathItems:
                    A:
                      get:
                        operationId: getA
                        responses: { "200": { description: ok } }
                  parameters:
                    Loop: { $ref: '#/components/parameters/Loop' }
                  schemas:
                    Node:
                      allOf:
                        - $ref: '#/components/schemas/Node'
                        - type: object
                          properties: { next: { $ref: '#/components/schemas/Node' } }
                """);
        assertThat(operations(connector)).containsOnlyKeys("getA", "getB");
        assertThat(connector.notes()).anyMatch(note -> note.contains("'#/components/parameters/Missing' does not resolve"));
    }

    @Test
    void manyOperationsAreWorthANote() {
        var paths = new StringBuilder();
        for (int i = 0; i < 51; i++) {
            paths.append("  /r").append(i).append(":\n    get:\n      responses: { \"200\": { description: ok } }\n");
        }
        var connector = generate("openapi: 3.0.0\ninfo: { title: Big, version: '1' }\nservers: [{ url: 'https://big.example.com' }]\npaths:\n" + paths);
        assertThat(operations(connector)).hasSize(51);
        assertThat(connector.notes()).anyMatch(note -> note.startsWith("51 operations were generated"));
    }

    @Test
    void theOptionsAreChecked() {
        assertThatThrownBy(() -> GenerationOptions.defaults().withVersion(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GenerationOptions.defaults().withMaxOutputs(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(OpenApiConnectorGenerator.generate(spec(MINIMAL), null).id()).isEqualTo("front-desk");
    }

    @Test
    void namesAreMadeFromWhatTheDocumentHas() {
        assertThat(Names.connectorId("  Stripe API (v1)! ")).isEqualTo("stripe-api-v1");
        assertThat(Names.connectorId(null)).isEmpty();
        assertThat(Names.operationName("  -list/all pets ")).isEqualTo("list_all_pets");
        assertThat(Names.operationName(null)).isEmpty();
        assertThat(Names.fallbackOperationName("GET", "/")).isEqualTo("get");
        assertThat(Names.fallbackOperationName("patch", "/v1/customer-accounts/{account_id}")).isEqualTo("patchV1CustomerAccountsByAccountId");
        assertThat(Names.identifier("page[size]")).isEqualTo("pageSize");
        assertThat(Names.identifier("---")).isEqualTo("value");
        assertThat(Names.identifier(null)).isEqualTo("value");
        assertThat(Names.member("body", "id")).isEqualTo("body.id");
        assertThat(Names.member("body", "new")).isEqualTo("body['new']");
        assertThat(Names.member("body", "it's")).isEqualTo("body['it\\'s']");
        assertThat(Names.pascal("room_type-code")).isEqualTo("RoomTypeCode");
        assertThat(OpenApiConnectorGenerator.line("x".repeat(20), 10)).hasSize(10).endsWith("…");
        assertThat(OpenApiConnectorGenerator.line("  ", 10)).isNull();
        assertThat(OpenApiConnectorGenerator.paragraph(null, 10)).isNull();
    }
}
