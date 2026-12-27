package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.application.services.EventFailures;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.CannotCreateTransactionException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Two properties of embedded dispatch, both learned from a process that stopped and said nothing.
 *
 * <p>A worker that blocks used to hold the thread that dispatched it — in JPA persistence the one
 * relay thread draining the outbox, which is the only thread advancing every process in the JVM.
 * One HTTP call to a service that accepted the connection and never answered stopped the engine:
 * processes created afterwards sat with every step in {@code CREATED}, indistinguishable from a
 * workflow whose preconditions were never met.
 *
 * <p>A worker that threw used to leave its step exactly as it was, {@code PENDING}, waiting for a
 * reply that was never coming. An unhandled throw is not a reported failure — but it is a failure,
 * and a step that will never hear back has to be told so.
 */
class EmbeddedDownstreamEventPublisherTest {

    private static final long TIMEOUT_SECONDS = 5;

    private final UpdateStepExecutionUseCase updateStepExecution = mock(UpdateStepExecutionUseCase.class);
    private final List<EmbeddedDownstreamEventPublisher> started = new ArrayList<>();

    @AfterEach
    void stopPublishers() {
        started.forEach(EmbeddedDownstreamEventPublisher::stop);
    }

    private EmbeddedDownstreamEventPublisher inline(EmbeddedTaskExecutor worker) {
        return publisher(worker, 0, 1000);
    }

    private EmbeddedDownstreamEventPublisher pooled(EmbeddedTaskExecutor worker, int threads, int queue) {
        return publisher(worker, threads, queue);
    }

    private EmbeddedDownstreamEventPublisher publisher(EmbeddedTaskExecutor worker, int threads, int queue) {
        var publisher = new EmbeddedDownstreamEventPublisher(worker, updateStepExecution, threads, queue, 2000);
        publisher.start();
        started.add(publisher);
        return publisher;
    }

    private TaskExecutionRequested aTask() {
        return aTask("step-execution-1");
    }

    private TaskExecutionRequested aTask(String stepExecutionId) {
        return new TaskExecutionRequested(stepExecutionId, "process-1", "definition-1", "createReservation",
                "", List.of());
    }

    /** Captures the command the publisher reports, and releases the test when it arrives. */
    private CountDownLatch captureReport(AtomicReference<UpdateStepExecutionCommand> into) {
        var reported = new CountDownLatch(1);
        doAnswer(invocation -> {
            into.set(invocation.getArgument(0));
            reported.countDown();
            return null;
        }).when(updateStepExecution).handle(any());
        return reported;
    }

    @Test
    void inlineIsTheDefaultAndRunsTheWorkerOnTheCallingThread() {
        var ranOn = new AtomicReference<Thread>();
        var publisher = inline(request -> ranOn.set(Thread.currentThread()));

        publisher.publish(aTask(), null);

        assertThat(ranOn.get()).isSameAs(Thread.currentThread());
    }

