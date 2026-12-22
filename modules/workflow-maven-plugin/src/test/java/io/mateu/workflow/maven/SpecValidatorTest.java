package io.mateu.workflow.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SpecValidatorTest {

    private final SpecValidator validator = new SpecValidator();

    private JsonNode load(String resource) throws Exception {
        try (InputStream in = getClass().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            ObjectMapper mapper = resource.endsWith(".yaml") || resource.endsWith(".yml")
                    ? new YAMLMapper() : new ObjectMapper();
            return mapper.readTree(in);
        }
    }

    private List<String> validate(SpecValidator.Kind kind, String resource) throws Exception {
        return validator.validate(kind, load(resource));
    }

    @Test
    void validWorkflowsPass() throws Exception {
        assertThat(validate(SpecValidator.Kind.WORKFLOW, "/valid/workflows/sequential.json")).isEmpty();
        assertThat(validate(SpecValidator.Kind.WORKFLOW, "/valid/workflows/nightly.yaml")).isEmpty();
        assertThat(validate(SpecValidator.Kind.WORKFLOW, "/valid/workflows/booking-events.yaml")).isEmpty();
    }

    private static final String USER_TASK_WORKFLOW = """
            name: Expenses
            steps:
              - id: start
                type: START
                name: Start
              - id: approve
                type: USER_TASK
                name: Approve
                formId: approval
                preconditionStepId: start
            %s
              - id: review
                type: USER_TASK
                name: Review
                formId: approval
                preconditions:
                  - stepId: approve
                    expression: "false"
            """;

    private List<String> userTask(String approveExtra) throws Exception {
        return validator.validate(SpecValidator.Kind.WORKFLOW,
                new YAMLMapper().readTree(USER_TASK_WORKFLOW.formatted(approveExtra.indent(4).stripTrailing())));
    }

    private List<String> waitWithBuffer(String type, String buffer) throws Exception {
        return validator.validate(SpecValidator.Kind.WORKFLOW, new YAMLMapper().readTree("""
                name: Deposit
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: wait
                    type: %s
                    name: Wait for the deposit
                    messageName: deposit-paid
                    correlationExpression: businessKey
                    buffer: "%s"
                    preconditionStepId: start
                """.formatted(type, buffer)));
    }

    @Test
    void aRetryPolicyHasPositiveDurationsAndAMaxNoShorterThanItsBackoff() throws Exception {
        var doc = new YAMLMapper().readTree("""
                name: Retries
                groups:
                  - { id: g, retryPolicy: { backoff: PT1M, max: PT10S } }
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: a, type: ACTION, name: A, preconditionStepId: start, group: g,
                      retryPolicy: { retries: 2, backoff: PT5S, multiplier: 2, max: PT1M } }
                  - { id: b, type: ACTION, name: B, preconditionStepId: a, retryPolicy: { backoff: PT0S } }
                  - { id: end, type: END, name: End, preconditionStepId: b }
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, doc))
                .anySatisfy(v -> assertThat(v).isEqualTo("Group 'g': retryPolicy.max is shorter than its backoff"))
                .anySatisfy(v -> assertThat(v).contains("Step 'b': retryPolicy.backoff 'PT0S'"))
                .noneSatisfy(v -> assertThat(v).contains("Step 'a'"));
        var bad = new YAMLMapper().readTree("""
                name: Retries
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: a, type: ACTION, name: A, preconditionStepId: start, retryPolicy: { multiplier: 0.5, retries: -1 } }
                  - { id: end, type: END, name: End, preconditionStepId: a }
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad)).isNotEmpty();
    }

    @Test
    void aBufferIsAPositiveIsoDurationOnAWaitForMessageOnly() throws Exception {
        assertThat(waitWithBuffer("WAIT_FOR_MESSAGE", "PT24H")).isEmpty();
        assertThat(waitWithBuffer("WAIT_FOR_MESSAGE", "PT0S")).anySatisfy(v -> assertThat(v).contains("positive"));
        assertThat(waitWithBuffer("SEND_MESSAGE", "PT1H")).anySatisfy(v -> assertThat(v).contains("only a WAIT_FOR_MESSAGE"));
    }

    @Test
    void aUserTasksAssignmentAndEscalationAreValidatedAsTheEngineDoes() throws Exception {
        assertThat(userTask("""
                assignment:
                  assignee: "${manager}"
                  candidateGroups: [finance]
                  priority: 80
                  dueDate: P3D
                escalation:
                  - after: PT48H
                    to: {candidateGroups: [managers]}
                    publishEvent:
                      destination: notifications
                      type: com.acme.task.escalated
                      payload: {level: "${escalation.level}"}
                      key: "${businessKey}"
                  - after: P5D
                    escalateTo: review""")).isEmpty();
        assertThat(userTask("""
                escalation:
                  - after: P5D
                    escalateTo: nowhere""")).anyMatch(v -> v.contains("unknown step 'nowhere'"));
        assertThat(userTask("""
                assignment:
                  priority: 150""")).anyMatch(v -> v.contains("priority"));
        assertThat(userTask("""
                assignment:
                  assignee: "${manager +}\"""")).anyMatch(v -> v.contains("assignment"));
        assertThat(userTask("""
                escalation:
                  - after: P1D
                    to: {assignee: "${boss +}"}""")).anyMatch(v -> v.contains("escalation[0].to"));
        assertThat(userTask("""
                escalation:
                  - after: P1D
                    publishEvent:
                      destination: d
                      type: t
                      payloadTemplate: "${1 +}\"""")).anyMatch(v -> v.contains("publishEvent.payloadTemplate"));
        assertThat(userTask("""
                escalation:
                  - after: P1D
                    publishEvent: {destination: d, type: t}
                forEach:
                  items: lines""")).isEmpty();
        assertThat(userTask("""
                deadline:
                  date: "${checkIn}"
                escalation:
                  - after: P1D""")).anyMatch(v -> v.contains("deadline"));
    }

    private static final String TIMEOUT_ROUTE_WORKFLOW = """
            name: Charge with a deadline
            steps:
              - {id: start, type: START, name: Start}
              - {id: quote, type: ACTION, name: Quote, topic: t, preconditionStepId: start}
              - {id: charge, type: ACTION, name: Charge, topic: t, timeout: 60, onTimeoutStepId: %s,
                 compensable: true, compensationStepId: %s, preconditionStepId: quote}
              - {id: done, type: END, name: Done, preconditionStepId: charge}
              - {id: cancel-booking, type: ACTION, name: Cancel, topic: t, preconditions: [{stepId: charge, expression: "false"}]}
              - {id: refund, type: ACTION, name: Refund, topic: t, preconditions: [{stepId: charge, expression: "false"}]}
            """;

    private List<String> timeoutRoute(String onTimeoutStepId, String compensationStepId) throws Exception {
        return validator.validate(SpecValidator.Kind.WORKFLOW,
                new YAMLMapper().readTree(TIMEOUT_ROUTE_WORKFLOW.formatted(onTimeoutStepId, compensationStepId)));
    }

    /** The engine's own RouteRules: an on-timeout branch that cannot run swallows the timeout. */
    @Test
    void onTimeoutBranchesAndCompensationTargetsAreValidatedAsTheEngineDoes() throws Exception {
        assertThat(timeoutRoute("cancel-booking", "refund")).isEmpty();
        // The engine starts an on-timeout branch itself: it needs no precondition of its own.
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, new YAMLMapper().readTree(
                TIMEOUT_ROUTE_WORKFLOW.formatted("cancel-booking", "refund")
                        .replace("topic: t, preconditions: [{stepId: charge, expression: \"false\"}]}", "topic: t}"))))
                .isEmpty();
        assertThat(timeoutRoute("cancel-bookng", "refund"))
                .anyMatch(v -> v.contains("Step 'charge' references unknown on-timeout step 'cancel-bookng'"));
        assertThat(timeoutRoute("charge", "refund")).anyMatch(v -> v.contains("cannot have itself as its on-timeout step"));
        assertThat(timeoutRoute("start", "refund")).anyMatch(v -> v.contains("is step 'start', the START"));
        assertThat(timeoutRoute("quote", "refund")).anyMatch(v -> v.contains("which 'charge' waits for"));
        assertThat(timeoutRoute("cancel-booking", "done")).anyMatch(v -> v.contains("compensationStepId is step 'done', a END"));
        assertThat(userTask("""
                escalation:
                  - after: P5D
                    escalateTo: start""")).anyMatch(v -> v.contains("escalateTo is step 'start', the START"));
    }

    @Test
    void eventTriggersAndOnEventAreValidated() throws Exception {
        var doc = new YAMLMapper().readTree("""
                name: Bad triggers
                triggers:
                  - id: t
                    destination: bookings
                    type: com.acme.booking.created
                    filter: "data.nights >"
                  - id: t
                    destination: "book ings"
                    type: x
                    businessKey: "${unterminated"
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: act
                    type: ACTION
                    name: Act
                    topic: work
                    preconditionStepId: start
                    onEvent:
                      destination: payments
                      type: com.acme.payment.captured
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, doc))
                .anySatisfy(v -> assertThat(v).contains("triggers[0] filter"))
                .anySatisfy(v -> assertThat(v).contains("triggers[1]: 'book ings' is not a valid destination name"))
                .anySatisfy(v -> assertThat(v).contains("triggers[1] businessKey"))
                .anySatisfy(v -> assertThat(v).isEqualTo("triggers: trigger id 't' is declared more than once"))
                .anySatisfy(v -> assertThat(v).contains("Step 'act' declares onEvent, which only a WAIT_FOR_MESSAGE reads"));
    }

    @Test
    void anAwaitReplyIsValidated() throws Exception {
        var valid = new YAMLMapper().readTree("""
                name: Ask and wait
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: ask
                    type: PUBLISH_EVENT
                    name: Ask
                    preconditionStepId: start
                    timeout: PT30S
                    onTimeoutStepId: no-reply
                    event:
                      destination: quote-requests
                      type: com.acme.quote.requested
                    awaitReply:
                      messageName: quote-ready
                      correlationExpression: businessKey
                      onEvent:
                        destination: quote-replies
                        type: com.acme.quote.ready
                        correlationKey: "${data.requestId}"
                  - id: no-reply
                    type: ACTION
                    name: No reply
                    topic: work
                    preconditions:
                      - stepId: ask
                        expression: "false"
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, valid)).isEmpty();

        var invalid = new YAMLMapper().readTree("""
                name: Bad replies
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: ask
                    type: HTTP_CALL
                    name: Ask
                    preconditionStepId: start
                    messageName: quote-ready
                    http:
                      url: https://pricing.example.com/quotes
                    awaitReply:
                      messageName: quote-ready
                      correlationExpression: "businessKey +"
                      onEvent:
                        destination: "quote replies"
                        type: com.acme.quote.ready
                        correlationKey: "${unterminated"
                  - id: act
                    type: ACTION
                    name: Act
                    topic: work
                    preconditionStepId: ask
                    awaitReply:
                      messageName: m
                      correlationExpression: businessKey
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, invalid))
                .anySatisfy(v -> assertThat(v).contains("awaitReply.correlationExpression"))
                .anySatisfy(v -> assertThat(v).contains("awaitReply.onEvent: 'quote replies' is not a valid destination name"))
                .anySatisfy(v -> assertThat(v).contains("awaitReply.onEvent correlationKey"))
                .anySatisfy(v -> assertThat(v).contains("only an HTTP_CALL or a PUBLISH_EVENT awaits a reply"))
                .noneSatisfy(v -> assertThat(v).contains("declares messageName"));

        // Wait fields on a request step itself were always ignored: a warning, never a build failure.
        var misplaced = new YAMLMapper().readTree("""
                name: Old definition
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: ask
                    type: HTTP_CALL
                    name: Ask
                    preconditionStepId: start
                    messageName: quote-ready
                    correlationExpression: businessKey
                    http:
                      url: https://pricing.example.com/quotes
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, misplaced)).isEmpty();
        assertThat(validator.warnings(SpecValidator.Kind.WORKFLOW, misplaced))
                .contains("Step 'ask' declares messageName, which an HTTP_CALL ignores; to wait for a reply,"
                        + " put it inside awaitReply.");
    }

    @Test
    void anInlineProcessBodyIsValidatedAsAWorkflowOfItsOwn() throws Exception {
        var valid = new YAMLMapper().readTree("""
                id: booking
                name: Booking
                steps:
                  - { id: start, type: START, name: Start }
                  - id: rooms
                    type: PROCESS
                    name: Book one room
                    preconditionStepId: start
                    forEach: { items: rooms, as: room, output: ids, outputElement: roomBookingId, onIterationFailure: continue }
                    outputVariables: [roomBookingId]
                    steps:
                      - { id: start, type: START, name: Start }
                      - { id: create, type: ACTION, name: Create, topic: create-booking, preconditionStepId: start }
                      - { id: end, type: END, name: End, preconditionStepId: create }
                  - { id: end, type: END, name: End, preconditionStepId: rooms }
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, valid)).isEmpty();

        var invalid = new YAMLMapper().readTree("""
                id: booking
                name: Booking
                steps:
                  - { id: start, type: START, name: Start }
                  - id: rooms
                    type: PROCESS
                    name: Book one room
                    preconditionStepId: start
                    forEach: { items: rooms, onIterationFailure: compensateAll, completion: any }
                    steps:
                      - { id: start, type: START, name: Start }
                      - { id: orphan, type: ACTION, name: Orphan, topic: t }
                      - { id: next, type: ACTION, name: Next, topic: t, preconditionStepId: missing }
                  - id: both
                    type: PROCESS
                    name: Both
                    preconditionStepId: rooms
                    childWorkflowDefinitionId: other
                    steps:
                      - { id: start, type: START, name: Start }
                  - { id: neither, type: PROCESS, name: Neither, preconditionStepId: both }
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, invalid))
                .anySatisfy(v -> assertThat(v).startsWith("booking.rooms: ").contains("Step 'orphan' has no preconditions"))
                .anySatisfy(v -> assertThat(v).startsWith("booking.rooms: ").contains("unknown precondition step 'missing'"))
                .anySatisfy(v -> assertThat(v).contains("which completion 'any' would cut short"))
                .anySatisfy(v -> assertThat(v).contains("declares both a childWorkflowDefinitionId and inline steps"))
                .anySatisfy(v -> assertThat(v).contains("must define a childWorkflowDefinitionId or inline steps"));
    }

    @Test
    void loopsAndForEachAreValidatedWithTheEnginesRules() throws Exception {
        var valid = new YAMLMapper().readTree("""
                name: Loops
                steps:
                  - { id: start, type: START, name: Start }
                  - id: reserve
                    type: ACTION
                    name: Reserve
                    topic: work
                    preconditionStepId: start
                    forEach: { items: rooms, as: room, mode: sequential, output: res, completion: "completedIterations > 1" }
                  - id: poll
                    type: HTTP_CALL
                    name: Poll
                    preconditionStepId: reserve
                    http: { url: "https://example.com/status" }
                    repeat: { until: "status == 'DONE'", maxIterations: 5, delay: PT10S }
                  - id: review
                    type: ACTION
                    name: Review
                    topic: work
                    preconditionStepId: poll
                    loopBack: { to: reserve, while: "verdict == 'REWORK'", maxIterations: 3 }
                  - { id: end, type: END, name: End, preconditionStepId: review }
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, valid)).isEmpty();

        var invalid = new YAMLMapper().readTree("""
                name: Bad loops
                steps:
                  - { id: start, type: START, name: Start }
                  - id: fork
                    type: FORK
                    name: Fork
                    preconditionStepId: start
                    forEach: { items: "rooms +" }
                  - id: poll
                    type: ACTION
                    name: Poll
                    topic: work
                    preconditionStepId: fork
                    repeat: { until: "x ==", maxIterations: 0 }
                  - id: review
                    type: ACTION
                    name: Review
                    topic: work
                    preconditionStepId: poll
                    loopBack: { to: end, maxIterations: 2 }
                  - { id: end, type: END, name: End, preconditionStepId: review }
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, invalid))
                .anySatisfy(v -> assertThat(v).contains("FORK step cannot run once per item"))
                .anySatisfy(v -> assertThat(v).contains("forEach.items"))
                .anySatisfy(v -> assertThat(v).contains("repeat.until"))
                .anySatisfy(v -> assertThat(v).contains("maxIterations"))
                .anySatisfy(v -> assertThat(v).contains("not upstream"));

        var awaiting = new YAMLMapper().readTree("""
                name: Each awaits
                steps:
                  - { id: start, type: START, name: Start }
                  - id: ask
                    type: HTTP_CALL
                    name: Ask
                    preconditionStepId: start
                    http: { url: "https://example.com/quotes" }
                    awaitReply: { messageName: quote, correlationExpression: businessKey }
                    forEach: { items: suppliers }
                  - { id: end, type: END, name: End, preconditionStepId: ask }
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, awaiting))
                .anySatisfy(v -> assertThat(v).contains("forEach together with awaitReply"));
    }

    @Test
    void pollingTriggersAreValidatedWithTheEnginesRules() throws Exception {
        var valid = new YAMLMapper().readTree("""
                name: New guest rows
                triggers:
                  - id: new-rows
                    poll:
                      every: PT5M
                      http:
                        connection: sheets
                        path: /values/Bookings
                        query: { since: "${cursor}" }
                        auth: { credential: sheets-acme }
                      items: body.values
                      itemId: "${item[0]}"
                      cursor: "${max(map(items, i -> i[5]))}"
                    variables:
                      bookingId: "${data[0]}"
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, valid)).isEmpty();

        var invalid = new YAMLMapper().readTree("""
                name: Bad polls
                triggers:
                  - poll:
                      every: PT1S
                      http:
                        url: https://sheets.example.com/rows
                        output: { x: body }
                      itemId: "${item.id"
                      items: "body.values >"
                  - id: both
                    destination: bookings
                    type: com.acme.x
                    poll:
                      every: PT5M
                      http: { url: "https://a.example.com" }
                      itemId: "${item.id}"
                  - id: no-http
                    poll:
                      every: PT5M
                      itemId: "${item.id}"
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, invalid))
                .anySatisfy(v -> assertThat(v).contains("triggers[0]: a polling trigger needs an id"))
                .anySatisfy(v -> assertThat(v).contains("shorter than PT10S"))
                .anySatisfy(v -> assertThat(v).contains("poll.http.output is not read by a poll"))
                .anySatisfy(v -> assertThat(v).contains("triggers[0] poll.itemId"))
                .anySatisfy(v -> assertThat(v).contains("triggers[0] poll.items"))
                .anySatisfy(v -> assertThat(v).contains("triggers[1]: a polling trigger takes no destination or type"))
                .anySatisfy(v -> assertThat(v).contains("http"));
    }

    @Test
    void aTriggerWithoutATypeFailsTheSchema() throws Exception {
        var doc = new YAMLMapper().readTree("""
                name: No type
                triggers:
                  - destination: bookings
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, doc)).anySatisfy(v -> assertThat(v).contains("type"));
    }

    @Test
    void eventFilesValidateInBothFormsWithTheEnginesTriggerRules() throws Exception {
        assertThat(validate(SpecValidator.Kind.EVENTS, "/valid/workflows/events.yaml")).isEmpty();
        var keyed = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper().readTree("""
                triggers:
                  - destination: bookings
                    type: com.acme.booking.*
                    workflow: booking
                """);
        assertThat(validator.validate(SpecValidator.Kind.EVENTS, keyed)).isEmpty();
        assertThat(SpecValidator.eventEntries(keyed)).hasSize(1);

        var bad = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper().readTree("""
                - destination: bookings
                  type: com.acme.booking.created
                - id: web
                  destination: "book ings"
                  type: t
                  workflow: booking
                - id: web
                  destination: bookings
                  type: t
                  workflow: booking
                - id: web
                  destination: bookings
                  type: t
                  workflow: other
                - id: "-bad"
                  destination: bookings
                  type: t
                  workflow: booking
                  extra: 1
                """);
        var violations = validator.validate(SpecValidator.Kind.EVENTS, bad);
        assertThat(violations)
                .anySatisfy(v -> assertThat(v).contains("workflow"))
                .anySatisfy(v -> assertThat(v).contains("entry 1").contains("not a valid destination"))
                .anySatisfy(v -> assertThat(v).contains("workflow 'booking'").contains("trigger id 'web' is declared more than once"))
                .noneSatisfy(v -> assertThat(v).contains("workflow 'other'"))
                .anySatisfy(v -> assertThat(v).contains("entry 4").contains("not a valid trigger id"))
                .anySatisfy(v -> assertThat(v).contains("extra"));
    }

    @Test
    void definitionTagsFollowTheEnginesRules() throws Exception {
        var mapper = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper();
        var good = mapper.readTree("""
                id: tagged
                name: Tagged
                tags: [billing, team:payments]
                steps:
                  - {id: start, type: START, name: Start}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();

        var bad = mapper.readTree("""
                id: tagged
                name: Tagged
                tags: [billing, Billing, "bad tag"]
                steps:
                  - {id: start, type: START, name: Start}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad))
                .anySatisfy(v -> assertThat(v).contains("tag 'Billing' is declared more than once"))
                .anySatisfy(v -> assertThat(v).contains("bad tag"));
    }

    @Test
    void searchAttributesFollowTheEnginesRules() throws Exception {
        var mapper = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper();
        var good = mapper.readTree("""
                id: indexed
                name: Indexed
                searchAttributes:
                  customerId: "${customerId}"
                  amount: {value: "${total}", type: number}
                  region: {value: "${address.region}"}
                steps:
                  - {id: start, type: START, name: Start}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();

        var bad = mapper.readTree("""
                id: indexed
                name: Indexed
                searchAttributes:
                  amount: {value: "${total}", type: money}
                  fixed: "always the same"
                  Region: "${r}"
                  region: "${r}"
                steps:
                  - {id: start, type: START, name: Start}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad))
                .anySatisfy(v -> assertThat(v).contains("money"))
                .anySatisfy(v -> assertThat(v).contains("fixed"))
                .anySatisfy(v -> assertThat(v).contains("'region' is declared more than once"));
    }

    @Test
    void sensitiveVariablesFollowTheEnginesRules() throws Exception {
        var mapper = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper();
        var good = mapper.readTree("""
                id: payment
                name: Payment
                sensitiveVariables: [cardNumber, "patient.*"]
                searchAttributes:
                  customerId: "${customerId}"
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: charge, type: ACTION, name: Charge, preconditionStepId: start, outputVariables: [authCode], sensitiveOutputs: true}
                  - id: summary
                    type: LLM_CALL
                    name: Summary
                    preconditionStepId: charge
                    llm: {connection: claude, prompt: "Summarise ${patient.history}", outputVariable: s, allowSensitiveVariables: true}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();

        var bad = mapper.readTree("""
                id: payment
                name: Payment
                sensitiveVariables: ["card number", cardNumber]
                searchAttributes:
                  card: "${cardNumber}"
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: charge, type: ACTION, name: Charge, preconditionStepId: start, sensitiveOutputs: true}
                  - id: summary
                    type: LLM_CALL
                    name: Summary
                    preconditionStepId: charge
                    llm: {connection: claude, prompt: "Card ${cardNumber}", outputVariable: s}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad))
                .anySatisfy(v -> assertThat(v).contains("'card number' is not a variable name or a glob"))
                .anySatisfy(v -> assertThat(v).contains("declares no outputVariables"))
                .anySatisfy(v -> assertThat(v).contains("searchAttributes.card reads the sensitive variable"))
                .anySatisfy(v -> assertThat(v).contains("llm.allowSensitiveVariables: true"));

        var keyed = mapper.readTree("""
                id: payment
                name: Payment
                sensitiveVariables: [cardNumber]
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: paid, type: WAIT_FOR_MESSAGE, name: Paid, preconditionStepId: start, messageName: paid, correlationExpression: cardNumber}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, keyed))
                .anySatisfy(v -> assertThat(v).contains("correlationExpression reads the sensitive variable"));
    }

    @Test
    void anAgentStepReadingSensitiveVariablesNeedsTheOptInAsTheEngineDoes() throws Exception {
        var mapper = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper();
        var refused = mapper.readTree("""
                id: claims
                name: Claims
                sensitiveVariables: ["patient.*"]
                steps:
                  - {id: start, type: START, name: Start}
                  - id: assess
                    type: AGENT
                    name: Assess
                    preconditionStepId: start
                    agent:
                      ref: claims-assessor
                      taskPrompt: "Assess claim ${claimId}"
                      input: {claim: "${claimId}", records: ["${patient.history}"]}
                      outputVariable: assessment
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, refused))
                .anySatisfy(v -> assertThat(v).contains("step 'assess'").contains("patient")
                        .contains("agent.allowSensitiveVariables: true"));

        ((com.fasterxml.jackson.databind.node.ObjectNode) refused.path("steps").get(1).path("agent"))
                .put("allowSensitiveVariables", true);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, refused)).isEmpty();
    }

    @Test
    void aRemovedStepTypeFailsTheBuildWithWhatToUseInstead() throws Exception {
        var mapper = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper();
        var agent = mapper.readTree("""
                id: support
                name: Support
                steps:
                  - {id: start, type: START, name: Start}
                  - id: triage
                    type: AGENT_CALL
                    name: Triage
                    preconditionStepId: start
                    agent: {connection: claude, goal: "Help", maxSteps: 2, tools: []}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, agent)).containsExactly(
                "Step 'triage': AGENT_CALL was removed in 2.34.0; use the AGENT step (agents from the IA catalogue)"
                        + " — see " + io.mateu.workflow.analysis.RemovedStepTypes.AGENT_GUIDE);
    }

    @Test
    void definitionRetentionFollowsTheEnginesRules() throws Exception {
        var mapper = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper();
        for (var retention : new String[]{"P30D", "forever", "{completed: P30D, error: P180D, compensationFailed: forever}"}) {
            var good = mapper.readTree("""
                    id: kept
                    name: Kept
                    retention: %s
                    steps:
                      - {id: start, type: START, name: Start}
                    """.formatted(retention));
            assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).as(retention).isEmpty();
        }

        // The schema's pattern lets these through; the shared rules do not.
        for (var retention : new String[]{"P0D", "PT", "P"}) {
            var bad = mapper.readTree("""
                    id: kept
                    name: Kept
                    retention: %s
                    steps:
                      - {id: start, type: START, name: Start}
                    """.formatted(retention));
            assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad)).as(retention)
                    .anySatisfy(v -> assertThat(v).contains("retention"));
        }
        // And the schema refuses what is not even shaped like a duration, or a status that never ends.
        for (var retention : new String[]{"30d", "P1M", "{running: P1D}", "{error: P1M}", "{}"}) {
            var bad = mapper.readTree("""
                    id: kept
                    name: Kept
                    retention: %s
                    steps:
                      - {id: start, type: START, name: Start}
                    """.formatted(retention));
            assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad)).as(retention).isNotEmpty();
        }
    }

    @Test
    void agentStepsValidateExplicitConfigurationAndTemplates() throws Exception {
        var good = json("""
                {"name":"Synthetic assessment","steps":[
                  {"id":"start","name":"Start","type":"START"},
                  {"id":"assess","name":"Assess","type":"AGENT","preconditionStepId":"start",
                   "agent":{"ref":"synthetic","outputVariable":"assessment","mcp":[],"input":{"id":"${caseId}"}}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();
        var agent = (com.fasterxml.jackson.databind.node.ObjectNode) good.path("steps").get(1).path("agent");
        agent.put("taskPrompt", "Assess ${caseId +}");
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).anyMatch(problem -> problem.contains("agent.taskPrompt"));
        agent.remove("taskPrompt");
        var step = (com.fasterxml.jackson.databind.node.ObjectNode) good.path("steps").get(1);
        step.put("retries", 1);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).anyMatch(problem -> problem.contains("retries"));
        step.put("retries", 0);
        agent.put("model", "forbidden-override");
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).anyMatch(problem -> problem.contains("model"));
    }

    @Test
    void cronFilesValidateInBothForms() throws Exception {
        assertThat(validate(SpecValidator.Kind.CRON, "/valid/workflows/cron.yaml")).isEmpty();
        var keyed = new YAMLMapper().readTree("""
                schedules:
                  - cron: "@daily"
                    workflow: nightly
                """);
        assertThat(validator.validate(SpecValidator.Kind.CRON, keyed)).isEmpty();
        assertThat(SpecValidator.cronEntries(keyed)).hasSize(1);
    }

    @Test
    void cronFileEntriesNeedCronAndWorkflowAndValidValues() throws Exception {
        var doc = new YAMLMapper().readTree("""
                - workflow: nightly
                - cron: "0 0 9 * * *"
                - cron: "61 0 9 * * *"
                  workflow: nightly
                  zone: Nowhere/Land
                  variables: {a: {nested: true}}
                """);
        var violations = validator.validate(SpecValidator.Kind.CRON, doc);
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("cron"))
                .anySatisfy(v -> assertThat(v).contains("workflow"))
                .anySatisfy(v -> assertThat(v).contains("entry 2: '61 0 9 * * *' is not a valid cron expression"))
                .anySatisfy(v -> assertThat(v).contains("entry 2: 'Nowhere/Land' is not a valid time zone"))
                .anySatisfy(v -> assertThat(v).contains("/2/variables/a"));
    }

    @Test
    void definitionSchedulesAreValidated() throws Exception {
        var doc = new YAMLMapper().readTree("""
                name: Bad schedules
                schedules:
                  - cron: "0 0 9 * * *"
                    zone: Europe/Madrid
                  - cron: "0 9 * * *"
                    variables: {k: v}
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, doc))
                .containsExactly("schedules[1]: '0 9 * * *' is not a valid cron expression"
                        + " (six fields, seconds first, e.g. \"0 0 9 * * MON-FRI\")");
    }

    @Test
    void scheduleCatchUpAndOverlapAreValidated() throws Exception {
        var good = new YAMLMapper().readTree("""
                - { cron: "0 0 2 * * *", workflow: nightly, misfire: fireAll, misfireGrace: PT15M, overlap: skip }
                """);
        assertThat(validator.validate(SpecValidator.Kind.CRON, good)).isEmpty();

        var doc = new YAMLMapper().readTree("""
                name: Bad policies
                schedules:
                  - { cron: "0 0 2 * * *", misfireGrace: PT0S }
                  - { cron: "0 0 2 * * *", misfireGrace: PXYZ }
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, doc))
                .anySatisfy(v -> assertThat(v).contains("schedules[0]: misfireGrace 'PT0S' is not a positive ISO-8601"))
                .anySatisfy(v -> assertThat(v).contains("schedules[1]: misfireGrace 'PXYZ'"));
        var unknown = new YAMLMapper().readTree("""
                - { cron: "0 0 2 * * *", workflow: nightly, misfire: later, overlap: queue }
                """);
        assertThat(validator.validate(SpecValidator.Kind.CRON, unknown)).isNotEmpty();
    }

    @Test
    void scheduleIdsAreSlugsDeclaredOncePerList() throws Exception {
        var cron = new YAMLMapper().readTree("""
                - id: nightly
                  cron: "@daily"
                  workflow: nightly
                - id: nightly
                  cron: "@hourly"
                  workflow: nightly
                - id: "not a slug"
                  cron: "@hourly"
                  workflow: nightly
                """);
        assertThat(validator.validate(SpecValidator.Kind.CRON, cron))
                .anySatisfy(v -> assertThat(v).contains("entry 2: 'not a slug' is not a valid schedule id"))
                .anySatisfy(v -> assertThat(v).isEqualTo("schedule id 'nightly' is declared more than once"));

        var definition = new YAMLMapper().readTree("""
                name: Named schedules
                schedules:
                  - id: morning
                    cron: "0 0 9 * * *"
                  - id: morning
                    cron: "0 0 10 * * *"
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, definition))
                .containsExactly("schedules: schedule id 'morning' is declared more than once");
    }

    /**
     * A definition carrying a hand-made diagram arrangement passes the build gate. The graph editor
     * writes `layout` into .ec files, and the schema root refuses anything it does not declare — so
     * without this the plugin would fail the build of every project whose workflows had been
     * arranged.
     */
    @Test
    void anArrangedWorkflowPasses() throws Exception {
        assertThat(validate(SpecValidator.Kind.WORKFLOW, "/valid/workflows/arranged.yaml")).isEmpty();
    }

    @Test
    void validFormPasses() throws Exception {
        assertThat(validate(SpecValidator.Kind.FORM, "/valid/forms/approval.json")).isEmpty();
    }

    @Test
    void validRulesPass() throws Exception {
        assertThat(validate(SpecValidator.Kind.RULE, "/valid/rules/expression.yaml")).isEmpty();
        assertThat(validate(SpecValidator.Kind.RULE, "/valid/rules/decision-table.json")).isEmpty();
    }

    @Test
    void validTaskContractPasses() throws Exception {
        assertThat(validate(SpecValidator.Kind.TASK, "/valid/tasks/greet.json")).isEmpty();
    }

    @Test
    void aTaskWithABadTypeAndANonConstantErrorCodeFails() throws Exception {
        var violations = validate(SpecValidator.Kind.TASK, "/invalid/tasks/bad-type-and-code.json");
        // An unknown attribute type and an error code that is not a Java identifier are both rejected.
        assertThat(violations).isNotEmpty();
        assertThat(String.join("\n", violations)).contains("amount").contains("code");
    }

    @Test
    void joinOnGuardedPreconditionWarnsButStaysValid() throws Exception {
        JsonNode document = load("/valid/workflows/join-on-guarded-branch.json");
        // Legal (fail-closed dataflow) → no violation…
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, document)).isEmpty();
        // …but exactly one warning pointing at the guarded branch.
        assertThat(validator.warnings(SpecValidator.Kind.WORKFLOW, document)).containsExactly(
                "JOIN 'join' waits on guarded step 'maybe' — if its guard is false the join"
                        + " never fires and the flow beyond it is cancelled.");
    }

    @Test
    void joinOnUnguardedPreconditionsProducesNoWarnings() throws Exception {
        JsonNode document = load("/valid/workflows/join-unguarded.json");
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, document)).isEmpty();
        assertThat(validator.warnings(SpecValidator.Kind.WORKFLOW, document)).isEmpty();
    }

    @Test
    void nonWorkflowKindsNeverWarn() throws Exception {
        assertThat(validator.warnings(SpecValidator.Kind.FORM, load("/valid/forms/approval.json"))).isEmpty();
        assertThat(validator.warnings(SpecValidator.Kind.RULE, load("/valid/rules/decision-table.json"))).isEmpty();
    }

    @Test
    void aCompensationStepNeedsNoWayInOfItsOwn() throws Exception {
        // It is declared on the step it undoes and started by the rollback pipeline. Requiring a
        // precondition here is what produced the anchor-with-a-false-guard, and an anchor written
        // without the guard is a compensation wired into the happy path.
        assertThat(validate(SpecValidator.Kind.WORKFLOW, "/valid/workflows/compensation.json")).isEmpty();
    }

    @Test
    void aStepNothingCanStartIsReported() throws Exception {
        assertThat(validate(SpecValidator.Kind.WORKFLOW, "/invalid/workflows/unreachable-step.json"))
                .anySatisfy(v -> assertThat(v).contains("'orphan'", "nothing would ever start it"));
    }

    @Test
    void duplicateStepIdIsReported() throws Exception {
        assertThat(validate(SpecValidator.Kind.WORKFLOW, "/invalid/workflows/duplicate-id.json"))
                .anySatisfy(v -> assertThat(v).contains("Duplicate step id 's1'"));
    }

    @Test
    void danglingReferenceAndBadCronAreReported() throws Exception {
        List<String> violations = validate(SpecValidator.Kind.WORKFLOW, "/invalid/workflows/dangling-and-cron.yaml");
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("unknown precondition step 'nope'"));
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("not a valid cron expression"));
    }

    @Test
    void badJexlAndSchemaViolationBothReported() throws Exception {
        List<String> violations = validate(SpecValidator.Kind.WORKFLOW, "/invalid/workflows/bad-jexl-and-schema.json");
        // schema: status not in the allowed enum
        assertThat(violations).anySatisfy(v -> assertThat(v).containsIgnoringCase("status"));
        // semantic: unparseable precondition expression
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("invalid JEXL expression"));
    }

    @Test
    void badCorrelationExpressionJexlIsReported() throws Exception {
        List<String> violations = validate(SpecValidator.Kind.WORKFLOW, "/invalid/workflows/bad-correlation-jexl.json");
        assertThat(violations).anySatisfy(v -> assertThat(v)
                .contains("correlationExpression")
                .contains("invalid JEXL expression"));
        // The syntactically valid SEND_MESSAGE correlationExpression is not flagged.
        assertThat(violations).noneSatisfy(v -> assertThat(v).contains("step 'send' correlationExpression"));
    }

    @Test
    void formMissingFieldsIsReported() throws Exception {
        assertThat(validate(SpecValidator.Kind.FORM, "/invalid/forms/missing-fields.json"))
                .anySatisfy(v -> assertThat(v).containsIgnoringCase("fields"));
    }

    @Test
    void decisionTableArityIsReported() throws Exception {
        List<String> violations = validate(SpecValidator.Kind.RULE, "/invalid/rules/bad-arity.json");
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("'when' must have 2 cells"));
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("'then' must have 1 cells"));
    }

    @Test
    void ruleBadJexlIsReported() throws Exception {
        List<String> violations = validate(SpecValidator.Kind.RULE, "/invalid/rules/bad-jexl.yaml");
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("invalid JEXL expression"));
    }

    @Test
    void preconditionsDeclaredAsLinksAreSeenByTheStructuralChecks() throws Exception {
        // Read only preconditionStepIds/preconditionStepId and every one of these steps looks like
        // it waits for nothing, which the roots rule reports as a step nothing would ever start.
        assertThat(validate(SpecValidator.Kind.WORKFLOW, "/valid/workflows/link-preconditions.json")).isEmpty();
    }

    @Test
    void anUnparseableConditionOnALinkIsAViolation() throws Exception {
        JsonNode document = new ObjectMapper().readTree("""
                {
                  "id": "bad-link-jexl", "name": "Bad link JEXL", "version": 1,
                  "steps": [
                    { "id": "start", "type": "START", "name": "Start" },
                    { "id": "next", "type": "ACTION", "name": "Next", "topic": "work",
                      "preconditions": [ { "stepId": "start", "expression": "amount >" } ] }
                  ]
                }
                """);

        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, document))
                .anySatisfy(violation -> assertThat(violation)
                        .contains("step 'next' precondition on 'start'")
                        .contains("invalid JEXL expression"));
    }

    private static JsonNode json(String text) throws Exception {
        return new ObjectMapper().readTree(text);
    }

    private static final String SYNC_BOOKING = """
            {"id": "sync", "name": "Sync", "version": 1,
             "syncInvocation": {"enabled": true, "onFailure": "REPLY_AFTER_COMPENSATION"},
             "steps": [
               {"id": "start", "type": "START", "name": "Start"},
               {"id": "choice", "type": "CHOICE", "name": "Choice", "preconditionStepId": "start"},
               {"id": "ok", "type": "REPLY", "name": "Ok", "replyVariables": ["bookingId"], "preconditionStepId": "choice"},
               {"id": "ko", "type": "REPLY", "name": "Ko", "replyExpression": "{'ok': false}", "preconditionStepId": "choice"},
               {"id": "end", "type": "END", "name": "End", "preconditionStepId": "ok"},
               {"id": "silent", "type": "END", "name": "Silent", "preconditionStepId": "choice"}
             ]}
            """;

    @Test
    void replyStepsOnDifferentChoiceBranchesPassWithAWarningForASilentEnd() throws Exception {
        var doc = json(SYNC_BOOKING);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, doc)).isEmpty();
        assertThat(validator.warnings(SpecValidator.Kind.WORKFLOW, doc)).anyMatch(w -> w.contains("silent"));
    }

    @Test
    void twoRepliesOnOnePathFailTheBuild() throws Exception {
        var doc = json("""
                {"id": "twice", "name": "Twice", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "r1", "type": "REPLY", "name": "R1", "preconditionStepId": "start"},
                  {"id": "r2", "type": "REPLY", "name": "R2", "preconditionStepId": "r1"}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, doc)).anyMatch(v -> v.contains("same path"));
    }

    @Test
    void aSyncInvocableWorkflowWithoutAReplyFailsTheBuild() throws Exception {
        var doc = json("""
                {"id": "mute", "name": "Mute", "version": 1, "syncInvocation": {"enabled": true}, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "end", "type": "END", "name": "End", "preconditionStepId": "start"}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, doc)).anyMatch(v -> v.contains("no REPLY step"));
    }

    @Test
    void aReplyWithBothSourcesOrABadExpressionFails() throws Exception {
        var both = json("""
                {"id": "both", "name": "Both", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "r", "type": "REPLY", "name": "R", "preconditionStepId": "start",
                   "replyVariables": ["a"], "replyExpression": "b"}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, both)).isNotEmpty();
        var bad = json("""
                {"id": "bad", "name": "Bad", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "r", "type": "REPLY", "name": "R", "preconditionStepId": "start", "replyExpression": "{{{"}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad)).anyMatch(v -> v.contains("replyExpression"));
    }

    @Test
    void aReplyTemplateWithABrokenExpressionFailsTheBuild() throws Exception {
        var doc = json("""
                {"id": "t", "name": "T", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "r", "type": "REPLY", "name": "R", "preconditionStepId": "start",
                   "replyTemplate": {"ok": "${a}", "bad": ["${b +}"], "open": "x ${y"}}
                ]}
                """);
        var violations = validator.validate(SpecValidator.Kind.WORKFLOW, doc);
        assertThat(violations).anyMatch(v -> v.contains("replyTemplate") && (v.contains("bad") || v.contains("Unterminated")));
    }

    @Test
    void aPublishEventNeedsItsEventBlockAndValidTemplates() throws Exception {
        var missing = json("""
                {"id": "p", "name": "P", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "pub", "type": "PUBLISH_EVENT", "name": "Pub", "preconditionStepId": "start"}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, missing)).isNotEmpty();
        var bad = json("""
                {"id": "p", "name": "P", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "pub", "type": "PUBLISH_EVENT", "name": "Pub", "preconditionStepId": "start",
                   "event": {"destination": "d", "type": "t", "payload": {"x": "${a +}"}}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad)).anyMatch(v -> v.contains("event.payload"));
        var good = json("""
                {"id": "p", "name": "P", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "pub", "type": "PUBLISH_EVENT", "name": "Pub", "preconditionStepId": "start",
                   "event": {"destination": "d", "type": "t", "key": "${k}", "payload": {"x": "${a}"}}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();
    }

    @Test
    void anHttpCallIsCheckedForStructureSecretsAndTemplates() throws Exception {
        var good = json("""
                {"id": "h", "name": "H", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "call", "type": "HTTP_CALL", "name": "Call", "preconditionStepId": "start",
                   "http": {"url": "https://api.x.com/o/${id}", "method": "POST",
                            "auth": {"type": "bearer", "token": "${secret:PARTNER}"},
                            "body": {"a": "${id}"}, "output": {"v": "body.x"}}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();
        var leaky = json("""
                {"id": "h", "name": "H", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "call", "type": "HTTP_CALL", "name": "Call", "preconditionStepId": "start",
                   "http": {"url": "https://api.x.com", "auth": {"type": "bearer", "token": "sk_live_123"},
                            "body": {"a": "${id +}"}, "output": {"v": "body.("}}}
                ]}
                """);
        var violations = validator.validate(SpecValidator.Kind.WORKFLOW, leaky);
        assertThat(violations).anyMatch(v -> v.contains("auth.token"));
        assertThat(violations).anyMatch(v -> v.contains("http.body"));
        assertThat(violations).anyMatch(v -> v.contains("http.output.v"));
    }

    @Test
    void aConnectorOperationIsCheckedAgainstTheConnectorsOnTheClasspath() throws Exception {
        // connectors/slack.ecconnector and github.ecconnector are on the test classpath, as a pack would be.
        var good = json("""
                {"id": "c", "name": "C", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "notify", "type": "HTTP_CALL", "name": "Notify", "preconditionStepId": "start",
                   "http": {"operation": "slack/chat.postMessage", "auth": {"credential": "slack-acme"},
                            "input": {"channel": "#bookings", "text": "Booking ${bookingId} confirmed"},
                            "output": {"messageTs": "ts"},
                            "errors": {"archived": {"when": "body.error == 'is_archived'"}}}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();
        var bad = json("""
                {"id": "c", "name": "C", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "a", "type": "HTTP_CALL", "name": "A", "preconditionStepId": "start",
                   "http": {"operation": "slack/chat.postMessage", "method": "GET",
                            "input": {"channel": "${room +}", "colour": "red"}, "errorWhen": "body.ok =="}},
                  {"id": "b", "type": "HTTP_CALL", "name": "B", "preconditionStepId": "a",
                   "http": {"operation": "jira/issues.create"}},
                  {"id": "c", "type": "HTTP_CALL", "name": "C", "preconditionStepId": "b",
                   "http": {"operation": "github@1/issues.close"}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, bad))
                .anyMatch(v -> v.contains("which defines method"))
                .anyMatch(v -> v.contains("must give input 'text'"))
                .anyMatch(v -> v.contains("gives input 'colour'"))
                .anyMatch(v -> v.contains("http.input.channel"))
                .anyMatch(v -> v.contains("http.errorWhen"))
                .anyMatch(v -> v.contains("connector 'jira'"))
                .anyMatch(v -> v.contains("'issues.close'"));
    }

    @Test
    void aConnectorFileIsValidatedAndThenNameable() throws Exception {
        var mapper = new YAMLMapper();
        var connector = mapper.readTree("""
                id: frontdesk
                version: 2
                title: Front desk
                baseUrl: https://frontdesk.example.com/api
                auth: { types: [api-key] }
                operations:
                  guests.notify:
                    title: Notify a guest
                    method: POST
                    path: /guests/${guestId}/notifications
                    input:
                      guestId: { type: string, required: true }
                      message: { type: string, required: true }
                    body: { message: "${message}" }
                    output:
                      notificationId: { from: body.id }
                """);
        assertThat(validator.validate(SpecValidator.Kind.CONNECTOR, connector)).isEmpty();
        var step = json("""
                {"id": "c", "name": "C", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "tell", "type": "HTTP_CALL", "name": "Tell the guest", "preconditionStepId": "start",
                   "http": {"operation": "frontdesk/guests.notify", "input": {"guestId": "${guestId}", "message": "Hi"}}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, step)).anyMatch(v -> v.contains("'frontdesk'"));
        validator.addConnector(connector);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, step)).isEmpty();

        var broken = mapper.readTree("""
                id: frontdesk
                version: 3
                baseUrl: https://frontdesk.example.com/api
                operations:
                  guests.notify:
                    path: /guests/${guest}
                    colour: red
                    errorWhen: "status =="
                """);
        assertThat(validator.validate(SpecValidator.Kind.CONNECTOR, broken))
                .anyMatch(v -> v.contains("colour"))
                .anyMatch(v -> v.contains("references 'guest'"))
                .anyMatch(v -> v.contains("errorWhen"));
    }

    @Test
    void llmCallsAreCheckedByTheSharedRulesAndTheirTemplatesParsed() throws Exception {
        var good = json("""
                {"id": "l", "name": "L", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "triage", "type": "LLM_CALL", "name": "Triage", "preconditionStepId": "start",
                   "llm": {"connection": "claude", "model": "claude-sonnet-5-5", "system": "You triage.",
                           "prompt": "${guest} wrote: ${complaint}", "maxTokens": 512,
                           "responseSchema": {"type": "object", "required": ["category"]},
                           "output": {"category": "json.category"}, "usageVariable": "usage"}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();
        var bad = json("""
                {"id": "l", "name": "L", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "triage", "type": "LLM_CALL", "name": "Triage", "preconditionStepId": "start",
                   "llm": {"connection": "claude", "prompt": "${guest +} ${secret:KEY}", "system": "${(",
                           "output": {"category": "json.("}}},
                  {"id": "nollm", "type": "LLM_CALL", "name": "No block", "preconditionStepId": "start"}
                ]}
                """);
        var violations = validator.validate(SpecValidator.Kind.WORKFLOW, bad);
        assertThat(violations).anyMatch(v -> v.contains("must never reach a prompt"));
        assertThat(violations).anyMatch(v -> v.contains("llm.system"));
        assertThat(violations).anyMatch(v -> v.contains("llm.output.category"));
        assertThat(violations).anyMatch(v -> v.contains("'nollm' must define an llm block"));
    }

    @Test
    void momentsAreCheckedByTheSharedRules() throws Exception {
        var good = json("""
                {"id": "m", "name": "M", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "wait", "type": "TIMER", "name": "Wait", "preconditionStepId": "start",
                   "until": {"date": "${checkinDate}", "offset": "-P3D", "at": "09:00", "zone": "${hotelZone}", "ifPast": "timeout"}},
                  {"id": "pay", "type": "WAIT_FOR_MESSAGE", "name": "Pay", "preconditionStepId": "wait",
                   "messageName": "paid", "correlationExpression": "bookingId", "deadline": "${checkinDate}"}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();
        var bad = json("""
                {"id": "m", "name": "M", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "wait", "type": "TIMER", "name": "Wait", "preconditionStepId": "start",
                   "until": {"date": "${checkinDate +}", "offset": "3 days", "zone": "Mars/Olympus"}},
                  {"id": "pay", "type": "WAIT_FOR_MESSAGE", "name": "Pay", "preconditionStepId": "wait",
                   "messageName": "paid", "correlationExpression": "bookingId",
                   "deadline": {"date": "${checkinDate}", "ifPast": "fire"}}
                ]}
                """);
        var violations = validator.validate(SpecValidator.Kind.WORKFLOW, bad);
        assertThat(violations).anyMatch(v -> v.contains("until offset"));
        assertThat(violations).anyMatch(v -> v.contains("Mars/Olympus"));
        assertThat(violations).anyMatch(v -> v.contains("deadline has an unknown field 'ifPast'"));
    }

    @Test
    void flowControlAndLongLivedProcessesAreCheckedByTheSharedRules() throws Exception {
        var good = json("""
                {"id": "a", "name": "A", "version": 1, "businessKeyPolicy": "allowAfterFinished",
                 "startPolicy": {"key": "${customerId}", "throttle": {"limit": 10, "period": "PT1M", "onLimit": "drop"},
                   "singleton": "replace"},
                 "triggers": [{"destination": "orders", "type": "com.acme.order.updated",
                   "startPolicy": {"key": "${data.customerId}", "debounce": "PT30S"}}],
                 "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "call", "type": "ACTION", "name": "Call", "priority": 90, "preconditionStepId": "start"},
                  {"id": "next", "type": "CONTINUE_AS_NEW", "name": "Next", "preconditionStepId": "call",
                   "continueAsNew": {"version": "latest", "variables": {"month": "${month + 1}"}}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, good)).isEmpty();

        var bad = json("""
                {"id": "a", "name": "A", "version": 1, "businessKeyPolicy": "reuse",
                 "syncInvocation": {"enabled": true},
                 "startPolicy": {"debounce": "PT1S", "throttle": {"limit": 0, "period": "PT1M"}},
                 "triggers": [{"destination": "orders", "type": "x", "startPolicy": {"key": "${data.id}"}}],
                 "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "wait", "type": "TIMER", "name": "Wait", "duration": 1000, "priority": 5, "preconditionStepId": "start"},
                  {"id": "next", "type": "CONTINUE_AS_NEW", "name": "Next", "preconditionStepId": "wait"},
                  {"id": "after", "type": "END", "name": "After", "preconditionStepId": "next"}
                ]}
                """);
        var violations = validator.validate(SpecValidator.Kind.WORKFLOW, bad);
        assertThat(violations).anyMatch(v -> v.contains("businessKeyPolicy"));
        assertThat(violations).anyMatch(v -> v.contains("debounce cannot apply to a definition invocable synchronously"));
        assertThat(violations).anyMatch(v -> v.contains("limit must be a whole number"));
        assertThat(violations).anyMatch(v -> v.contains("triggers[0].startPolicy") && v.contains("at least one of"));
        assertThat(violations).anyMatch(v -> v.contains("priority applies to steps that dispatch a task"));
        assertThat(violations).anyMatch(v -> v.contains("no step may follow it"));
    }

    @Test
    void flowControlAndTriggerKeysMayNotReadSensitiveVariables() throws Exception {
        var bad = json("""
                {"id": "a", "name": "A", "version": 1, "sensitiveVariables": ["card*"],
                 "startPolicy": {"key": "${cardNumber}", "singleton": "skip"},
                 "triggers": [{"destination": "orders", "type": "x", "businessKey": "o-${data.card}",
                   "variables": {"cardNumber": "${data.card}"}}],
                 "steps": [{"id": "start", "type": "START", "name": "Start"},
                   {"id": "end", "type": "END", "name": "End", "preconditionStepId": "start"}]}
                """);
        var violations = validator.validate(SpecValidator.Kind.WORKFLOW, bad);
        assertThat(violations).anyMatch(v -> v.contains("startPolicy.key reads the sensitive variable(s) cardNumber"));
        assertThat(violations).anyMatch(v -> v.contains("triggers[0].businessKey reads the event field(s)"));
    }

    private List<String> transform(String shapeStep) throws Exception {
        return validator.validate(SpecValidator.Kind.WORKFLOW, new YAMLMapper().readTree("""
                id: shape-order
                name: Shape an order
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                %s
                  - { id: end, type: END, name: End, preconditionStepId: shape }
                """.formatted(shapeStep.indent(2).stripTrailing())));
    }

    @Test
    void aTransformIsValidatedAsTheEngineDoes() throws Exception {
        assertThat(transform("""
                - id: shape
                  type: TRANSFORM
                  name: Shape
                  preconditionStepId: start
                  set:
                    total: "${sum(items, i -> i.price * i.qty)}"
                    title: "Order ${orderId}"
                  unset: [raw]
                """)).isEmpty();
        assertThat(transform("""
                - { id: shape, type: TRANSFORM, name: Shape, preconditionStepId: start }
                """)).anyMatch(v -> v.contains("must set or unset at least one variable"));
        assertThat(transform("""
                - id: shape
                  type: TRANSFORM
                  name: Shape
                  preconditionStepId: start
                  set: { total: "${(x -> x)(1)}" }
                """)).anyMatch(v -> v.contains("step 'shape' set.total") && v.contains("library function"));
        assertThat(transform("""
                - id: shape
                  type: TRANSFORM
                  name: Shape
                  preconditionStepId: start
                  set: { process: "${1}" }
                """)).anyMatch(v -> v.contains("'process' is a name every template already reads"));
        assertThat(transform("""
                - id: shape
                  type: ACTION
                  name: Shape
                  preconditionStepId: start
                  set: { total: "${1}" }
                """)).anyMatch(v -> v.contains("set applies only to TRANSFORM steps"));
    }

    @Test
    void stepMappingsAreValidatedAsTheEngineDoes() throws Exception {
        assertThat(transform("""
                - id: shape
                  type: ACTION
                  name: Charge
                  topic: work
                  preconditionStepId: start
                  input:
                    amount: "${booking.total}"
                    currency: EUR
                  output:
                    chargeId: "id"
                """)).isEmpty();
        assertThat(transform("""
                - id: shape
                  type: ACTION
                  name: Charge
                  preconditionStepId: start
                  input: { amount: "${booking.total +}" }
                """)).anyMatch(v -> v.contains("step 'shape' input"));
        assertThat(transform("""
                - id: shape
                  type: ACTION
                  name: Charge
                  preconditionStepId: start
                  output: { chargeId: "id +" }
                """)).anyMatch(v -> v.contains("step 'shape' output.chargeId"));
        assertThat(transform("""
                - id: shape
                  type: PROCESS
                  name: Child
                  childWorkflowDefinitionId: child
                  preconditionStepId: start
                  outputVariables: [x]
                  output: { y: "x" }
                """)).anyMatch(v -> v.contains("output and outputVariables"));
        assertThat(transform("""
                - id: shape
                  type: HTTP_CALL
                  name: Call
                  preconditionStepId: start
                  http: { method: GET, url: "https://example.org" }
                  input: { a: "b" }
                """)).anyMatch(v -> v.contains("http.input / http.output"));
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, new YAMLMapper().readTree("""
                id: pay
                name: Pay
                version: 1
                sensitiveVariables: [cardNumber]
                steps:
                  - { id: start, type: START, name: Start }
                  - id: charge
                    type: ACTION
                    name: Charge
                    preconditionStepId: start
                    input: { pan: "${cardNumber}" }
                  - { id: end, type: END, name: End, preconditionStepId: charge }
                """))).anyMatch(v -> v.contains("input.pan reads the sensitive variable(s) cardNumber"));
    }
}
