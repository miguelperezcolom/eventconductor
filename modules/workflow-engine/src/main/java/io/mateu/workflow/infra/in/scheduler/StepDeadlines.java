package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.application.out.UpstreamEventPublisher;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.dtos.events.integration.RetryDueCheckRequested;
import io.mateu.workflow.dtos.events.integration.TimeoutCheckRequested;
import io.mateu.workflow.dtos.events.integration.TimerCheckRequested;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * Splits the step executions the repository reported as due into the three kinds of attention they
 * need — an expired {@code timeout}, a TIMER whose moment has come, and a step whose retry backoff
 * has elapsed. Shared by both scheduler variants (memory and JPA).
 *
 * <p>Deciding <em>whether</em> a step is due no longer happens here: the deadline is materialised
 * on the step execution when it starts and the repository filters on it, so this only ever sees
 * work that is already due — normally nothing. Classifying still parses the step JSON, but of the
 * due rows alone rather than of every live step on every tick.
 */
class StepDeadlines {

    record Result(Set<String> timedOutProcessIds, Set<String> dueTimerProcessIds,
                  Set<String> dueRetryProcessIds) {
    }

    static Result classify(Collection<StepExecution> due) {
        var timedOut = new LinkedHashSet<String>();
        var dueTimers = new LinkedHashSet<String>();
        var dueRetries = new LinkedHashSet<String>();
        for (var stepExecution : due) {
            // A retry is decided by status, not by step type — cheaper, and unambiguous: the same
            // ACTION step is a timeout when RUNNING and a retry when AWAITING_RETRY.
            if (StepExecutionStatus.AWAITING_RETRY.equals(stepExecution.getStatus())) {
                dueRetries.add(stepExecution.getProcessId());
                continue;
            }
            var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
            if (StepType.TIMER.equals(step.type())) {
                dueTimers.add(stepExecution.getProcessId());
            } else {
                timedOut.add(stepExecution.getProcessId());
            }
        }
        return new Result(timedOut, dueTimers, dueRetries);
    }

    /**
     * Classifies {@code due} and publishes the check each process needs — the body of one deadline
     * scan, shared by both scheduler variants.
     *
     * @param readable whether a process can be opened now; one that cannot is passed over, and is found again by
     *                 the next scan, since its step is still due
     * @param goOn     asked before each check: false once the engine is stopping
     * @return how many checks were published
     */
    static int signal(Collection<StepExecution> due, UpstreamEventPublisher publisher, Predicate<String> readable,
                      BooleanSupplier goOn) {
        var deadlines = classify(due);
        return publish(deadlines.timedOutProcessIds(), TimeoutCheckRequested::new, publisher, readable, goOn)
                + publish(deadlines.dueTimerProcessIds(), TimerCheckRequested::new, publisher, readable, goOn)
                + publish(deadlines.dueRetryProcessIds(), RetryDueCheckRequested::new, publisher, readable, goOn);
    }

    private static int publish(Set<String> processIds, Function<String, DomainEvent> check, UpstreamEventPublisher publisher,
                               Predicate<String> readable, BooleanSupplier goOn) {
        int published = 0;
        for (var processId : processIds) {
            if (!goOn.getAsBoolean()) {
                break;
            }
            if (readable.test(processId)) {
                publisher.publish(check.apply(processId));
                published++;
            }
        }
        return published;
    }

    private StepDeadlines() {
    }
}
