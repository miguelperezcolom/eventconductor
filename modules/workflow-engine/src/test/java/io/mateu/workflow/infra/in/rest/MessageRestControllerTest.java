package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.services.MessageDispatcher;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.MessageRestController.SendMessageRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class MessageRestControllerTest {

    @Mock MessageDispatcher messageDispatcher;

    MessageApiProperties properties;
    MessageRestController controller;

    /** The endpoint with the layer in between: @Valid only runs when Spring calls the method. */
    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    @BeforeEach
    void setUp() {
        properties = new MessageApiProperties();
        // These tests call without a key: an isolated engine that opted into anonymous access (off by default since 2.27.0).
        properties.setAllowAnonymous(true);
        controller = new MessageRestController(properties, messageDispatcher);
    }

    /**
     * A broker that is gone blocks the synchronous producer and then throws, and the caller used
     * to get a 500 — which tells them their request was wrong when it was not, and gives them no
     * reason to retry.
     */
    @Test
    void aBrokerThatIsDownIsAnswered503() {
        controller.mode = "kafka";
        org.mockito.Mockito.doThrow(new IllegalStateException("Timed out waiting for a node assignment"))
                .when(messageDispatcher).dispatch(org.mockito.ArgumentMatchers.any());

        assertThatThrownBy(() -> controller.sendMessage(null,
                new SendMessageRequest("payment-received", "res-123", null)))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    /**
     * And the other half, which is the one that would hurt. In embedded mode there is no broker:
     * the publisher is the engine, running the step-over inline on this thread. A failure is a bad
     * definition or a database that said no, and calling that "the broker is offline" would be a
     * lie that hides the bug behind a status inviting a retry that will fail the same way.
     */
    @Test
    void inEmbeddedModeAFailureIsNotDressedUpAsAnOutage() {
        controller.mode = "embedded";
        org.mockito.Mockito.doThrow(new IllegalStateException("step has no form id defined"))
                .when(messageDispatcher).dispatch(org.mockito.ArgumentMatchers.any());

        assertThatThrownBy(() -> controller.sendMessage(null,
                new SendMessageRequest("payment-received", "res-123", null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("form id");
    }

    @Test
    void publishesMessageReceivedWithMappedVariables() {
        var response = controller.sendMessage(null, new SendMessageRequest(
                "payment-received", "res-123", Map.of("paymentId", "P-9")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        verify(messageDispatcher).dispatch(new MessageReceived(
                "payment-received", "res-123", List.of(new Variable("paymentId", "P-9"))));
    }

    @Test
    void nullVariablesArePublishedAsEmptyList() {
        controller.sendMessage(null, new SendMessageRequest("payment-received", "res-123", null));

        verify(messageDispatcher).dispatch(new MessageReceived("payment-received", "res-123", List.of()));
    }

    /**
     * What correlation needs is declared on the record and enforced by {@code @Valid}, which runs
     * before the method — so this one is driven through MockMvc: called directly, the controller
     * never sees the validator and the assertion would be vacuous.
     *
     * <p>The status is the easy half. The message is the half worth pinning: Spring's own
     * rendering of a rejected body is "Invalid request content.", which tells a caller their
     * request was wrong and leaves them to guess which field, and this endpoint used to name it.
     */
    @Test
    void aBodyMissingWhatCorrelationNeedsIsRefusedAndSaysWhich() throws Exception {
        var cases = Map.of(
                "{\"messageName\": \" \", \"correlationKey\": \"res-123\"}", "messageName is required",
                "{\"messageName\": \"payment-received\"}", "correlationKey is required");

        for (var entry : cases.entrySet()) {
            mockMvc().perform(post("/workflow/api/messages")
                            .contentType(MediaType.APPLICATION_JSON).content(entry.getKey()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value(entry.getValue()));
        }
        verifyNoInteractions(messageDispatcher);
    }

    /**
     * A request that is both unauthorised and malformed is answered as unauthorised. Validation
     * happens before the method body, so without the handler putting the check back in front, a
     * caller with no key would be told what is wrong with a body the endpoint should never have
     * looked at.
     */
    @Test
    void anInvalidBodyFromACallerWithNoKeyIsStillAnsweredUnauthorised() throws Exception {
        properties.setApiKey("s3cret");

        mockMvc().perform(post("/workflow/api/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messageName\": \" \", \"correlationKey\": \" \"}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(messageDispatcher);
    }

    @Test
    void missingOrWrongApiKeyIsRejectedWhenConfigured() {
        properties.setApiKey("s3cret");

        for (String apiKey : new String[]{null, "wrong"}) {
            assertThatThrownBy(() -> controller.sendMessage(apiKey,
                    new SendMessageRequest("payment-received", "res-123", null)))
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        verifyNoInteractions(messageDispatcher);
    }

    @Test
    void matchingApiKeyIsAccepted() {
        properties.setApiKey("s3cret");

        var response = controller.sendMessage("s3cret",
                new SendMessageRequest("payment-received", "res-123", null));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        verify(messageDispatcher).dispatch(new MessageReceived("payment-received", "res-123", List.of()));
    }

    /** A status decided deeper down is passed on as it is, not rewritten as a broker outage. */
    @Test
    void aStatusDecidedDeeperDownIsPassedOnUnchanged() {
        controller.mode = "kafka";
        org.mockito.Mockito.doThrow(new ResponseStatusException(HttpStatus.CONFLICT, "not now"))
                .when(messageDispatcher).dispatch(org.mockito.ArgumentMatchers.any());

        assertThatThrownBy(() -> controller.sendMessage(null,
                new SendMessageRequest("payment-received", "res-123", null)))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    /** Refused here, naming the field: answered 202 it would be dead-lettered beyond the broker, unseen. */
    @Test
    void anOversizedFieldIsABadRequestThatSaysWhich() throws Exception {
        var huge = "x".repeat(io.mateu.workflow.input.InputLimits.MAX_IDENTIFIER_LENGTH + 1);

        mockMvc().perform(post("/workflow/api/messages").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messageName\": \"paid\", \"correlationKey\": \"" + huge + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(status().reason(org.hamcrest.Matchers.containsString("correlationKey")));
        verifyNoInteractions(messageDispatcher);
    }

    @Test
    void throughTheDispatcherAnAcceptedMessageIs202() throws Exception {
        mockMvc().perform(post("/workflow/api/messages").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messageName\": \"paid\", \"correlationKey\": \"bk-1\", \"variables\": {\"a\": \"1\"}}"))
                .andExpect(status().isAccepted())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("message published"));
        verify(messageDispatcher).dispatch(new MessageReceived("paid", "bk-1", List.of(new Variable("a", "1"))));
    }

    /**
     * Under namespace isolation a message goes as whoever sent it, for correlation to judge which waits it may
     * complete; with isolation off nobody is judged and the record is the one it always was.
     */
    @Test
    void underNamespaceIsolationTheMessageCarriesItsSender() {
        var ana = new io.mateu.workflow.security.AuthorizationContext("ana", List.of(), List.of("namespace:billing"));
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("caller", (io.mateu.workflow.security.CallerResolver) () -> ana);
        controller.callerResolver = beans.getBeanProvider(io.mateu.workflow.security.CallerResolver.class);
        var definitions = beans.getBeanProvider(io.mateu.workflow.application.out.WorkflowDefinitionRepository.class);

        controller.namespaces = new io.mateu.workflow.application.services.NamespaceAccess(false, definitions);
        controller.sendMessage(null, new SendMessageRequest("paid", "res-1", Map.of()));
        verify(messageDispatcher).dispatch(new MessageReceived("paid", "res-1", List.of()));

        controller.namespaces = new io.mateu.workflow.application.services.NamespaceAccess(true, definitions);
        controller.sendMessage(null, new SendMessageRequest("paid", "res-2", Map.of()));
        verify(messageDispatcher).dispatch(new MessageReceived("paid", "res-2", List.of()).withSender(ana));

        controller.callerResolver = null;
        controller.sendMessage(null, new SendMessageRequest("paid", "res-3", Map.of()));
        var sent = org.mockito.ArgumentCaptor.forClass(MessageReceived.class);
        verify(messageDispatcher, org.mockito.Mockito.times(3)).dispatch(sent.capture());
        assertThat(sent.getValue().sender()).as("an api key alone is a sender granted no namespace").isNotNull()
                .satisfies(sender -> assertThat(sender.roles()).isEmpty());
    }
}
