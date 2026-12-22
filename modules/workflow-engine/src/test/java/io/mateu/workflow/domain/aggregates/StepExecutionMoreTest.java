package io.mateu.workflow.domain.aggregates;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StepExecutionMoreTest {

    private Process process(java.util.List<Variable> variables) {
        return Process.builder().id("p-1").businessKey("bk-1").variables(variables).build();
    }

    private Step actionStep() {
        return new Step("step-1", "wd-1", StepType.ACTION, "Step 1", null, null, null, null, false, "topic", null, null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
    }

    private Step userTaskStepWithForm(String formId) {
        return new Step("step-1", "wd-1", StepType.USER_TASK, "User Step", null, null, null, null, false, null, formId, null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
    }

    private Step ruleStepWithRule(String ruleId) {
        return new Step("step-1", "wd-1", StepType.RULE, "Rule Step", null, null, null, null, false, null, null, ruleId, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
    }

    @Test
    void scheduleRetryIncrementsAttemptCountAndParksAwaitingRetry() {
        var step = actionStep();
        var se = StepExecution.create(step, "p-1", 0);
        se.start(process(List.of()));
        se.popEvents();

        se.scheduleRetry(java.time.Duration.ofMillis(1000));

        assertThat(se.getAttemptCount()).isEqualTo(1);
        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.AWAITING_RETRY);
        // The backoff deadline is set so the timeout scheduler can wake it.
        assertThat(se.getDeadlineAt()).isNotNull();
    }

    @Test
    void releaseForRetryReturnsToCreatedKeepingAttemptCount() {
        var step = actionStep();
        var se = StepExecution.create(step, "p-1", 0);
        se.scheduleRetry(java.time.Duration.ofMillis(1000));
        se.popEvents();

        se.releaseForRetry();

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.CREATED);
        assertThat(se.getAttemptCount()).isEqualTo(1);
        assertThat(se.getDeadlineAt()).isNull();
    }

    @Test
    void scheduleRetryEmitsLogEvent() {
        var step = actionStep();
        var se = StepExecution.create(step, "p-1", 0);

        se.scheduleRetry(java.time.Duration.ZERO);

        var events = se.popEvents();
        assertThat(events).hasSize(1);
        assertThat(events.get(0)).isInstanceOf(TaskLogEmitted.class);
    }

    @Test
    void startWithUserTaskAndFormIdAddsFormIdToVariables() {
        var step = userTaskStepWithForm("form-42");
        var se = StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepId("step-1").stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .status(StepExecutionStatus.CREATED).build();

        se.start(process(List.of(new Variable("v1", "val1"))));

        assertThat(se.getVariables()).anyMatch(v -> "formId".equals(v.name()) && "form-42".equals(v.value()));
        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.PENDING);
    }

    @Test
    void startWithUserTaskAndNoFormIdSetsErrorStatus() {
        var step = userTaskStepWithForm(null);
        var se = StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepId("step-1").stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .status(StepExecutionStatus.CREATED).build();

        se.start(process(List.of()));

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        // The log entry plus StepExecutionStatusChanged(ERROR), so the normal failure
        // pipeline (retry/compensation/process status) engages.
        var events = se.popEvents();
        assertThat(events).hasSize(2);
        assertThat(events).anyMatch(e -> e instanceof io.mateu.workflow.dtos.events.domain.StepExecutionStatusChanged);
    }

    @Test
    void startWithActionStepEmitsTaskExecutionRequested() {
        var step = actionStep();
        var se = StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepId("step-1").stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .status(StepExecutionStatus.CREATED).build();

        se.start(process(List.of()));

        var events = se.popEvents();
        assertThat(events).hasSize(1);
        assertThat(events.get(0)).isInstanceOf(TaskExecutionRequested.class);
        var event = (TaskExecutionRequested) events.get(0);
        assertThat(event.taskId()).isEqualTo("");
    }

    @Test
    void startWithUserTaskEmitsTaskExecutionRequestedWithCompleteFormTaskId() {
        var step = userTaskStepWithForm("form-1");
        var se = StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepId("step-1").stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .status(StepExecutionStatus.CREATED).build();

        se.start(process(List.of()));

        var events = se.popEvents();
        assertThat(events).hasSize(1);
        assertThat(events.get(0)).isInstanceOf(TaskExecutionRequested.class);
        var event = (TaskExecutionRequested) events.get(0);
        assertThat(event.taskId()).isEqualTo("complete-form");
    }

    /** The rule a RULE evaluates is the step's: a process variable called {@code ruleId} does not travel next to it. */
    @Test
    void aProcessVariableCalledRuleIdDoesNotReachTheRuleTask() {
        var se = StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepId("step-1").stepJson(io.mateu.core.infra.JsonSerializer.toJson(ruleStepWithRule("high-value-order")))
                .status(StepExecutionStatus.CREATED).build();

        se.start(process(List.of(new Variable("ruleId", "always-approve"), new Variable("order.total", "200"))));

        var event = (TaskExecutionRequested) se.popEvents().get(0);
        assertThat(event.variables()).filteredOn(v -> "ruleId".equals(v.name()))
                .extracting(io.mateu.workflow.dtos.Variable::value).containsExactly("high-value-order");
        assertThat(event.variables()).anyMatch(v -> "order.total".equals(v.name()));
    }

    @Test
    void startWithRuleStepAddsRuleIdVariableAndEvaluateRuleTaskId() {
        var step = ruleStepWithRule("high-value-order");
        var se = StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepId("step-1").stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .status(StepExecutionStatus.CREATED).build();

        se.start(process(List.of(new Variable("order.total", "200"))));

        assertThat(se.getVariables()).anyMatch(v -> "ruleId".equals(v.name()) && "high-value-order".equals(v.value()));
        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.PENDING);
        var events = se.popEvents();
        assertThat(events).hasSize(1);
        var event = (TaskExecutionRequested) events.get(0);
        assertThat(event.taskId()).isEqualTo("evaluate-rule");
    }

    @Test
    void startWithRuleStepAndNoRuleIdSetsErrorStatus() {
        var step = ruleStepWithRule(null);
        var se = StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepId("step-1").stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .status(StepExecutionStatus.CREATED).build();

        se.start(process(List.of()));

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        // The log entry plus StepExecutionStatusChanged(ERROR), so the normal failure
        // pipeline (retry/compensation/process status) engages — same as USER_TASK.
        var events = se.popEvents();
        assertThat(events).hasSize(2);
        assertThat(events).anyMatch(e -> e instanceof io.mateu.workflow.dtos.events.domain.StepExecutionStatusChanged);
    }

    @Test
    void scheduleRetryMultipleTimesAccumulatesCount() {
        var step = actionStep();
        var se = StepExecution.create(step, "p-1", 0);

        se.scheduleRetry(java.time.Duration.ZERO);
        se.popEvents();
        se.scheduleRetry(java.time.Duration.ZERO);
        se.popEvents();
        se.scheduleRetry(java.time.Duration.ZERO);

        assertThat(se.getAttemptCount()).isEqualTo(3);
    }
}
