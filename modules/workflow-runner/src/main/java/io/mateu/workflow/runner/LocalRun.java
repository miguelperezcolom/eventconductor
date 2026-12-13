package io.mateu.workflow.runner;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.test.Scenario;
import io.mateu.workflow.test.TestProcess;
import io.mateu.workflow.test.WaitingTask;
import io.mateu.workflow.test.WorkflowTestRuntime;

import java.time.Duration;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * One run of one process, to its end: start it, then over and over — answer what waits for an answer, move the
 * clock to what falls due next, deliver the message a step waits for — until it ends, no one can move it on, or the
 * wall-clock limit passes.
 *
 * <p>Everything happens on this thread: the runtime returns from each call once the engine has done all it can at
 * that moment, so there is never anything to wait for but the person at the console.
 */
final class LocalRun {

    static final Set<ProcessStatus> ENDED = EnumSet.of(ProcessStatus.COMPLETED, ProcessStatus.CANCELLED,
            ProcessStatus.ERROR, ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED);
    private static final Set<StepExecutionStatus> WAITING = EnumSet.of(StepExecutionStatus.PENDING,
            StepExecutionStatus.RUNNING, StepExecutionStatus.CREATED);
    /** Answers, messages and clock moves one run may take before it is taken for a loop no one will leave. */
    static final int MAX_ROUNDS = 100_000;

    /** How a run ended. */
    enum Outcome {
        /** The process completed. */
        COMPLETED,
        /** The process ended otherwise: error, compensated, cancelled. */
        ENDED,
        /** It waits for an answer no one in this run will give. */
        NEEDS_INPUT,
        /** The wall-clock limit passed. */
        TIMED_OUT,
        /** The person running it stopped it. */
        ABORTED
    }

    record Result(Outcome outcome, TestProcess process, String detail) {
    }

    private final WorkflowTestRuntime runtime;
    private final Steps steps;
    private final Prompter prompter;
    private final RunObserver observer;
    private final ScenarioRecorder recorder;
    private final Duration timeout;
    /** Asked between rounds: true when the run must stop (a debugger's terminate). */
    private java.util.function.BooleanSupplier stopRequested = () -> false;

    LocalRun(WorkflowTestRuntime runtime, Steps steps, Prompter prompter, RunObserver observer,
             ScenarioRecorder recorder, Duration timeout) {
        this.runtime = runtime;
        this.steps = steps;
        this.prompter = prompter;
        this.observer = observer;
        this.recorder = recorder;
        this.timeout = timeout;
    }

    LocalRun stopWhen(java.util.function.BooleanSupplier stopRequested) {
        this.stopRequested = stopRequested;
        return this;
    }

    /** Starts a process of {@code workflow} and runs it to its end. */
    Result run(String workflow, String businessKey, Map<String, Object> variables) {
        recorder.started(workflow, businessKey, variables);
        return drive(runtime.start(workflow, businessKey, variables));
    }

    /** Starts the scenario's process — its stubs set, its {@code then} actions played — and runs it to its end. */
    Result run(Scenario scenario) {
        recorder.startedFrom(scenario);
        return drive(runtime.startScenario(scenario));
    }

    private Result drive(TestProcess process) {
        var deadline = timeout == null ? Long.MAX_VALUE : System.nanoTime() + timeout.toNanos();
        // The wait the person chose to let time pass on: a deadline expires a millisecond after its moment, so the
        // clock moves on again, without asking, while that same wait is still there and what is due is that close.
        String lettingTimePassOn = null;
        for (var round = 0; round < MAX_ROUNDS; round++) {
            var status = process.status();
            // A failure that starts a saga rollback leaves the process in ERROR while its compensations run: it
            // has ended only once nothing of it is still waiting to be done.
            var rollingBack = status == ProcessStatus.ERROR && !runtime.waitingTasks(process).isEmpty();
            if (ENDED.contains(status) && !rollingBack) {
                recorder.ended(process);
                return new Result(status == ProcessStatus.COMPLETED ? Outcome.COMPLETED : Outcome.ENDED, process,
                        status.name());
            }
            if (stopRequested.getAsBoolean()) {
                return abort(process);
            }
            if (System.nanoTime() > deadline) {
                return new Result(Outcome.TIMED_OUT, process, "the run took longer than " + timeout);
            }
            if (status == ProcessStatus.PAUSED) {
                return new Result(Outcome.NEEDS_INPUT, process, "the process is paused");
            }
            var waiting = runtime.waitingTasks();
            if (!waiting.isEmpty()) {
                var result = answer(process, waiting.getFirst());
                if (result != null) {
                    return result;
                }
                continue;
            }
            var next = runtime.nextDueMoment();
            var messageWait = messageWait(process);
            var stillLettingTimePass = messageWait != null && messageWait.getId().equals(lettingTimePassOn)
                    && next.isPresent() && !next.get().isAfter(runtime.now().plusSeconds(1));
            if (messageWait != null && !stillLettingTimePass) {
                lettingTimePassOn = null;
                var result = deliverMessage(process, messageWait, next.orElse(null));
                if (result == null) {
                    continue;
                }
                if (result != LET_TIME_PASS) {
                    return result;
                }
                lettingTimePassOn = messageWait.getId();
            }
            if (next.isPresent()) {
                var from = runtime.now();
                var to = next.get().isAfter(from) ? next.get() : from;
                if (Duration.between(from, to).toMillis() >= 1000) {
                    // Told before it moves, so the line comes before what falls due then.
                    // (The millisecond after a deadline, when it expires, is not news.)
                    observer.clockMoved(from, to);
                }
                runtime.advanceTimeTo(next.get());
                recorder.clockMoved(Duration.between(from, runtime.now()));
                continue;
            }
            return stuck(process);
        }
        return new Result(Outcome.NEEDS_INPUT, process, "the process did not settle after " + MAX_ROUNDS + " rounds");
    }

