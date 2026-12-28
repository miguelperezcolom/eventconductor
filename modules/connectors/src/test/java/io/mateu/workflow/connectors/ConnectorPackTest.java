package io.mateu.workflow.connectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.InputFormat;
import io.mateu.workflow.analysis.ConnectorRules;
import io.mateu.workflow.analysis.DefinitionSchemas;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.HttpRequestRenderer;
import io.mateu.workflow.integration.connectors.Connector;
import io.mateu.workflow.integration.connectors.ConnectorLoader;
import io.mateu.workflow.integration.connectors.ConnectorParser;
import io.mateu.workflow.integration.connectors.ConnectorRegistry;
import io.mateu.workflow.integration.connectors.ConnectorResolver;
import io.mateu.workflow.maven.SpecValidator;
import io.mateu.workflow.template.Templates;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The bundled pack: every {@code .ecconnector} loads as the engine loads it (shared {@link ConnectorRules}, templates
 * and expressions parse), validates as {@code eventconductor:validate} validates it and against
 * {@code connector-schema.json}; ids are unique; every rule over a response evaluates on the answers an API really
 * gives (JSON, an HTML error page, nothing). Every example definition validates and expands through the resolver
 * into HTTP_CALLs the engine accepts. And the requests the trickier operations render are the ones the vendor reads.
 */
class ConnectorPackTest {

    static final Path PACK = Path.of("src/main/resources/connectors");
    static final Path EXAMPLES = Path.of("examples");
    static final YAMLMapper YAML = new YAMLMapper();
    static final ObjectMapper JSON = new ObjectMapper();
    static final Set<String> FIRST_WAVE = Set.of("slack", "microsoft-teams", "google-sheets", "gmail", "jira",
            "github", "stripe");

    static final Set<String> SECOND_WAVE = Set.of("hubspot", "salesforce", "shopify", "twilio", "sendgrid",
            "microsoft-outlook", "notion", "airtable", "google-calendar", "zendesk");

    static final Set<String> PACK_IDS = union(FIRST_WAVE, SECOND_WAVE);

    private static Set<String> union(Set<String> a, Set<String> b) {
        var all = new java.util.TreeSet<>(a);
        all.addAll(b);
        return Set.copyOf(all);
    }

    static ConnectorRegistry registry;
    static ConnectorResolver resolver;
    static SpecValidator specValidator;

    @BeforeAll
    static void loadThePackAsTheEngineDoes() {
        registry = new ConnectorRegistry();
        // From the classpath, as an application with the pack jar on it loads it.
        int loaded = new ConnectorLoader(registry).load(ConnectorPackTest.class.getClassLoader(), List.of());
        assertThat(registry.failures()).isEmpty();
        assertThat(loaded).isEqualTo(packFiles().count());
        resolver = new ConnectorResolver(registry);
        // The plugin finds the pack on its own classpath (connectors/**), as when it is a plugin dependency.
        specValidator = new SpecValidator();
    }

    static Stream<Path> packFiles() {
        return list(PACK, ".connector.yaml");
    }

    static Stream<Path> examples() {
        return list(EXAMPLES, ".ec.yaml");
    }

