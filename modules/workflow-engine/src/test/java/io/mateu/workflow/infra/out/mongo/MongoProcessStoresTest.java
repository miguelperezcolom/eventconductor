package io.mateu.workflow.infra.out.mongo;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import io.mateu.workflow.application.out.ConcurrentProcessAccessException;
import io.mateu.workflow.application.services.ProcessStatusAnnouncer;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventCommand;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventUseCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The process and step stores, the outbox they write their events to and its relay. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mongo")
class MongoProcessStoresTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 17, 10, 0);

    /** An event of this platform's package, as the outbox only takes those. */
    public record Happened(String what) implements DomainEvent {
    }

    MongoTemplate mongo;
    MongoOutbox outbox;
    MongoProcessRepository processes;
    MongoStepExecutionRepository steps;
    ProcessDomainEventUseCase handler;
    List<String> handled = new ArrayList<>();
    RuntimeException failWith;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void stores() {
        mongo = MongoTestDatabase.fresh();
        handler = mock(ProcessDomainEventUseCase.class);
        doAnswer(invocation -> {
            if (failWith != null) {
                throw failWith;
            }
            var event = ((ProcessDomainEventCommand) invocation.getArgument(0)).event();
            handled.add(event instanceof Happened h ? h.what() : event.getClass().getSimpleName());
            return null;
        }).when(handler).handle(any());
        outbox = new MongoOutbox(mongo);
        outbox.processDomainEventUseCase = handler;
        processes = new MongoProcessRepository(mongo, outbox);
        var announcer = mock(ProcessStatusAnnouncer.class);
        when(announcer.isEnabled()).thenReturn(false);
        processes.processStatusAnnouncer = announcer;
        processes.engineReplyPolicy = mock(ObjectProvider.class);
        processes.replySignal = mock(ObjectProvider.class);
        steps = new MongoStepExecutionRepository(mongo, outbox);
        processes.stepExecutionRepository = mock(ObjectProvider.class);
        when(processes.stepExecutionRepository.getIfAvailable()).thenReturn(steps);
    }

    private static Process process(String id, String businessKey, ProcessStatus status) {
        return Process.builder().id(id).name("n").workflowDefinitionId("wf").businessKey(businessKey).status(status)
                .variables(List.of(new Variable("amount", "12"))).created(T0).build();
    }

    @Test
    void aProcessComesBackWithItsStateAndTheSameInstanceWhileUnchanged() {
        var p = process("p1", "bk-1", ProcessStatus.RUNNING);
        processes.save(p);
        assertThat(processes.findById("p1")).containsSame(p);
        assertThat(processes.findByBusinessKey("bk-1")).containsSame(p);
        assertThat(processes.findAllByBusinessKey("bk-1")).containsExactly(p);
        assertThat(processes.countByStatus(ProcessStatus.RUNNING)).isEqualTo(1);

        // Another node changed it: read afresh.
        mongo.updateFirst(Query.query(Criteria.where("_id").is("p1")),
                new org.springframework.data.mongodb.core.query.Update().set("rev", "elsewhere"), MongoProcessRepository.COLLECTION);
        var fresh = processes.findById("p1").orElseThrow();
        assertThat(fresh).isNotSameAs(p);
        assertThat(fresh.getVariables()).extracting(Variable::name).containsExactly("amount");
        assertThat(fresh.getBusinessKey()).isEqualTo("bk-1");
        assertThat(processes.findAll()).hasSize(1);
    }

    @Test
    void aBusinessKeyHasOneHolderUntilItIsReleased() {
        processes.save(process("p1", "bk", ProcessStatus.RUNNING));
        assertThatThrownBy(() -> processes.save(process("p2", "bk", ProcessStatus.RUNNING)))
                .isInstanceOf(DuplicateKeyException.class);
        processes.releaseBusinessKey("p1");
        processes.save(process("p2", "bk", ProcessStatus.RUNNING));
        assertThat(processes.findByBusinessKey("bk")).map(Process::getId).contains("p2");
        assertThat(processes.findAllByBusinessKey("bk")).hasSize(2);
        processes.deleteAllById(List.of("p1", "p2"));
        assertThat(processes.findAll()).isEmpty();
    }

    @Test
    void stepsAreFoundByProcessDueTimeAndAwaitedMessage() {
        steps.save(StepExecution.builder().id("s1").processId("p1").stepId("a").order(2)
                .status(StepExecutionStatus.PENDING).deadlineAt(T0).build());
        steps.save(StepExecution.builder().id("s2").processId("p1").stepId("b").order(1)
                .status(StepExecutionStatus.AWAITING_RETRY).deadlineAt(T0).build());
        steps.save(StepExecution.builder().id("s3").processId("p2").stepId("c").order(1)
                .status(StepExecutionStatus.PENDING).awaitingMessageName("paid").awaitingCorrelationKey("o-1").build());
        assertThat(steps.findByProcessId("p1")).extracting(StepExecution::getId).containsExactly("s2", "s1");
        assertThat(steps.findByProcessIds(List.of("p1", "p2"))).containsOnlyKeys("p1", "p2");
        assertThat(steps.findPendingOrRunning()).extracting(StepExecution::getId).containsExactlyInAnyOrder("s1", "s3");
        assertThat(steps.findPendingOrRunningByProcessId("p1")).extracting(StepExecution::getId).containsExactly("s1");
        assertThat(steps.findDue(T0)).extracting(StepExecution::getId).containsExactlyInAnyOrder("s1", "s2");
        assertThat(steps.findDue(T0.minusSeconds(1))).isEmpty();
        assertThat(steps.findDueByProcessId("p1", T0)).extracting(StepExecution::getId).containsExactly("s1");
        assertThat(steps.findDueRetriesByProcessId("p1", T0)).extracting(StepExecution::getId).containsExactly("s2");
        assertThat(steps.findWaitingForMessage("paid", "o-1")).extracting(StepExecution::getId).containsExactly("s3");
        assertThat(steps.findWaitingForMessage("paid", null)).isEmpty();
        assertThat(steps.findById("s1")).isPresent();
        steps.deleteAllById(List.of("s1", "s2", "s3"));
        assertThat(steps.findAll()).isEmpty();
    }

    @Test
    void aDeliveredEventLeavesNoRowAndAnUndeliveredOneIsRelayedLater() {
        outbox.raise(List.of(new Happened("first")), null);
        assertThat(handled).containsExactly("first");
        assertThat(outbox.pending()).isZero();

        failWith = new ConcurrentProcessAccessException("p1", null);
        assertThatThrownBy(() -> outbox.raise(List.of(new Happened("second")), null))
                .isInstanceOf(ConcurrentProcessAccessException.class);
        assertThat(outbox.pending()).isEqualTo(1);

        var relay = new MongoOutboxRelay(outbox);
        failWith = null;
        assertThat(relay.runOnce()).isZero(); // its inline delivery still owns it
        mongo.updateMulti(new Query(), new org.springframework.data.mongodb.core.query.Update()
                .set("claimUntil", MongoDocuments.bson(T0)), MongoOutbox.COLLECTION);
        assertThat(relay.runOnce()).isEqualTo(1);
        assertThat(handled).containsExactly("first", "second");
        assertThat(outbox.pending()).isZero();
    }

    /**
     * The same database as {@link #mongo}, through a template that fails, while {@code down}, every write of a
     * step execution, or every insert into the outbox: the database going away between a save and its events.
     */
    private MongoTemplate failing(java.util.concurrent.atomic.AtomicBoolean down, String collection) {
        var unreachable = new org.springframework.dao.DataAccessResourceFailureException("database unreachable");
        return new MongoTemplate(mongo.getMongoDatabaseFactory()) {
            @Override
            public <T> T insert(T objectToSave, String collectionName) {
                if (down.get() && collection.equals(collectionName)) {
                    throw unreachable;
                }
                return super.insert(objectToSave, collectionName);
            }

            @Override
            public <T> T save(T objectToSave, String collectionName) {
                if (down.get() && collection.equals(collectionName)) {
                    throw unreachable;
                }
                return super.save(objectToSave, collectionName);
            }

            @Override
            public <T> T execute(String collectionName,
                                 org.springframework.data.mongodb.core.CollectionCallback<T> callback) {
                if (down.get() && collection.equals(collectionName)) {
                    throw unreachable;
                }
                return super.execute(collectionName, callback);
            }
        };
    }

    @Test
    void aStepStoredWhileItsEventCouldNotBeWrittenStillHasItDelivered() {
        // The 2.53.1 nightly chaos run (embedded-mongo, seed 51281): a retried step's last failure was stored as
        // ERROR, the database became unreachable before its StepExecutionStatusChanged reached the outbox, and the
        // worker's resend found the step already failed and was dropped. Nobody ever handled the failure: its step
        // group never recovered and the process stayed RUNNING.
        var down = new java.util.concurrent.atomic.AtomicBoolean();
        var flaky = failing(down, MongoOutbox.COLLECTION);
        var flakyOutbox = new MongoOutbox(flaky);
        flakyOutbox.processDomainEventUseCase = handler;
        var flakySteps = new MongoStepExecutionRepository(flaky, flakyOutbox);
        var step = StepExecution.builder().id("s1").processId("p1").stepId("confirm").order(1)
                .status(StepExecutionStatus.RUNNING).build();
        flakySteps.save(step);
        handled.clear();

        step.updateStatus(StepExecutionStatus.ERROR, false);
        down.set(true);
        assertThatThrownBy(() -> flakySteps.save(step))
                .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        down.set(false);
        assertThat(handled).isEmpty();
        assertThat(mongo.findById("s1", org.bson.Document.class, MongoStepExecutionRepository.COLLECTION)
                .getString("status")).isEqualTo("ERROR");

        var relay = new MongoOutboxRelay(flakyOutbox);
        assertThat(relay.runOnce()).isZero(); // within the grace an inline save may still be moving it
        flakyOutbox.inlineGraceMs = 0;
        assertThat(relay.runOnce()).isEqualTo(1);
        assertThat(handled).containsExactly("StepExecutionStatusChanged");
        assertThat(relay.runOnce()).isZero();
        assertThat(flakyOutbox.pending()).isZero();
    }

    @Test
    void aLaterSaveKeepsTheEventsAnEarlierOneCouldNotMove() {
        var down = new java.util.concurrent.atomic.AtomicBoolean();
        var flaky = failing(down, MongoOutbox.COLLECTION);
        var flakyOutbox = new MongoOutbox(flaky);
        flakyOutbox.processDomainEventUseCase = handler;
        var flakySteps = new MongoStepExecutionRepository(flaky, flakyOutbox);
        var step = StepExecution.builder().id("s1").processId("p1").stepId("confirm").order(1)
                .status(StepExecutionStatus.RUNNING).build();
        flakySteps.save(step);
        handled.clear();

        step.updateStatus(StepExecutionStatus.ERROR, false);
        down.set(true);
        assertThatThrownBy(() -> flakySteps.save(step));
        down.set(false);
        flakySteps.save(step); // its events went with the failed save: this one raises none, and writes the document over

        flakyOutbox.inlineGraceMs = 0;
        assertThat(new MongoOutboxRelay(flakyOutbox).runOnce()).isEqualTo(1);
        assertThat(handled).containsExactly("StepExecutionStatusChanged");
    }

    @Test
    void aStepWhoseSaveFailedIsReadAsTheDatabaseHasIt() {
        // Served from memory, the unsaved change looked stored: the resent report found the step already failed
        // in this JVM while the database still had it running, and was dropped.
        var down = new java.util.concurrent.atomic.AtomicBoolean();
        var flaky = failing(down, MongoStepExecutionRepository.COLLECTION);
        var flakyOutbox = new MongoOutbox(flaky);
        flakyOutbox.processDomainEventUseCase = handler;
        var flakySteps = new MongoStepExecutionRepository(flaky, flakyOutbox);
        var step = StepExecution.builder().id("s1").processId("p1").stepId("confirm").order(1)
                .status(StepExecutionStatus.RUNNING).build();
        flakySteps.save(step);
        assertThat(flakySteps.findById("s1")).containsSame(step);

        step.updateStatus(StepExecutionStatus.ERROR, false);
        down.set(true);
        assertThatThrownBy(() -> flakySteps.save(step));
        down.set(false);

        assertThat(flakySteps.findById("s1").orElseThrow().getStatus()).isEqualTo(StepExecutionStatus.RUNNING);
    }

    @Test
    void anEventThatCanNeverBeHandledIsParked() {
        failWith = new IllegalArgumentException("never");
        assertThatThrownBy(() -> outbox.raise(List.of(new Happened("bad")), null)).hasMessage("never");
        assertThat(outbox.pending()).isZero();
        assertThat(mongo.count(Query.query(Criteria.where("status").is(MongoOutbox.ERROR)), MongoOutbox.COLLECTION)).isEqualTo(1);
    }

    @Test
    void theRelayParksARowItCannotRead() {
        mongo.insert(new org.bson.Document("_id", "x").append("type", "java.lang.Runtime").append("payload", "{}")
                .append("status", MongoOutbox.PENDING).append("createdAt", MongoDocuments.bson(T0))
                .append("claimUntil", MongoDocuments.bson(T0)), MongoOutbox.COLLECTION);
        assertThat(new MongoOutboxRelay(outbox).runOnce()).isZero();
        assertThat(outbox.pending()).isZero();
    }

    @Test
    void aStalledProcessIsOneWithNothingInFlightThatLastMovedLongAgo() {
        processes.save(process("p1", "bk-1", ProcessStatus.RUNNING));
        steps.save(StepExecution.builder().id("s1").processId("p1").stepId("a").order(1)
                .status(StepExecutionStatus.COMPLETED).finishedAt(T0).build());
        processes.save(process("p2", "bk-2", ProcessStatus.RUNNING));
        steps.save(StepExecution.builder().id("s2").processId("p2").stepId("a").order(1)
                .status(StepExecutionStatus.RUNNING).build());
        assertThat(processes.findStalled(T0.plusMinutes(1), 10)).containsExactly("p1");
        assertThat(processes.findChildIdsByParentStepExecutionIds(List.of("s1"))).isEmpty();
    }

    /** The gauge counts what a worker owes, not what waits for a person, nor what a deadline will rescue. */
    @Test
    void aStalledStepIsOneAWorkerOwesAnAnswerForWithNoDeadline() {
        steps.save(live("action", "ACTION").startedAt(T0).build());
        steps.save(live("recent", "ACTION").startedAt(T0.plusHours(1)).build());
        steps.save(live("human", "USER_TASK").startedAt(T0).build());
        steps.save(live("timed", "ACTION").startedAt(T0).deadlineAt(T0.plusHours(1)).build());
        steps.save(live("container", "ACTION").startedAt(T0).scopeJson("{}").build());
        steps.save(live("done", "ACTION").startedAt(T0).status(StepExecutionStatus.COMPLETED).build());
        assertThat(steps.countStalled(T0.plusMinutes(1))).isEqualTo(1);

        // One stored by a version that did not mark them.
        steps.save(live("old", "RULE").startedAt(T0).build());
        mongo.updateFirst(Query.query(Criteria.where("_id").is("old")), new org.springframework.data.mongodb.core.query.Update()
                .unset(MongoStepExecutionRepository.AWAITS_WORKER).unset("startedAt"), MongoStepExecutionRepository.COLLECTION);
        assertThat(steps.countStalled(T0.plusMinutes(1))).isEqualTo(2);
    }

    private static StepExecution.StepExecutionBuilder live(String id, String type) {
        return StepExecution.builder().id(id).processId("p1").stepId(id).order(1).status(StepExecutionStatus.PENDING)
                .stepJson("{\"id\":\"" + id + "\",\"type\":\"" + type + "\"}");
    }
}
