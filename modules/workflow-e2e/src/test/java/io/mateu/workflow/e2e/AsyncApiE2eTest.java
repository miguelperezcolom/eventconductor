package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.domain.aggregates.EventReceipt;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * One AsyncAPI document, two workflows: a PUBLISH_EVENT that sends the document's message and a trigger that starts
 * on it — destination, type, key and business key all from the document, the payload checked against the message's
 * schema when it arrives.
 */
class AsyncApiE2eTest extends AbstractE2eTest {

    static final String EVENTS = """
            asyncapi: 3.0.0
            info: { title: Hotel events, version: "1" }
            channels:
              requests:
                address: hotel.requests
                x-eventconductor-destination: e2e-loopback
                messages:
                  requested:
                    name: com.acme.e2e.asyncapi.requested
                    correlationId: { location: "$message.payload#/requestId" }
                    payload:
                      type: object
                      required: [requestId, guest]
                      properties:
                        requestId: { type: string }
                        guest: { type: string }
            operations:
              sendRequest:
                action: send
                channel: { $ref: "#/channels/requests" }
              onRequest:
                action: receive
                channel: { $ref: "#/channels/requests" }
            """;

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired InboundEventService inbound;
    @Autowired io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase directoryImport;

    @Autowired org.springframework.context.ApplicationContext context;
    io.mateu.workflow.infra.in.rest.AsyncApiExportController export;

    void deploy(Path dir) throws Exception {
        Files.createDirectories(dir.resolve("specs"));
        Files.writeString(dir.resolve("specs/hotel-events.yaml"), EVENTS);
        Files.writeString(dir.resolve("asyncapi-sender.ec.yaml"), """
                id: asyncapi-sender
                name: Sends the request
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: send
                    type: PUBLISH_EVENT
                    name: Request
                    preconditionStepId: start
                    event:
                      asyncapi: specs/hotel-events.yaml
                      operation: sendRequest
                      payload: { requestId: "${requestId}", guest: "${guest}" }
                  - id: end
                    type: END
                    name: End
                    preconditionStepId: send
                """);
        Files.writeString(dir.resolve("asyncapi-receiver.ec.yaml"), """
                id: asyncapi-receiver
                name: Handles the request
                version: 1
                triggers:
                  - id: on-request
                    asyncapi: specs/hotel-events.yaml
                    operation: onRequest
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: end
                    type: END
                    name: End
                    preconditionStepId: start
                """);
        assertThat(directoryImport.handle(List.of(dir.toString())).errors()).isEmpty();
    }

    @Test
    void theSentMessageStartsTheWorkflowThatReceivesIt(@TempDir Path dir) throws Exception {
        deploy(dir);
        var send = definitions.findById("asyncapi-sender").orElseThrow().steps().get(1).event();
        assertThat(send.destination()).isEqualTo("e2e-loopback");
        assertThat(send.type()).isEqualTo("com.acme.e2e.asyncapi.requested");
        assertThat(send.key()).isEqualTo("${requestId}");

        createProcess("asyncapi-sender", "sender-R-1", new io.mateu.workflow.dtos.Variable("requestId", "R-1"),
                new io.mateu.workflow.dtos.Variable("guest", "Ana"));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(processRepository.findByBusinessKey("asyncapi-receiver-R-1")).isPresent());
        assertThat(process("asyncapi-receiver-R-1").getVariables()).contains(new Variable("guest", "Ana"));
    }

    @Test
    void aMessageOutsideThePayloadSchemaStartsNothingAndSaysWhy(@TempDir Path dir) throws Exception {
        deploy(dir);
        var result = inbound.receive(new InboundEvent("e2e-loopback", "bad-1", "e2e/asyncapi", "com.acme.e2e.asyncapi.requested",
                null, null, null, "application/json", "{\"requestId\":\"R-2\"}", Map.of()));

        assertThat(result.started()).isZero();
        assertThat(result.receipts()).anySatisfy(receipt -> {
            assertThat(receipt.outcome()).isEqualTo(EventReceipt.Outcome.ERROR);
            assertThat(receipt.detail()).contains("payload schema").contains("guest");
        });
        assertThat(processRepository.findByBusinessKey("asyncapi-receiver-R-2")).isEmpty();
    }

    @Test
    void theExportReadsBackIntoTheSameDestinationsAndTypes(@TempDir Path dir) throws Exception {
        deploy(dir);
        var access = new io.mateu.workflow.infra.config.MessageApiProperties();
        access.setAllowAnonymous(true);
        // Not a web application here: the controller is built over the engine's own beans.
        export = new io.mateu.workflow.infra.in.rest.AsyncApiExportController(definitions,
                context.getBeanProvider(io.mateu.workflow.application.out.TaskContractRepository.class),
                context.getBeanProvider(io.mateu.workflow.application.out.WorkflowDefinitionExpander.class), access);
        var deployed = new com.fasterxml.jackson.databind.ObjectMapper().readTree(export.ofDeployed(null, "asyncapi-sender", "json").getBody());
        assertThat(deployed.path("asyncapi").asText()).isEqualTo("3.0.0");
        assertThat(deployed.at("/operations/send/action").asText()).isEqualTo("send");
        assertThat(deployed.at("/channels/e2e-loopback/x-eventconductor-destination").asText()).isEqualTo("e2e-loopback");
        assertThat(deployed.at("/components/messages/com.acme.e2e.asyncapi.requested/name").asText())
                .isEqualTo("com.acme.e2e.asyncapi.requested");

        // A definition as written, its document attached: the same, nothing deployed.
        var source = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper().readValue(
                Files.readString(dir.resolve("asyncapi-receiver.ec.yaml")), Map.class);
        @SuppressWarnings("unchecked")
        var yaml = export.ofDocument(null, new io.mateu.workflow.infra.in.rest.AsyncApiExportController.AsyncApiExportRequest(
                source, Map.of("specs/hotel-events.yaml", EVENTS)), "yaml").getBody();
        assertThat(yaml).contains("asyncapi: \"3.0.0\"").contains("trigger-on-request").contains("action: \"receive\"")
                .contains("required:").contains("guest");
    }
}