    private static Stream<Path> list(Path directory, String suffix) {
        try (var files = Files.list(directory)) {
            return files.filter(file -> file.getFileName().toString().endsWith(suffix)).sorted().toList().stream();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ------------------------------------------------------------------------------------------- connectors

    @Test
    void thePackHasBothWavesOncePerIdAndVersionEachInAFileNamedAfterIt() {
        assertThat(registry.latest()).extracting(Connector::id).containsExactlyInAnyOrderElementsOf(PACK_IDS);
        var refs = new HashSet<String>();
        packFiles().forEach(file -> {
            var connector = parse(file);
            assertThat(refs.add(connector.ref())).as("%s is declared once", connector.ref()).isTrue();
            assertThat(file.getFileName().toString()).isEqualTo(connector.id() + ".connector.yaml");
        });
    }

    /** Operations that write and are retried after a 5xx or a lost answer, because repeating them does nothing more. */
    static final Map<String, String> SAFE_TO_REPEAT = Map.ofEntries(
            Map.entry("slack/chat.update", "sets the text"),
            Map.entry("slack/reactions.add", "already_reacted is a success"),
            Map.entry("jira/issues.transition", "refused from the new status"),
            Map.entry("jira/issues.search", "reads"),
            Map.entry("stripe/customers.create", "Idempotency-Key"),
            Map.entry("stripe/paymentIntents.create", "Idempotency-Key"),
            Map.entry("stripe/paymentIntents.capture", "Idempotency-Key"),
            Map.entry("stripe/paymentIntents.cancel", "Idempotency-Key"),
            Map.entry("stripe/refunds.create", "Idempotency-Key"),
            Map.entry("zendesk/tickets.create", "Idempotency-Key"),
            Map.entry("microsoft-outlook/events.create", "transactionId"),
            Map.entry("hubspot/contacts.upsert", "by e-mail"),
            Map.entry("hubspot/contacts.searchByEmail", "reads"),
            Map.entry("notion/databases.query", "reads"),
            Map.entry("shopify/customers.findByEmail", "reads"),
            Map.entry("shopify/customers.create", "the e-mail is unique"),
            Map.entry("shopify/orders.get", "reads"),
            Map.entry("shopify/orders.addTags", "a set"));

    /**
     * A POST is not sent again when it may have been done, unless it is known to be safe; one that never left (nothing
     * listens, no TLS) and one refused by a rate limit always are.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("packFiles")
    void aPostThatMayHaveBeenDoneIsNotRepeated(Path file) {
        var connector = parse(file);
        connector.operations().forEach((name, operation) -> {
            var ref = connector.id() + "/" + name;
            if ("POST".equals(operation.method()) && !SAFE_TO_REPEAT.containsKey(ref)) {
                assertThat(operation.retryOn()).as(ref).contains("connect").doesNotContain("5xx", "io");
            }
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("packFiles")
    void eachConnectorLoadsAndValidatesAsThePluginAndTheSchemaSay(Path file) throws IOException {
        var connector = parse(file);
        var tree = YAML.readTree(file.toFile());

        assertThat(ConnectorRules.documentProblems(YAML.convertValue(tree, Map.class), file.toString())).isEmpty();
        assertThat(specValidator.validate(SpecValidator.Kind.CONNECTOR, tree)).isEmpty();
        try (var schema = getClass().getClassLoader().getResourceAsStream("connector-schema.json")) {
            assertThat(DefinitionSchemas.registry().getSchema(schema).validate(tree.toString(), InputFormat.JSON)).isEmpty();
        }
        // Documented for people and tools: what it is, where its docs are, what it takes.
        assertThat(connector.title()).isNotBlank();
        assertThat(connector.description()).isNotBlank();
        assertThat(connector.docs()).startsWith("https://");
        assertThat(connector.baseUrl()).startsWith("https://");
        assertThat(connector.auth().types()).isNotEmpty();
        connector.operations().forEach((name, operation) -> {
            assertThat(operation.title()).as("%s/%s title", connector.id(), name).isNotBlank();
            if (operation.input() != null) {
                operation.input().forEach((input, spec) ->
                        assertThat(spec.type()).as("%s/%s input %s type", connector.id(), name, input).isNotNull());
            }
        });
    }

    /**
     * The worker evaluates errors, errorWhen and outputs on every answer — a rule that throws on an HTML 502 page or
     * an empty 204 would turn a retryable failure into a final "definition error".
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("packFiles")
    void everyResponseRuleEvaluatesOnTheAnswersAnApiReallyGives(Path file) {
        var connector = parse(file);
        var answers = List.<Map<String, Object>>of(
                response(200, Map.of("content-type", "application/json"), Map.of("ok", true, "id", "x")),
                response(201, Map.of(), Map.of()),
                response(204, Map.of(), ""),
                response(400, Map.of(), Map.of("error", Map.of("code", "bad", "message", "no"))),
                response(403, Map.of("x-ratelimit-remaining", "0"), Map.of("message", "API rate limit exceeded")),
                response(403, Map.of(), Map.of("error", Map.of("errors", List.of(Map.of("reason", "userRateLimitExceeded"))))),
                response(429, Map.of("retry-after", "30"), "Too Many Requests"),
                response(502, Map.of("content-type", "text/html"), "<html><body>Bad gateway</body></html>"));
        connector.operations().forEach((name, operation) -> {
            var rules = new LinkedHashMap<String, String>();
            if (operation.errorWhen() != null) {
                rules.put("errorWhen", operation.errorWhen());
            }
            if (operation.errors() != null) {
                operation.errors().forEach((error, rule) -> rules.put("errors." + error, rule.when()));
            }
            if (operation.output() != null) {
                operation.output().forEach((output, spec) -> rules.put("output." + output, spec.from()));
            }
            answers.forEach(answer -> rules.forEach((where, expression) -> {
                try {
                    Templates.render("${" + expression + "}", answer);
                } catch (RuntimeException e) {
                    throw new AssertionError(connector.id() + "/" + name + " " + where + " fails on " + answer, e);
                }
            }));
        });
    }

    @Test
    void rateLimitsAreRetriedAndTheErrorsAreToldApart() {
        var stripe = registry.findLatest("stripe").orElseThrow().operations().get("paymentIntents.create");
        assertThat(holds(stripe.errors().get("card_declined").when(), response(402, Map.of(), Map.of()))).isTrue();
        assertThat(stripe.errors().get("rate_limited").retryable()).isTrue();

        var slack = registry.findLatest("slack").orElseThrow().operations().get("chat.postMessage");
        var notInChannel = response(200, Map.of(), Map.of("ok", false, "error", "not_in_channel"));
        assertThat(holds(slack.errorWhen(), notInChannel)).isTrue();
        assertThat(holds(slack.errors().get("not_in_channel").when(), notInChannel)).isTrue();
        assertThat(holds(slack.errors().get("channel_not_found").when(), notInChannel)).isFalse();

        var github = registry.findLatest("github").orElseThrow().operations().get("issues.create");
        assertThat(holds(github.errors().get("rate_limited").when(),
                response(403, Map.of("x-ratelimit-remaining", "0"), Map.of()))).isTrue();
        assertThat(holds(github.errors().get("rate_limited").when(), response(403, Map.of(), Map.of()))).isFalse();

        var gmail = registry.findLatest("gmail").orElseThrow().operations().get("messages.send");
        assertThat(holds(gmail.errors().get("rate_limited").when(), response(403, Map.of(),
                Map.of("error", Map.of("errors", List.of(Map.of("reason", "userRateLimitExceeded"))))))).isTrue();
        assertThat(holds(gmail.errors().get("rate_limited").when(), response(403, Map.of(),
                Map.of("error", Map.of("errors", List.of(Map.of("reason", "insufficientPermissions"))))))).isFalse();
        // Not idempotent: neither a mail nor an appended row is sent twice blindly.
        assertThat(gmail.retryOn()).containsExactly("connect");
        assertThat(registry.findLatest("google-sheets").orElseThrow().operations().get("values.append").retryOn())
                .containsExactly("connect");
    }

    // --------------------------------------------------------------------------------------------- examples

    @Test
    void everyConnectorHasAnExampleAndEveryExampleUsesThePack() {
        var used = new HashSet<String>();
        examples().forEach(file -> operations(read(file).steps()).forEach(operation ->
                used.add(ConnectorRules.reference(operation).connector())));
        assertThat(used).containsExactlyInAnyOrderElementsOf(PACK_IDS);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("examples")
    void eachExampleValidatesAndExpandsIntoHttpCallsTheEngineAccepts(Path file) throws IOException {
        var tree = YAML.readTree(file.toFile());
        assertThat(specValidator.validate(SpecValidator.Kind.WORKFLOW, tree)).isEmpty();
        assertThat(specValidator.warnings(SpecValidator.Kind.WORKFLOW, tree)).isEmpty();
        var validator = new WorkflowDefinitionValidator();
        validator.validateSource(tree, file.toString());
        var definition = YAML.treeToValue(tree, WorkflowDefinition.class);
        assertThat(file.getFileName().toString()).isEqualTo(definition.id() + ".ec.yaml");

        var expanded = resolver.expand(definition);

        validator.validate(expanded);
        assertThat(resolver.expand(expanded)).isEqualTo(expanded);
        var httpSteps = httpCalls(expanded.steps());
        assertThat(httpSteps).isNotEmpty();
        httpSteps.forEach(step -> {
            var http = step.http();
            assertThat(http.operation()).as(step.id()).matches("[a-z0-9-]+@\\d+/.+");
            assertThat(http.operationTitle()).as(step.id()).contains(" · ");
            assertThat(http.url()).as(step.id()).startsWith("https://");
            assertThat(HttpRequestRenderer.problems(step)).as(step.id()).isEmpty();
            // Credentials come from the store, never inline in an example.
            assertThat(http.auth()).as(step.id()).isInstanceOf(Map.class);
            assertThat(((Map<?, ?>) http.auth()).get("credential")).as(step.id()).isNotNull();
        });
    }

    @Test
    void theConnectorPackGuideListsEveryOperationAndShowsTheStripeExampleAsItIs() throws IOException {
        var guide = Files.readString(Path.of("../../doc/src/content/docs/guides/connector-pack.md"));
        registry.latest().forEach(connector -> connector.operations().keySet().forEach(operation ->
                assertThat(guide).contains("`" + connector.id() + "/" + operation + "`")));
        var example = Files.readString(EXAMPLES.resolve("deposit-hold-stripe.ec.yaml")).lines()
                .filter(line -> !line.startsWith("#")).map(line -> line.replaceAll("\\s+#.*$", ""))
                .reduce("", (a, b) -> a + b + "\n");
        assertThat(guide).contains(example);
    }

    // ------------------------------------------------------------------------- requests as the vendor reads them

    @Test
    void stripeIsFormEncodedWithNestedMetadataAndWithoutTheInputsNotGiven() throws IOException {
        var request = render("""
                operation: stripe/paymentIntents.create
                auth: { credential: stripe-hotel }
                input:
                  amount: "${depositCents}"
                  currency: eur
                  customer: "${customerId}"
                  captureMethod: manual
                  description: "Deposit for ${guestEmail}"
                  metadata: { bookingId: "${bookingId}" }
                """, Map.of("depositCents", "20000", "customerId", "cus_1", "guestEmail", "ana+vip@example.com",
                "bookingId", "B-1"));

        assertThat(request.path("url").asText()).isEqualTo("https://api.stripe.com/v1/payment_intents");
        assertThat(request.path("headers").path("Content-Type").asText()).isEqualTo("application/x-www-form-urlencoded");
        assertThat(request.path("bodyKind").asText()).isEqualTo("text");
        assertThat(List.of(request.path("body").asText().split("&"))).containsExactlyInAnyOrder("amount=20000",
                "currency=eur", "customer=cus_1", "capture_method=manual",
                "description=Deposit%20for%20ana%2Bvip%40example.com", "metadata%5BbookingId%5D=B-1");
        assertThat(request.path("auth").path("accepts").toString()).isEqualTo("[\"bearer\",\"basic\"]");
    }

    @Test
    void aStripeFormBodyIsTheSameTextEveryTimeInTheConnectorsDeclaredOrder() throws IOException {
        // Definition YAML → connector expansion → request rendering → formEncode: insertion order end to end.
        var step = """
                operation: stripe/paymentIntents.create
                auth: { credential: stripe-hotel }
                input:
                  metadata: { stay: "3 nights", bookingId: "${bookingId}", agent: front-desk }
                  receiptEmail: "${guestEmail}"
                  description: "Deposit for ${bookingId}"
                  captureMethod: manual
                  paymentMethod: pm_card_visa
                  customer: "${customerId}"
                  currency: eur
                  amount: "${depositCents}"
                """;
        var variables = Map.of("depositCents", "20000", "customerId", "cus_1", "guestEmail", "ana@example.com",
                "bookingId", "B-1");

        var first = render(step, variables).path("body").asText();
        var second = render(step, variables).path("body").asText();

        // The connector's bodyTemplate order (not the step's input order, not name order); the metadata map as written.
        assertThat(first).isEqualTo("amount=20000&currency=eur&customer=cus_1&payment_method=pm_card_visa"
                + "&confirm=true&off_session=true&capture_method=manual&description=Deposit%20for%20B-1"
                + "&receipt_email=ana%40example.com"
                + "&metadata%5Bstay%5D=3%20nights&metadata%5BbookingId%5D=B-1&metadata%5Bagent%5D=front-desk");
        assertThat(second).isEqualTo(first);
    }

    @Test
    void gmailSendsARawMessageWhoseHeadersAVariableCannotExtend() throws IOException {
        var request = render("""
                operation: gmail/messages.send
                auth: { credential: gmail-reservations }
                input:
                  to: "${guestName} <${guestEmail}>"
                  replyTo: frontdesk@acme.example
                  subject: "Your stay — ${bookingId}"
                  text: "Dear ${guestName},\\nsee you soon."
                """, Map.of("guestName", "Ana\r\nBcc: someone@evil.example", "guestEmail", "ana@example.com",
                "bookingId", "B-1"));

        assertThat(request.path("url").asText())
                .isEqualTo("https://gmail.googleapis.com/upload/gmail/v1/users/me/messages/send");
        assertThat(request.path("query").path("uploadType").asText()).isEqualTo("media");
        assertThat(request.path("headers").path("Content-Type").asText()).isEqualTo("message/rfc822");
        var message = request.path("body").asText();
        var headers = message.substring(0, message.indexOf("\n\n")).lines().toList();
        assertThat(headers).containsExactly(
                "To: Ana Bcc: someone@evil.example <ana@example.com>",
                "Reply-To: frontdesk@acme.example",
                "Subject: =?UTF-8?B?" + java.util.Base64.getEncoder().encodeToString(
                        "Your stay — B-1".getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "?=",
                "MIME-Version: 1.0",
                "Content-Type: text/plain; charset=UTF-8",
                "Content-Transfer-Encoding: 8bit");
        assertThat(message).endsWith("\n\nDear Ana\r\nBcc: someone@evil.example,\nsee you soon.\n");
    }

    @Test
    void sheetsPutsTheRangeInThePathPercentEncoded() throws IOException {
        var request = render("""
                operation: google-sheets/values.append
                auth: { credential: sheets-sales }
                input:
                  spreadsheetId: 1AbC
                  range: "Group register 2026!A:G"
                  values: [["${bookingId}", "awaiting deposit"]]
                """, Map.of("bookingId", "B-1"));

        assertThat(request.path("url").asText()).isEqualTo(
                "https://sheets.googleapis.com/v4/spreadsheets/1AbC/values/Group%20register%202026%21A%3AG:append");
        assertThat(request.path("query").toString())
                .isEqualTo("{\"valueInputOption\":\"USER_ENTERED\",\"insertDataOption\":\"INSERT_ROWS\"}");
        assertThat(JSON.readTree(request.path("body").asText()).toString())
                .isEqualTo("{\"majorDimension\":\"ROWS\",\"values\":[[\"B-1\",\"awaiting deposit\"]]}");
    }

    @Test
    void theRegisterExampleFindsTheAppendedRowsStatusCell() {
        // booking-register-sheets marks the row values.append reported (Register!A15:G15 → Register!G15).
        assertThat(Templates.renderText("${regexReplace(registerRange, '!A(\\\\d+):G\\\\d+$', '!G$1')}",
                Map.of("registerRange", "Register!A15:G15"))).isEqualTo("Register!G15");
    }

    @Test
    void jiraKeepsTheCallOnTheSitesHostAndWrapsTextInADocument() throws IOException {
        var request = render("""
                operation: jira/issues.create
                auth: { credential: jira-maintenance }
                input:
                  site: "${site}"
                  project: MAINT
                  summary: "Room 204: no air conditioning"
                  description: "Reported at 22:10"
                """, Map.of("site", "acme-hotels.evil.example/x?"));

        // Only letters, digits and '-' of the site reach the host.
        assertThat(request.path("url").asText())
                .isEqualTo("https://acme-hotelsevilexamplex.atlassian.net/rest/api/3/issue");
        var body = JSON.readTree(request.path("body").asText());
        assertThat(body.at("/fields/issuetype/name").asText()).isEqualTo("Task");
        assertThat(body.at("/fields/description/content/0/content/0/text").asText()).isEqualTo("Reported at 22:10");
        assertThat(body.at("/fields/priority").isMissingNode()).isTrue();
        assertThat(body.at("/fields/labels").isMissingNode()).isTrue();
    }

    @Test
    void teamsAndSlackSendTheirJsonShapes() throws IOException {
        var teams = render("""
                operation: microsoft-teams/channels.postMessage
                auth: { credential: teams-ops }
                input:
                  teamId: fbe2bf47
                  channelId: "19:4a95f7d8@thread.tacv2"
                  content: "<p>Overbooking on ${date}</p>"
                """, Map.of("date", "2026-12-24"));
        assertThat(teams.path("url").asText())
                .isEqualTo("https://graph.microsoft.com/v1.0/teams/fbe2bf47/channels/19:4a95f7d8@thread.tacv2/messages");
        assertThat(JSON.readTree(teams.path("body").asText()).toString())
                .isEqualTo("{\"body\":{\"contentType\":\"html\",\"content\":\"<p>Overbooking on 2026-12-24</p>\"}}");

        var slack = render("""
                operation: slack/users.lookupByEmail
                auth: { credential: slack-frontdesk }
                input: { email: "${conciergeEmail}" }
                """, Map.of("conciergeEmail", "marta@acme.example"));
        assertThat(slack.path("method").asText()).isEqualTo("GET");
        assertThat(slack.path("query").path("email").asText()).isEqualTo("marta@acme.example");
        assertThat(slack.has("body")).isFalse();
    }

    // -------------------------------------------------------------------------------------------- helpers

    private static Connector parse(Path file) {
        try {
            return ConnectorParser.parse(Files.readString(file), file.toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static WorkflowDefinition read(Path file) {
        try {
            return YAML.readValue(file.toFile(), WorkflowDefinition.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> operations(List<Step> steps) {
        var found = new ArrayList<String>();
        if (steps != null) {
            for (var step : steps) {
                if (step.http() != null && step.http().operation() != null) {
                    found.add(step.http().operation());
                }
                found.addAll(operations(step.steps()));
            }
        }
        return found;
    }

    private static List<Step> httpCalls(List<Step> steps) {
        var found = new ArrayList<Step>();
        if (steps != null) {
            for (var step : steps) {
                if (StepType.HTTP_CALL.equals(step.type())) {
                    found.add(step);
                }
                found.addAll(httpCalls(step.steps()));
            }
        }
        return found;
    }

    private static Map<String, Object> response(int status, Map<String, String> headers, Object body) {
        var context = new LinkedHashMap<String, Object>();
        context.put("status", status);
        context.put("headers", headers);
        context.put("body", body);
        return context;
    }

    private static boolean holds(String expression, Map<String, Object> response) {
        var value = Templates.render("${" + expression + "}", response);
        return Boolean.TRUE.equals(value) || "true".equals(value);
    }

    /** The request the engine renders for a step naming {@code httpBlock}'s operation, over {@code variables}. */
    private static JsonNode render(String httpBlock, Map<String, String> variables) throws IOException {
        var definition = YAML.readValue("""
                id: render
                name: Render
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: call
                    type: HTTP_CALL
                    name: Call
                    preconditionStepId: start
                    http:
                """ + httpBlock.strip().indent(6), WorkflowDefinition.class);
        var step = resolver.expand(definition).steps().get(1);
        assertThat(HttpRequestRenderer.problems(step)).isEmpty();
        var process = Process.builder().id("p").businessKey("BK")
                .variables(variables.entrySet().stream().map(entry -> new Variable(entry.getKey(), entry.getValue())).toList())
                .build();
        return JSON.readTree(HttpRequestRenderer.render(step, process, "se-1"));
    }
}
