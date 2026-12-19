package io.mateu.workflow.application.services;

import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.worker.FailureMarkers;

import java.util.List;

/**
 * What becomes of a worker's final answer the engine refuses for what it carries — an output over
 * {@link InputLimits}: the task <b>fails</b>, with the refusal as its reason.
 *
 * <p>Refusing the answer and nothing else left the step where it was, waiting for an answer that can never be
 * accepted: over the HTTP queue the lease expired and the handler ran again, with its side effects, for as long
 * as the process lived; over Kafka the reply was parked and the step waited for its timeout, if it had one. The
 * answer is the same size on every attempt, so the engine — the one place every worker, in any language and
 * over any transport, reports to — ends the task itself. The failure is final ({@link FailureMarkers}): running
 * the handler again would produce the same answer, so the step's {@code retries} are not spent on it. A worker
 * that reported a failure keeps its own word on that.
 *
 * <p>Only an answer that ends the task is turned into a failure. A report while the task runs (RUNNING with
 * variables) is refused as before: the task is still running and will answer.
 */
public final class RefusedWorkerReply {

    /** The code the failure reason starts with, so an operator and an error handler can tell it apart. */
    public static final String CODE = "WORKER_REPLY_REJECTED";

    private RefusedWorkerReply() {
    }

    /** Whether {@code reply} is a worker's final word on its task, as opposed to a report while it runs. */
    public static boolean endsTheTask(TaskStatusChanged reply) {
        return switch (reply.status()) {
            case CREATED, PENDING, RUNNING -> false;
            default -> true;
        };
    }

    /**
     * The events that fail the task of a refused answer: the reason on the step's log, then the failure.
     *
     * @param reply the refused answer; none of its variables are kept
     * @param why   the refusal, as {@link InputLimits} words it
     */
    public static List<DomainEvent> failureOf(TaskStatusChanged reply, String why) {
        var nonRetryable = reply.status() != TaskStatus.ERROR || reply.nonRetryable();
        var reason = reasonOf(why);
        return List.of(
                new TaskLogEmitted(reply.taskExecutionId(), MessageType.Error,
                        nonRetryable ? FailureMarkers.nonRetryable(reason) : reason),
                new TaskStatusChanged(reply.taskExecutionId(), TaskStatus.ERROR, List.of(), reply.processId(),
                        nonRetryable, reply.attempt(), reply.invocationId(), false, reply.stateSequence(),
                        reply.workerId()));
    }

    /** The failure reason for a refusal. */
    public static String reasonOf(String why) {
        return CODE + ": the engine refused the worker's answer (" + why + "); the task is failed instead of being "
                + "delivered again";
    }
}
