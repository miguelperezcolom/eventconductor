package io.mateu.workflow.dtos.events.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** The commands that pick a process up say who asked, and read what an earlier version wrote. */
class WhoAskedJsonTest {

    private static final AuthorizationContext ANA =
            new AuthorizationContext("ana", List.of("namespace:sales"), List.of("agent"));

    private static final List<Function<AuthorizationContext, DomainEvent>> COMMANDS = List.of(
            caller -> new RetryProcessRequested("p1", caller),
            caller -> new RestartProcessRequested("p1", caller),
            caller -> new RetryStepExecutionRequested("s1", "p1", caller),
            caller -> new CompleteStepManuallyRequested("p1", "s1", List.of(), "by phone", "ana", caller),
            caller -> new RetryFromStepRequested("p1", "pay", "again", "ana", caller));

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void whoAskedTravelsWithTheCommand() throws Exception {
        for (var command : COMMANDS) {
            var event = command.apply(ANA);
            assertThat(mapper.readValue(mapper.writeValueAsString(event), DomainEvent.class)).isEqualTo(event);
        }
    }

    @Test
    void aCommandOfNobodyIsWrittenAndReadAsBefore() throws Exception {
        for (var command : COMMANDS) {
            var event = command.apply(null);
            var json = mapper.writeValueAsString(event);
            assertThat(json).doesNotContain("caller");
            assertThat(mapper.readValue(json, DomainEvent.class)).isEqualTo(event);
        }
    }

    @Test
    void whatIsCarriedLeavesTheClaimsOutAndIsNeverTakenForTheEngine() {
        var withClaims = new AuthorizationContext("ana", List.of("a"), List.of("b"), Map.of("email", "ana@example.com"));
        assertThat(AuthorizationContext.carried(withClaims)).isEqualTo(new AuthorizationContext("ana", List.of("a"), List.of("b")));
        assertThat(AuthorizationContext.carried(AuthorizationContext.SYSTEM)).isSameAs(AuthorizationContext.SYSTEM);
        var system = AuthorizationContext.SYSTEM;
        assertThat(AuthorizationContext.carried(new AuthorizationContext(system.subject(), system.scopes(), system.roles()))).isNull();
        assertThat(AuthorizationContext.carried(null)).isNull();
    }
}
