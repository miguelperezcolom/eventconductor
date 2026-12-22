package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.services.BackoffPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code retryPolicy} on a step and on a group: precedence, the waits, the rules. */
class RetryPolicyTest {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private static Step step(String json) throws Exception {
        return JSON.readValue(json, Step.class);
    }

    @Test
    void theStepsPolicyThenItsRetriesThenItsGroupsPolicy() throws Exception {
        var group = new StepGroup("g", "G", null, 0, null, null, new RetryPolicy(5, "PT10S", 3.0, "PT5M"));

        var own = step("""
                {"id": "s", "type": "ACTION", "name": "S", "retries": 1,
                 "retryPolicy": {"retries": 2, "backoff": "PT1S"}}""").withGroupSpec(group);
        assertThat(own.effectiveRetryPolicy()).isEqualTo(new RetryPolicy(2, "PT1S", 3.0, "PT5M"));

        var countOnly = step("""
                {"id": "s", "type": "ACTION", "name": "S", "retries": 1}""").withGroupSpec(group);
        assertThat(countOnly.effectiveRetryPolicy()).isEqualTo(new RetryPolicy(1, "PT10S", 3.0, "PT5M"));

        var nothing = step("""
                {"id": "s", "type": "ACTION", "name": "S"}""").withGroupSpec(group);
        assertThat(nothing.maxRetries()).isEqualTo(5);

        var alone = step("""
                {"id": "s", "type": "ACTION", "name": "S", "retries": 3}""");
        assertThat(alone.effectiveRetryPolicy()).isEqualTo(new RetryPolicy(3, null, null, null));
        assertThat(step("""
                {"id": "s", "type": "ACTION", "name": "S"}""").maxRetries()).isZero();
    }

    @Test
    void anAgentIsNeverRetriedWhateverItsGroupSays() throws Exception {
        var agent = step("""
                {"id": "a", "type": "AGENT", "name": "A"}""")
                .withGroupSpec(new StepGroup("g", "G", null, 0, null, null, new RetryPolicy(5, null, null, null)));
        assertThat(agent.maxRetries()).isZero();
    }

    @Test
    void thePolicyShapesTheWaitAndTheEngineFillsTheRest() {
        var engine = new BackoffPolicy(1000, 2.0, 60_000, 0.0);

        assertThat(engine.nextDelay(3, new RetryPolicy(3, null, null, null))).isEqualTo(Duration.ofSeconds(4));
        var fixed = new RetryPolicy(3, "PT5S", 1.0, null);
        assertThat(engine.nextDelay(1, fixed)).isEqualTo(Duration.ofSeconds(5));
        assertThat(engine.nextDelay(4, fixed)).isEqualTo(Duration.ofSeconds(5));
        var capped = new RetryPolicy(10, "PT10S", 3.0, "PT1M");
        assertThat(engine.nextDelay(2, capped)).isEqualTo(Duration.ofSeconds(30));
        assertThat(engine.nextDelay(3, capped)).isEqualTo(Duration.ofMinutes(1));
        // A max above the engine's 60 s is the policy's to set.
        assertThat(engine.nextDelay(5, new RetryPolicy(9, "PT1M", 2.0, "PT30M"))).isEqualTo(Duration.ofMinutes(16));
    }

    @Test
    void theRules() throws Exception {
        assertThat(new RetryPolicy(2, "PT1S", 2.0, "PT1M").violations("Step 's'")).isEmpty();
        assertThat(new RetryPolicy(-1, "1s", 0.5, "PT0S").violations("Step 's'")).containsExactly(
                "Step 's': retryPolicy.retries must be between 0 and 1000",
                "Step 's': retryPolicy.backoff '1s' is not a positive ISO-8601 duration (PT5S)",
                "Step 's': retryPolicy.max 'PT0S' is not a positive ISO-8601 duration (PT10M)",
                "Step 's': retryPolicy.multiplier must be 1 or more");
        assertThat(new RetryPolicy(1, "PT1M", null, "PT10S").violations("x"))
                .containsExactly("x: retryPolicy.max is shorter than its backoff");

        var definition = JSON.readValue("""
                {"id": "d", "name": "D", "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "s", "type": "ACTION", "name": "S", "preconditionStepId": "start",
                   "retryPolicy": {"backoff": "soon"}},
                  {"id": "end", "type": "END", "name": "End", "preconditionStepId": "s"}]}""", WorkflowDefinition.class);
        assertThatThrownBy(definition::checkInvariants).hasMessageContaining("retryPolicy.backoff 'soon'");

        var group = JSON.readValue("""
                {"id": "d", "name": "D", "groups": [{"id": "g", "retryPolicy": {"multiplier": 0.5}}], "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "s", "type": "ACTION", "name": "S", "preconditionStepId": "start", "group": "g"},
                  {"id": "end", "type": "END", "name": "End", "preconditionStepId": "s"}]}""", WorkflowDefinition.class);
        assertThatThrownBy(group::checkInvariants).hasMessageContaining("Group 'g': retryPolicy.multiplier");
        assertThat(List.of(new RetryPolicy(null, null, null, null).shapesTheWait())).containsExactly(false);
    }
}