    @Test
    void aPoolReturnsTheCallingThreadWhileTheWorkerIsStillBlocked() throws Exception {
        var workerStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var publisher = pooled(request -> {
            workerStarted.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, 2, 10);

        try {
            publisher.publish(aTask(), null);

            // The point of the whole change: publish() came back although the worker has not.
            assertThat(workerStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(release.getCount()).isEqualTo(1);
        } finally {
            release.countDown();
        }
    }

    /** The worker did its work and the store was away when it said so: the step ends as the worker said, not in ERROR. */
    @Test
    void anAnswerTheStoreCouldNotTakeIsToldAgainInsteadOfFailingTheStep() throws Exception {
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var told = new CountDownLatch(1);
        doAnswer(invocation -> {
            UpdateStepExecutionCommand command = invocation.getArgument(0);
            assertThat(command.status()).isEqualTo(StepExecutionStatus.COMPLETED);
            if (asked.incrementAndGet() < 3) {
                io.mateu.workflow.application.services.UnstoredAnswer.notStored(command);
                throw new org.springframework.dao.DataAccessResourceFailureException("the database is away");
            }
            told.countDown();
            return null;
        }).when(updateStepExecution).handle(any());
        var ran = new java.util.concurrent.atomic.AtomicInteger();
        var publisher = pooled(request -> {
            ran.incrementAndGet();
            updateStepExecution.handle(new UpdateStepExecutionCommand(request.taskExecutionId(), List.of(), "",
                    StepExecutionStatus.COMPLETED));
        }, 1, 10);

        publisher.publish(aTask(), null);

        assertThat(told.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(ran).as("the work is not done twice").hasValue(1);
    }

    @Test
    void aBlockedWorkerNoLongerStopsTheNextTaskFromBeingDispatched() throws Exception {
        var release = new CountDownLatch(1);
        var secondRan = new CountDownLatch(1);
        var publisher = pooled(request -> {
            if ("step-execution-1".equals(request.taskExecutionId())) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                secondRan.countDown();
            }
        }, 2, 10);

        try {
            publisher.publish(aTask("step-execution-1"), null);
            publisher.publish(aTask("step-execution-2"), null);

            assertThat(secondRan.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void aWorkerThatThrowsFailsItsStepInsteadOfLeavingItPending() {
        var captured = new AtomicReference<UpdateStepExecutionCommand>();
        captureReport(captured);
        var publisher = inline(request -> {
            throw new IllegalStateException("no reservation service");
        });

        publisher.publish(aTask(), null);

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().stepId()).isEqualTo("step-execution-1");
        assertThat(captured.get().status()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(captured.get().log()).contains("IllegalStateException", "no reservation service");
    }

    @Test
    void aWorkerThatThrowsOnAPoolThreadFailsItsStepToo() throws Exception {
        var captured = new AtomicReference<UpdateStepExecutionCommand>();
        var reported = captureReport(captured);
        var publisher = pooled(request -> {
            throw new IllegalStateException("no reservation service");
        }, 1, 10);

        publisher.publish(aTask(), null);

        assertThat(reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(captured.get().status()).isEqualTo(StepExecutionStatus.ERROR);
    }

    /** Its event stays in the outbox and comes again, but the work is done: only the answer is owed. */
    @Test
    void aTaskDeliveredAgainBecauseItsAnswerWasNotStoredDoesNotRunItsWorkerAgain() {
        var away = new java.util.concurrent.atomic.AtomicBoolean(true);
        var stored = new ArrayList<UpdateStepExecutionCommand>();
        doAnswer(invocation -> {
            UpdateStepExecutionCommand command = invocation.getArgument(0);
            if (away.get()) {
                io.mateu.workflow.application.services.UnstoredAnswer.notStored(command);
                throw new org.springframework.dao.DataAccessResourceFailureException("the connection was lost");
            }
            stored.add(command);
            return null;
        }).when(updateStepExecution).handle(any());
        var ran = new java.util.concurrent.atomic.AtomicInteger();
        var publisher = inline(request -> {
            ran.incrementAndGet();
            updateStepExecution.handle(new UpdateStepExecutionCommand(request.taskExecutionId(), List.of(), "",
                    StepExecutionStatus.COMPLETED));
        });

        for (int delivery = 0; delivery < 3; delivery++) {
            assertThatThrownBy(() -> publisher.publish(aTask(), null))
                    .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        }
        away.set(false);
        publisher.publish(aTask(), null);

        assertThat(ran).as("the work is done once").hasValue(1);
        assertThat(stored).singleElement().satisfies(answer ->
                assertThat(answer.status()).isEqualTo(StepExecutionStatus.COMPLETED));

        publisher.publish(aTask(), null);
        assertThat(ran).as("nothing is owed any more: a task sent again is run").hasValue(2);
    }

    @Test
    void anAnswerThatWasNotStoredIsToldAgainAlsoWhenTheWorkerSwallowsTheFailure() throws Exception {
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var told = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (asked.incrementAndGet() < 2) {
                io.mateu.workflow.application.services.UnstoredAnswer.notStored(invocation.getArgument(0));
                throw new org.springframework.dao.DataAccessResourceFailureException("the connection was lost");
            }
            told.countDown();
            return null;
        }).when(updateStepExecution).handle(any());
        var publisher = inline(request -> {
            try {
                updateStepExecution.handle(new UpdateStepExecutionCommand(request.taskExecutionId(), List.of(), "",
                        StepExecutionStatus.COMPLETED));
            } catch (RuntimeException ignored) {
                // a worker of the host's, which logs its failures and goes on
            }
        });

        publisher.publish(aTask(), null);

        assertThat(told.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aRetryableFailureIsRethrownInlineSoTheOutboxRedeliversIt() {
        var publisher = inline(request -> {
            throw new CannotCreateTransactionException("database is down");
        });

        // The environment, not the step: turning this into a failed step would fail work that
        // has not been attempted, and the message deserves another go instead.
        assertThatThrownBy(() -> publisher.publish(aTask(), null))
                .isInstanceOf(CannotCreateTransactionException.class);
        verifyNoInteractions(updateStepExecution);
    }

    /**
     * A worker that answers inline dispatches the next step from inside its own answer. Each used to run
     * on top of the one before, and a flow of a hundred-odd synchronous steps ended in a
     * StackOverflowError with the process left RUNNING.
     */
    @Test
    void aLongChainOfInlineAnswersRunsAtAConstantStackDepth() {
        var publisherRef = new AtomicReference<EmbeddedDownstreamEventPublisher>();
        var depths = new ArrayList<Integer>();
        var publisher = inline(request -> {
            depths.add(Thread.currentThread().getStackTrace().length);
            int n = Integer.parseInt(request.taskExecutionId());
            if (n < 5000) {
                publisherRef.get().publish(aTask(String.valueOf(n + 1)), null);
            }
        });
        publisherRef.set(publisher);

        publisher.publish(aTask("0"), null);

        assertThat(depths).hasSize(5001);
        assertThat(depths.get(5000)).isEqualTo(depths.get(1));
        verifyNoInteractions(updateStepExecution);
    }

    /** What a task dispatches runs before the tasks that were already waiting: a branch, then its sibling. */
    @Test
    void tasksDispatchedFromInsideAWorkerRunInTheOrderTheyDidWhenEachRanWhereItWasDispatched() {
        var publisherRef = new AtomicReference<EmbeddedDownstreamEventPublisher>();
        var ran = new ArrayList<String>();
        var next = java.util.Map.of(
                "start", List.of("a", "b"),
                "a", List.of("a1", "a2"),
                "a1", List.of("a1x"),
                "b", List.of("b1"));
        var publisher = inline(request -> {
            ran.add(request.taskExecutionId());
            next.getOrDefault(request.taskExecutionId(), List.of())
                    .forEach(id -> publisherRef.get().publish(aTask(id), null));
        });
        publisherRef.set(publisher);

        publisher.publish(aTask("start"), null);

        assertThat(ran).containsExactly("start", "a", "a1", "a1x", "a2", "b", "b1");
    }

    @Test
    void theWorkerHasReturnedBeforeTheTaskItDispatchedStarts() {
        var publisherRef = new AtomicReference<EmbeddedDownstreamEventPublisher>();
        var trace = new ArrayList<String>();
        var publisher = inline(request -> {
            trace.add("in " + request.taskExecutionId());
            if (request.taskExecutionId().equals("first")) {
                publisherRef.get().publish(aTask("second"), null);
            }
            trace.add("out " + request.taskExecutionId());
        });
        publisherRef.set(publisher);

        publisher.publish(aTask("first"), null);

        assertThat(trace).containsExactly("in first", "out first", "in second", "out second");
    }

    /** No dispatch is left to hand a failure back to, so even a retryable one becomes the step's. */
    @Test
    void aTaskDispatchedFromInsideAWorkerThatThrowsFailsItsOwnStepAndTheRestStillRun() {
        var publisherRef = new AtomicReference<EmbeddedDownstreamEventPublisher>();
        var failed = new ArrayList<String>();
        doAnswer(invocation -> {
            failed.add(invocation.<UpdateStepExecutionCommand>getArgument(0).stepId());
            return null;
        }).when(updateStepExecution).handle(any());
        var ran = new ArrayList<String>();
        var publisher = inline(request -> {
            ran.add(request.taskExecutionId());
            switch (request.taskExecutionId()) {
                case "first" -> List.of("throws", "retryable", "error", "last")
                        .forEach(id -> publisherRef.get().publish(aTask(id), null));
                case "throws" -> throw new IllegalStateException("no reservation service");
                case "retryable" -> throw new CannotCreateTransactionException("database is down");
                case "error" -> throw new StackOverflowError();
                default -> { }
            }
        });
        publisherRef.set(publisher);

        publisher.publish(aTask("first"), null);

        assertThat(ran).containsExactly("first", "throws", "retryable", "error", "last");
        assertThat(failed).containsExactly("throws", "retryable", "error");
    }

    @Test
    void aRetryableFailureIsStillRethrownAfterTheTasksTheWorkerHadDispatchedHaveRun() {
        var publisherRef = new AtomicReference<EmbeddedDownstreamEventPublisher>();
        var ran = new ArrayList<String>();
        var publisher = inline(request -> {
            ran.add(request.taskExecutionId());
            if (request.taskExecutionId().equals("first")) {
                publisherRef.get().publish(aTask("second"), null);
                throw new CannotCreateTransactionException("database is down");
            }
        });
        publisherRef.set(publisher);

        assertThatThrownBy(() -> publisher.publish(aTask("first"), null))
                .isInstanceOf(CannotCreateTransactionException.class);
        assertThat(ran).containsExactly("first", "second");
        verifyNoInteractions(updateStepExecution);

        // And the thread is left clean: the next dispatch runs where it is made.
        publisher.publish(aTask("third"), null);
        assertThat(ran).containsExactly("first", "second", "third");
    }

    /** An Error while recording a failure must not surface in the worker whose answer dispatched the task. */
    @Test
    void anErrorWhileRecordingAFailureDoesNotEscapeTheDispatch() {
        doThrow(new StackOverflowError()).when(updateStepExecution).handle(any());
        var publisher = inline(request -> {
            throw new IllegalStateException("no reservation service");
        });

        publisher.publish(aTask(), null);
    }

    @Test
    void aFailureTheDatabaseCouldNotTakeIsReportedAgainUntilItDoes() throws Exception {
        var reported = new CountDownLatch(1);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            if (attempts.incrementAndGet() < 3) {
                throw new org.springframework.dao.DataAccessResourceFailureException("the database is away");
            }
            reported.countDown();
            return null;
        }).when(updateStepExecution).handle(any());
        var publisher = pooled(request -> {
            throw new IllegalStateException("the worker broke");
        }, 1, 10);

        publisher.publish(aTask(), null);

        assertThat(reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(attempts).hasValue(3);
    }

    @Test
    void afterAThrowThePoolThreadKeepsTakingWork() throws Exception {
        // Reporting the failure fails too — the database is what broke, after all. The worker
        // thread must survive it, or one bad task takes the pool down with it.
        doThrow(new IllegalStateException("cannot write either")).when(updateStepExecution).handle(any());
        var secondRan = new CountDownLatch(1);
        var publisher = pooled(request -> {
            if ("step-execution-1".equals(request.taskExecutionId())) {
                throw new IllegalStateException("boom");
            }
            secondRan.countDown();
        }, 1, 10);

        publisher.publish(aTask("step-execution-1"), null);
        publisher.publish(aTask("step-execution-2"), null);

        assertThat(secondRan.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aFullPoolRejectsWithAFailureTheOutboxWillOfferAgain() throws Exception {
        var release = new CountDownLatch(1);
        var occupied = new CountDownLatch(1);
        var publisher = pooled(request -> {
            occupied.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, 1, 1);

        try {
            publisher.publish(aTask("occupies-the-thread"), null);
            assertThat(occupied.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            publisher.publish(aTask("fills-the-queue"), null);

            var rejection = org.assertj.core.api.Assertions
                    .catchThrowable(() -> publisher.publish(aTask("no-room-left"), null));

            assertThat(rejection).isInstanceOf(RejectedExecutionException.class);
            // Backpressure, not a defect: parked as Error the task would never run again.
            assertThat(EventFailures.isRetryable(rejection)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void shutdownLetsAnInFlightWorkerFinish() throws Exception {
        var finished = new CountDownLatch(1);
        var publisher = pooled(request -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            finished.countDown();
        }, 1, 10);

        publisher.publish(aTask(), null);
        publisher.stop();

        assertThat(finished.getCount()).isZero();
    }

    @Test
    void anEventThatIsNotATaskIsIgnored() {
        var dispatched = new AtomicReference<TaskExecutionRequested>();
        var publisher = inline(dispatched::set);

        publisher.publish(new TaskCancellationRequested("step-execution-1"), null);

        assertThat(dispatched.get()).isNull();
    }

    /** A provider of exactly these routes, as the context hands them in {@code @Order}. */
    private static org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.inprocess.InProcessTaskRoute> routes(
            io.mateu.workflow.inprocess.InProcessTaskRoute... routes) {
        var factory = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        for (int i = 0; i < routes.length; i++) {
            factory.addBean("route" + i, routes[i]);
        }
        return factory.getBeanProvider(io.mateu.workflow.inprocess.InProcessTaskRoute.class);
    }

    @Test
    void aTaskAnInProcessRouteTakesNeverReachesTheExecutor() {
        var executed = new ArrayList<TaskExecutionRequested>();
        var taken = new ArrayList<Object>();
        var publisher = inline(executed::add);
        publisher.routes(routes((event, topic) -> {
            if (event instanceof TaskExecutionRequested task && "complete-form".equals(task.taskId())) {
                taken.add(event);
                return true;
            }
            return false;
        }));
        var userTask = new TaskExecutionRequested("step-execution-2", "process-1", "definition-1", "approve",
                "complete-form", List.of());

        publisher.publish(userTask, "forms");
        publisher.publish(aTask(), null);

        assertThat(taken).containsExactly(userTask);
        assertThat(executed).extracting(TaskExecutionRequested::taskExecutionId).containsExactly("step-execution-1");
    }

    @Test
    void aRouteCanTakeWhatTheExecutorWouldNeverSeeACancellation() {
        var taken = new ArrayList<Object>();
        var publisher = inline(request -> { });
        publisher.routes(routes((event, topic) -> taken.add(event)));
        var cancellation = new TaskCancellationRequested("step-execution-1", null);

        publisher.publish(cancellation, null);

        assertThat(taken).containsExactly(cancellation);
    }

    private static TaskExecutionRequested aTaskOf(String processId, String stepExecutionId) {
        return new TaskExecutionRequested(stepExecutionId, processId, "definition-1", "createReservation", "", List.of());
    }

    /**
     * No answer is stored when it is given, nor right after, so all of them are told late; {@code telling} is what that takes: where the
     * store delivers its events as it saves, the next worker of the process.
     */
    private EmbeddedDownstreamEventPublisher everyAnswerIsLate(java.util.function.Consumer<String> telling) {
        var tries = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
        doAnswer(invocation -> {
            UpdateStepExecutionCommand command = invocation.getArgument(0);
            if (tries.merge(command.stepId(), 1, Integer::sum) <= 2) {
                io.mateu.workflow.application.services.UnstoredAnswer.notStored(command);
                throw new org.springframework.dao.DataAccessResourceFailureException("the database is away");
            }
            telling.accept(command.stepId());
            return null;
        }).when(updateStepExecution).handle(any());
        return pooled(request -> updateStepExecution.handle(new UpdateStepExecutionCommand(request.taskExecutionId(),
                List.of(), "", StepExecutionStatus.COMPLETED)), 1, 10);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aLateAnswerDoesNotWaitForTheWorkersOfAnotherProcess() {
        var atWork = new CountDownLatch(1);
        var otherTold = new CountDownLatch(1);
        var over = new CountDownLatch(1);
        var publisher = everyAnswerIsLate(step -> {
            if (step.equals("slow")) {
                atWork.countDown();
                await(otherTold);
                over.countDown();
            } else {
                await(atWork);
                otherTold.countDown();
            }
        });

        publisher.publish(aTaskOf("process-1", "slow"), null);
        publisher.publish(aTaskOf("process-2", "quick"), null);

        await(over);
    }

    @Test
    void theLateAnswersOfAProcessAreToldOneAtATimeInOrder() {
        var told = java.util.Collections.synchronizedList(new ArrayList<String>());
        var over = new CountDownLatch(4);
        var publisher = everyAnswerIsLate(step -> {
            told.add(step + " begins");
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            told.add(step + " ends");
            over.countDown();
        });

        for (var step : List.of("s1", "s2", "s3", "s4")) {
            publisher.publish(aTaskOf("process-1", step), null);
        }

        await(over);
        assertThat(told).containsExactly("s1 begins", "s1 ends", "s2 begins", "s2 ends", "s3 begins", "s3 ends", "s4 begins", "s4 ends");
    }
}
