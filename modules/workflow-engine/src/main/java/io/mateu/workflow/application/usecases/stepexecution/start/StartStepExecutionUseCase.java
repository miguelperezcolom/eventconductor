package io.mateu.workflow.application.usecases.stepexecution.start;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

@Service
@RequiredArgsConstructor
@Slf4j
public class StartStepExecutionUseCase {

    final StepExecutionRepository stepExecutionRepository;

    final io.mateu.workflow.application.out.WorkflowTracing workflowTracing;
    final io.mateu.workflow.application.services.ProcessTrace processTrace;
    private final DownstreamEventPublisher downstreamEventPublisher;

    /** Per-topic worker rate limits; optional, so hand-built instances (tests) dispatch unlimited. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.ratelimit.DispatchRateLimiter> rateLimiter;

    /** Fails a step whose task can never be delivered; a provider, since in embedded mode it leads back here. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.UpstreamEventPublisher> upstreamEventPublisher;

    public void handle(StartStepExecutionCommand command) {
        // The step execution is read here, before the span, only to learn which process this
        // dispatch belongs to: the span is anchored to that process's trace so it lands in the same
        // picture as the process and its steps, rather than starting a trace of its own that
        // nothing connects to anything. Not an extra read — dispatch() used to do this one.
        var stepExecution = stepExecutionRepository.findById(command.stepExecutionId()).orElseThrow();
        workflowTracing.continuing(
                processTrace.contextFor(stepExecution.getProcessId()),
                "eventconductor.dispatch-step",
                java.util.Map.of("eventconductor.process.id", String.valueOf(stepExecution.getProcessId()),
                        "eventconductor.step.executionId", command.stepExecutionId(),
                        "eventconductor.step.id", String.valueOf(stepExecution.getStepId()),
                        "eventconductor.workflow.id", String.valueOf(stepExecution.getWorkflowDefinitionId())),
                () -> dispatch(command, stepExecution));
    }

    /**
     * Dispatches a task its topic's rate limit held back, now that a permit is its own (the
     * {@code RateLimitedDispatchPass} took it). A step that is no longer PENDING — cancelled, timed out,
     * completed by an operator while it waited — is not dispatched.
     */
    public void dispatchHeldBack(String stepExecutionId) {
        var stepExecution = stepExecutionRepository.findById(stepExecutionId).orElse(null);
        if (stepExecution == null) {
            return;
        }
        workflowTracing.continuing(
                processTrace.contextFor(stepExecution.getProcessId()),
                "eventconductor.dispatch-step",
                java.util.Map.of("eventconductor.process.id", String.valueOf(stepExecution.getProcessId()),
                        "eventconductor.step.executionId", stepExecutionId,
                        "eventconductor.step.id", String.valueOf(stepExecution.getStepId()),
                        "eventconductor.workflow.id", String.valueOf(stepExecution.getWorkflowDefinitionId())),
                () -> dispatch(new StartStepExecutionCommand(stepExecutionId), stepExecution, true));
    }

    private void dispatch(StartStepExecutionCommand command, StepExecution stepExecution) {
        dispatch(command, stepExecution, false);
    }

    private void dispatch(StartStepExecutionCommand command, StepExecution stepExecution, boolean permitTaken) {
        // Idempotency: only dispatch if the step is still waiting (PENDING).
        // A duplicate event arriving after the worker has already responded
        // (status RUNNING / COMPLETED / ERROR / …) is silently ignored.
        if (stepExecution.getStatus() != StepExecutionStatus.PENDING) {
            log.warn("Step execution {} is already in status {}, ignoring duplicate TaskExecutionRequested",
                    command.stepExecutionId(), stepExecution.getStatus());
            return;
        }
        // A rate-limited topic: no permit, no dispatch. The step stays PENDING, its timeout clock not running
        // (it starts below, at dispatch), until the RateLimitedDispatchPass hands it a permit.
        var limiter = rateLimiter == null ? null : rateLimiter.getIfAvailable();
        if (!permitTaken && limiter != null && limiter.limits(stepExecution.topic())) {
            var declared = pojoFromJson(stepExecution.getStepJson(), Step.class);
            if (!limiter.admitOrDefer(stepExecution.id(), stepExecution.getProcessId(), stepExecution.topic(),
                    declared.effectivePriority())) {
                stepExecutionRepository.saveIfUnchanged(stepExecution.deferredByRateLimit());
                return;
            }
        }
        // The step's clock starts here, not where the step was marked started.
        //
        // A step is marked started by the orchestrator and its dispatch is written to the outbox;
        // this runs when that dispatch has been relayed out again, which is the first moment the
        // task is genuinely on its way to a worker. Everything in between — outbox residence, the
        // relay, the broker — is queueing, and charging it to the step's timeout is what turns a
        // backlog into failures: once the dispatch backlog exceeds the timeout, steps expire
        // before any worker has seen them, the retries go with them, and their sagas roll back.
        // Measured under deliberate overload: 12,517 ERROR and 3,035 COMPENSATION_FAILED, none of
        // which was a worker doing anything wrong.
        //
        // Two published contracts already describe it this way and neither was true before:
        // `timeout` is "Maximum execution time" in the definition schema, and
        // `eventconductor.step.duration` is "from dispatch to final status" in the observability
        // reference. Both derive from startedAt, so moving it here makes both of them so.
        //
        // The engine already holds this principle elsewhere: pausing a process shifts startedAt by
        // the pause duration, precisely so that time a step could not be running does not count
        // against it. Queue time is the same thing, and was the case left out.
        //
        // Written without the process lock, so only over what was read: a cancel that came in between stands, and the
        // task is not sent. The dispatch is made again, and finds the step cancelled.
        stepExecution = stepExecution.withStartedAt(EngineClock.now());
        if (stepExecution.getStatus() != StepExecutionStatus.PENDING) {
            return; // changed in memory since it was looked at above, by whoever is about to save it
        }
        stepExecutionRepository.saveIfUnchanged(stepExecution);

        // The built-in task's id, or an ACTION's pinned task contract — the same one start() dispatched.
        var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
        var taskId = io.mateu.workflow.domain.services.BuiltInTasks.taskIdOf(step);
        var task = new TaskExecutionRequested(
                stepExecution.id(),
                stepExecution.getProcessId(),
                stepExecution.getWorkflowDefinitionId(),
                stepExecution.getStepId(),
                taskId,
                stepExecution.getVariables().stream()
                        .map(variable -> new Variable(variable.name(), variable.value()))
                        .toList(),
                stepExecution.getDispatchCount(),
                step.priority(),
                stepExecution.getInvocationId(),
                step.namespace()
        // StepExecution.topic(), not the step's own field: it knows the default topics of the built-in
        // tasks (http-calls, llm-calls), the same ones cancellation is sent to. With step.topic() an
        // HTTP_CALL without a topic went to `downstream`, where no http worker listens.
        );
        try {
            downstreamEventPublisher.publish(task, stepExecution.topic());
        } catch (RuntimeException e) {
            var upstream = upstreamEventPublisher == null ? null : upstreamEventPublisher.getIfAvailable();
            if (upstream == null || !io.mateu.workflow.kafka.PermanentSendFailures.isPermanent(e)) {
                throw e;
            }
            log.error("The task of step execution {} can never be delivered; failing the step", stepExecution.id(), e);
            io.mateu.workflow.application.services.UndeliverableTask.failure(task, e).forEach(upstream::publish);
        }
    }

}