    /** Answers one waiting task; a result when the run stops there, null to go on. */
    private Result answer(TestProcess process, WaitingTask task) {
        var label = steps.label(task.processId(), task.workflowDefinitionId(), task.stepId());
        var formId = steps.find(task.processId(), task.workflowDefinitionId(), task.stepId()).map(step -> step.formId()).orElse(null);
        var answer = prompter.answerTask(task, label, formId);
        if (answer == null) {
            return new Result(Outcome.NEEDS_INPUT, process, label + " is waiting for "
                    + (task.isUserTask() ? "a person" : "its worker" + (task.taskId() == null || task.taskId().isBlank()
                            ? "" : " (task '" + task.taskId() + "')"))
                    + " and this run takes no input");
        }
        var owner = runtime.processById(task.processId());
        switch (answer) {
            case Prompter.Complete complete -> {
                if (task.isUserTask()) {
                    runtime.completeUserTask(owner, task.stepId(), complete.values());
                } else {
                    runtime.completeTask(owner, task.stepId(), complete.values());
                }
            }
            case Prompter.Fail fail -> runtime.failTask(owner, task.stepId(), fail.code(), fail.retryable());
            case Prompter.Wait ignored -> throw new IllegalStateException("a task is not answered by waiting");
            case Prompter.Abort ignored -> {
                return abort(process);
            }
        }
        recorder.answered(task, answer);
        return null;
    }

    /** Not a way to end: what {@link #deliverMessage} answers when the clock should move on instead. */
    private static final Result LET_TIME_PASS = new Result(Outcome.NEEDS_INPUT, null, "let time pass");

    private io.mateu.workflow.domain.aggregates.StepExecution messageWait(TestProcess process) {
        return process.stepExecutions().stream()
                .filter(execution -> WAITING.contains(execution.getStatus()))
                .filter(execution -> execution.getAwaitingMessageName() != null)
                .findFirst().orElse(null);
    }

    /**
     * Asks for the message {@code execution} waits for and delivers it: null to go on, {@link #LET_TIME_PASS} when
     * the clock should move to {@code nextDue} instead, or how the run ends.
     */
    private Result deliverMessage(TestProcess process, io.mateu.workflow.domain.aggregates.StepExecution execution,
                                  java.time.LocalDateTime nextDue) {
        var label = steps.label(execution.getProcessId(), execution.getWorkflowDefinitionId(), execution.getStepId());
        var key = execution.getAwaitingCorrelationKey() != null ? execution.getAwaitingCorrelationKey()
                : process.businessKey();
        var answer = prompter.answerMessage(label, execution.getAwaitingMessageName(), key, nextDue);
        if (answer == null) {
            // No one to send it: what falls due meanwhile (a deadline) is how a process gets past it unattended.
            return nextDue != null ? LET_TIME_PASS : new Result(Outcome.NEEDS_INPUT, process, label
                    + " is waiting for message '" + execution.getAwaitingMessageName() + "' and this run takes no input");
        }
        switch (answer) {
            case Prompter.Complete complete -> {
                runtime.sendMessage(execution.getAwaitingMessageName(), key, complete.values());
                recorder.messageSent(execution.getAwaitingMessageName(), key, process.businessKey(), complete.values());
                return null;
            }
            case Prompter.Wait ignored -> {
                return LET_TIME_PASS;
            }
            case Prompter.Abort ignored -> {
                return abort(process);
            }
            case Prompter.Fail ignored -> throw new IllegalStateException("a message is not failed");
        }
    }

    /** Nothing waits for an answer, nothing falls due, no message is awaited: nothing in this run moves it on. */
    private Result stuck(TestProcess process) {
        var where = process.stepExecutions().stream()
                .filter(execution -> WAITING.contains(execution.getStatus()))
                .map(execution -> steps.label(execution.getProcessId(), execution.getWorkflowDefinitionId(), execution.getStepId()))
                .toList();
        return new Result(Outcome.NEEDS_INPUT, process, "the process is waiting"
                + (where.isEmpty() ? "" : " at " + String.join(", ", where))
                + " for something nothing in this run will do (an event, a child process, an operator)");
    }

    private Result abort(TestProcess process) {
        runtime.cancel(process);
        return new Result(Outcome.ABORTED, process, "stopped at the console");
    }
}
