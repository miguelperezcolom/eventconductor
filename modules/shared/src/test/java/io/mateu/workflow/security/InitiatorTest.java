package io.mateu.workflow.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Who a process runs for: captured from the caller, cut down to the allowed claims, never a token. */
class InitiatorTest {

    static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void aCallerBecomesAUserInitiatorKeepingOnlyTheAllowedClaims() {
        var caller = new AuthorizationContext("ana", List.of("orders:write"), List.of("agent"),
                Map.of("tenant", "acme", "email", "ana@example.com", "department", "sales"));

        var initiator = Initiator.of(caller, List.of("tenant", "department", "missing"));

        assertThat(initiator.type()).isEqualTo(Initiator.USER);
        assertThat(initiator.isUser()).isTrue();
        assertThat(initiator.subject()).isEqualTo("ana");
        assertThat(initiator.roles()).containsExactly("agent");
        assertThat(initiator.scopes()).containsExactly("orders:write");
        assertThat(initiator.claims()).containsOnlyKeys("tenant", "department");
    }

    @Test
    void byDefaultNoClaimIsKept() {
        var caller = new AuthorizationContext("ana", List.of(), List.of(), Map.of("email", "ana@example.com"));

        assertThat(Initiator.of(caller, List.of()).claims()).isEmpty();
        assertThat(Initiator.of(caller, null).claims()).isEmpty();
    }

    @Test
    void theEngineIsTheSystemIdentityAndNobodyIsNoInitiator() {
        assertThat(Initiator.of(AuthorizationContext.SYSTEM, List.of())).isSameAs(Initiator.SYSTEM);
        assertThat(Initiator.SYSTEM.isSystem()).isTrue();
        assertThat(Initiator.of(null, List.of())).isNull();
        assertThat(Initiator.of(new AuthorizationContext(null, List.of(), List.of()), List.of())).isNull();
    }

    @Test
    void aVerifiedMachineIdentityIsAService() {
        var webhook = Initiator.service("webhook:github");

        assertThat(webhook.type()).isEqualTo(Initiator.SERVICE);
        assertThat(webhook.isUser()).isFalse();
        assertThat(webhook.isSystem()).isFalse();
    }

    @Test
    void itIsStoredAsJsonAndReadBack() {
        var initiator = new Initiator(Initiator.USER, "ana", List.of("agent"), List.of("s"), Map.of("tenant", "acme"));

        var json = Initiator.toJson(initiator);

        assertThat(json).doesNotContain("token");
        assertThat(Initiator.fromJson(json)).isEqualTo(initiator);
        assertThat(Initiator.toJson(null)).isNull();
        assertThat(Initiator.fromJson(null)).isNull();
        assertThat(Initiator.fromJson("not json")).isNull();
    }

    @Test
    void aTaskCarriesItOnlyWhenThereIsOne() throws Exception {
        var task = new TaskExecutionRequested("t1", "p1", "wf", "s1", "task", List.of(new Variable("a", "1")), 1);

        assertThat(JSON.writeValueAsString(task)).doesNotContain("initiator");

        var stamped = task.withInitiator(new Initiator(Initiator.USER, "ana", List.of(), List.of(), Map.of()));
        var read = JSON.readValue(JSON.writeValueAsString(stamped), TaskExecutionRequested.class);
        assertThat(read.initiator().subject()).isEqualTo("ana");
        assertThat(read.withNamespace("ns").initiator()).isEqualTo(read.initiator());
        // A task from an engine that sends none reads as none.
        var old = JSON.readValue(JSON.writeValueAsString(task), TaskExecutionRequested.class);
        assertThat(old.initiator()).isNull();
    }

    @Test
    void aCallerWithClaimsStillReadsBackAsTheSystemWhenItIsTheSystem() throws Exception {
        var system = JSON.readValue(JSON.writeValueAsString(AuthorizationContext.SYSTEM), AuthorizationContext.class);
        assertThat(AuthorizationContext.isSystem(system)).isTrue();

        var ana = new AuthorizationContext("ana", List.of(), List.of("agent"), Map.of("tenant", "acme"));
        assertThat(JSON.readValue(JSON.writeValueAsString(ana), AuthorizationContext.class)).isEqualTo(ana);
    }

    @Test
    void theResolversDropEveryClaimNotAllowedAtTheDoor() {
        CallerResolver withClaims = () -> new AuthorizationContext("ana", List.of(), List.of(),
                Map.of("tenant", "acme", "email", "ana@example.com"));

        assertThat(new CallerResolvers(List.of(withClaims)).current().claims()).isEmpty();
        assertThat(new CallerResolvers(List.of(withClaims), List.of(" tenant ")).current().claims())
                .containsExactly(Map.entry("tenant", "acme"));
    }
}
