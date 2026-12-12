package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.sync.SyncInvocationService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.integration.specs.OpenApiTriggerController;
import io.mateu.workflow.integration.specs.OpenApiTriggerProperties;
import io.mateu.workflow.security.CallerResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * A trigger that names an OpenAPI operation, end to end: the document next to the definition, the import that gives
 * the trigger the operation's contract, and the endpoint (through Spring MVC) that checks the request and starts
 * the process — asynchronously (202 and the process id) or, for a sync-invocable workflow, answering with its REPLY.
 */
class OpenApiTriggerE2eTest extends AbstractE2eTest {

    static final String SPEC = """
            openapi: 3.0.3
            info: { title: Bookings, version: "1" }
            security: [ { key: [] } ]
            paths:
              /hotels/{hotel}/bookings:
                post:
                  operationId: createBooking
                  parameters:
                    - { name: hotel, in: path, required: true, schema: { type: string } }
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                          required: [guest, nights]
                          properties:
                            guest: { type: string }
                            nights: { type: integer, minimum: 1 }
                  responses:
                    "201":
                      description: Booked
                      content:
                        application/json:
                          schema:
                            type: object
                            required: [locator]
                            properties: { locator: { type: string } }
            components:
              securitySchemes:
                key: { type: apiKey, in: header, name: X-Api-Key }
            """;

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ProcessOperationsService processes;
    @Autowired SyncInvocationService sync;
    @Autowired io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase directoryImport;

    MockMvc mvc() {
        var properties = new OpenApiTriggerProperties();
        properties.setEnabled(true);
        properties.setApiKeys(Map.of("front-desk", "s3cret"));
        var beans = new StaticListableBeanFactory();
        beans.addBean("sync", sync);
        var controller = new OpenApiTriggerController(definitions, processes, beans.getBeanProvider(SyncInvocationService.class),
                beans.getBeanProvider(CallerResolver.class), properties);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    void write(Path dir, String id, String extra, String steps) throws Exception {
        Files.createDirectories(dir.resolve("specs"));
        Files.writeString(dir.resolve("specs/bookings.yaml"), SPEC);
        Files.writeString(dir.resolve(id + ".ec.yaml"), """
                id: %s
                name: Book a room
                version: 1
                %s
                triggers:
                  - id: book
                    openapi: specs/bookings.yaml
                    operationId: createBooking
                    businessKey: "%s-${path.hotel}-${body.guest}"
                    variables:
                      hotel: "${path.hotel}"
                      guest: "${body.guest}"
                      nights: "${body.nights}"
                steps:
                  - id: start
                    type: START
                    name: Start
                %s
                """.formatted(id, extra, id, steps.strip().indent(2)));
        var result = directoryImport.handle(List.of(dir.toString()));
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void theOperationStartsTheProcessWithTheRequestMappedToItsVariables(@TempDir Path dir) throws Exception {
        write(dir, "book-room-api", "", """
                - id: end
                  type: END
                  name: End
                  preconditionStepId: start
                """);
        var api = definitions.findById("book-room-api").orElseThrow().triggers().get(0);
        assertThat(api.openapiSha256()).hasSize(64);
        var mvc = mvc();

        var refused = mvc.perform(post("/workflow/api/openapi/book-room-api/hotels/PMI-1/bookings")
                .header("X-Api-Key", "s3cret").contentType("application/json").content("{\"guest\":\"Ana\",\"nights\":0}")).andReturn();
        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        assertThat(refused.getResponse().getContentAsString()).contains("nights");

        var anonymous = mvc.perform(post("/workflow/api/openapi/book-room-api/hotels/PMI-1/bookings")
                .contentType("application/json").content("{\"guest\":\"Ana\",\"nights\":2}")).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);

        var started = mvc.perform(post("/workflow/api/openapi/book-room-api/hotels/PMI-1/bookings")
                .header("X-Api-Key", "s3cret").contentType("application/json").content("{\"guest\":\"Ana\",\"nights\":2}")).andReturn();
        assertThat(started.getResponse().getStatus()).isEqualTo(202);
        assertThat(started.getResponse().getContentAsString()).contains("processId");

        var process = process("book-room-api-PMI-1-Ana");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("hotel", "PMI-1"), org.assertj.core.groups.Tuple.tuple("nights", "2"));
    }

    @Test
    void aSyncInvocableWorkflowAnswersWithItsReply(@TempDir Path dir) throws Exception {
        write(dir, "book-room-sync", "syncInvocation: { enabled: true }", """
                - id: reply
                  type: REPLY
                  name: Booked
                  preconditionStepId: start
                  replyTemplate: { locator: "L-${guest}" }
                - id: end
                  type: END
                  name: End
                  preconditionStepId: reply
                """);
        var answered = mvc().perform(post("/workflow/api/openapi/book-room-sync/hotels/PMI-1/bookings")
                .header("X-Api-Key", "s3cret").header("Idempotency-Key", "k-1")
                .contentType("application/json").content("{\"guest\":\"Ana\",\"nights\":2}")).andReturn();
        assertThat(answered.getResponse().getStatus()).isEqualTo(201);
        assertThat(answered.getResponse().getContentAsString()).contains("\"locator\":\"L-Ana\"");
    }
}
