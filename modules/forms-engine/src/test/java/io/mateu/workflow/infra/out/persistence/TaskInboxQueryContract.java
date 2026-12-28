package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.application.services.TaskInboxOrder;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.TaskCaller;
import io.mateu.workflow.domain.TaskPage;
import io.mateu.workflow.domain.TaskQuery;
import io.mateu.workflow.domain.Value;
import io.mateu.workflow.domain.Variable;
import io.mateu.workflow.infra.out.memory.InMemoryFormExecutionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The task inbox in SQL, on a database the forms migrations built and the mappings were validated
 * against — held to {@code TaskVisibility} by asking the JPA repository and the in-memory one (which
 * applies the class itself) the same questions over the same tasks, for every kind of caller, scope,
 * filter and order, and requiring the same answers in the same order.
 */
abstract class TaskInboxQueryContract {

    static final LocalDateTime NOW = TaskInboxOrder.nowUtc().truncatedTo(ChronoUnit.SECONDS);

    static final TaskCaller ANONYMOUS = TaskCaller.anonymous();
    static final TaskCaller ALICE = TaskCaller.of("alice", List.of(), false);
    static final TaskCaller BOB = TaskCaller.of("bob", List.of(), false);
    static final TaskCaller CAROL = TaskCaller.of("carol", List.of("finance"), false);
    static final TaskCaller ERIN = TaskCaller.of("erin", List.of("/finance", "ops"), false);
    static final TaskCaller ADMIN = TaskCaller.of("root", List.of("task-admin"), true);
    static final TaskCaller BILLING_ADMIN = TaskCaller.of("bea", List.of("task-admin"), true)
            .withNamespaces(java.util.Set.of("billing"));
    static final TaskCaller NO_NAMESPACES = TaskCaller.of("nina", List.of(), false).withNamespaces(java.util.Set.of());
    static final List<TaskCaller> CALLERS = List.of(ANONYMOUS, ALICE, BOB, CAROL, ERIN, ADMIN, BILLING_ADMIN, NO_NAMESPACES);

    DataSource dataSource;
    AnnotationConfigApplicationContext context;
    io.mateu.workflow.application.out.FormExecutionRepository db;
    InMemoryFormExecutionRepository memory;

    abstract DataSource newDatabase();

    abstract void dispose(DataSource dataSource);

    @BeforeEach
    void open() {
        db = openStore();
        memory = new InMemoryFormExecutionRepository();

        save(task("t-open").formId("approve").processId("p-1").businessKey("bk-1").priority(50)
                .createdAt(NOW.minusDays(5)).restricted(false).build());
        save(task("t-alice").status(FormExecutionStatus.ASSIGNED).userId("alice").priority(90)
                .dueDate(NOW.minusHours(1)).createdAt(NOW.minusDays(4)).processId("p-2").restricted(true).build());
        save(task("t-bob-held").status(FormExecutionStatus.ASSIGNED).userId("bob").priority(10)
                .createdAt(NOW.minusDays(3)).restricted(false).build());
        save(task("t-cand-user").candidateUsers(List.of("carol")).priority(70).dueDate(NOW.plusDays(2))
                .createdAt(NOW.minusDays(2)).restricted(true).build());
        save(task("t-cand-group").formId("refund").candidateGroups(List.of("finance")).priority(70)
                .dueDate(NOW.plusDays(1)).createdAt(NOW.minusDays(1)).businessKey("bk-2").restricted(true).build());
        save(task("t-group-held").status(FormExecutionStatus.ASSIGNED).userId("dave")
                .candidateGroups(List.of("finance")).priority(60).createdAt(NOW.minusHours(5)).restricted(true).build());
        save(task("t-released").priority(40).createdAt(NOW.minusHours(4)).restricted(true).build());
        save(task("t-done").status(FormExecutionStatus.COMPLETED).userId("alice").priority(30)
                .dueDate(NOW.minusDays(3)).createdAt(NOW.minusHours(3)).restricted(false).build());
        insertLegacyTask();
        memory.save(task("t-legacy").formId("approve").processId("p-9").build());
    }

    /** The store under test, opened on a fresh database: the JPA store by default. */
    io.mateu.workflow.application.out.FormExecutionRepository openStore() {
        dataSource = newDatabase();
        FormsJpaTestContext.migrate(dataSource);
        // Opens only if every mapping matches a migrated column (hbm2ddl=validate).
        context = FormsJpaTestContext.open(dataSource);
        return new FormExecutionDBRepository(context.getBean(FormExecutionEntityRepository.class));
    }

    /** A task from before assignment existed, written as that version wrote it. */
    void insertLegacyTask() {
        // A task from before assignment existed: every new column null.
        // "values" is reserved: quoted the way this database quotes (MariaDB with backticks).
        var jdbc = new JdbcTemplate(dataSource);
        var quote = jdbc.execute((java.sql.Connection c) -> c.getMetaData().getIdentifierQuoteString());
        jdbc.update("""
                insert into form_execution_entity (id, form_id, process_id, step_id, step_execution_id, variables,
                    %svalues%s, status, user_id, user_group)
                values ('t-legacy', 'approve', 'p-9', 's1', 'se-t-legacy', '[]', '[]', 'PENDING', null, null)
                """.formatted(quote, quote));
    }

    @AfterEach
    void close() {
        if (context != null) {
            context.close();
        }
        if (dataSource != null) {
            dispose(dataSource);
        }
    }

    private static FormExecution.FormExecutionBuilder task(String id) {
        return FormExecution.builder().id(id).formId("approve").processId("p-" + id).stepId("s1")
                .stepExecutionId("se-" + id).status(FormExecutionStatus.PENDING)
                .variables(List.of(new Variable("amount", "10"))).values(List.of());
    }

    private void save(FormExecution task) {
        db.save(task);
        memory.save(task);
    }

    private static List<String> ids(TaskPage page) {
        return page.items().stream().map(FormExecution::id).toList();
    }

    private List<String> search(TaskQuery query, TaskCaller caller) {
        var fromDb = ids(db.search(query, caller, null));
        assertThat(fromDb).as("SQL vs TaskVisibility for %s, %s", caller, query)
                .isEqualTo(ids(memory.search(query, caller, null)));
        return fromDb;
    }

    /** A field's label is the question a person reads, stored whole (forms V13); H2 alone would not tell. */
    @Test
    void aLongFieldLabelIsStoredWhole() {
        var label = "Do you accept the conditions described above, in full? ".repeat(40).substring(0, 2000);
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO field_entity (form_id, id, label, required, field_order, output_only) VALUES (?, ?, ?, ?, ?, ?)",
                "long-label-form", "accept", label, false, 0, false);
        assertThat(jdbc.queryForObject("SELECT label FROM field_entity WHERE form_id = ? AND id = ?", String.class,
                "long-label-form", "accept")).isEqualTo(label);
    }

    @Test
    void aCallerSeesTheTasksOfItsNamespacesAndTheOnesWithNoneAndTheFilterNarrowsToOne() {
        save(task("t-billing").priority(20).createdAt(NOW.minusHours(6)).namespace("billing").restricted(false).build());
        save(task("t-hr").priority(20).createdAt(NOW.minusHours(7)).namespace("hr").restricted(false).build());
        assertThat(search(TaskQuery.open(), BILLING_ADMIN)).contains("t-billing").doesNotContain("t-hr").contains("t-open");
        assertThat(search(TaskQuery.open(), NO_NAMESPACES)).doesNotContain("t-billing", "t-hr").contains("t-open");
        assertThat(search(TaskQuery.open(), ADMIN)).contains("t-billing", "t-hr");
        assertThat(search(TaskQuery.open().withNamespace("hr"), ADMIN)).containsExactly("t-hr");
        assertThat(search(TaskQuery.open().withNamespace("hr"), BILLING_ADMIN)).isEmpty();
        assertThat(search(TaskQuery.open().withNamespace("-"), ADMIN)).doesNotContain("t-billing", "t-hr").contains("t-open");
    }

    @Test
    void theSqlAnswersWhatTaskVisibilityAnswersForEveryCallerScopeAndOrder() {
        var queries = new ArrayList<TaskQuery>();
        for (var scope : TaskQuery.Scope.values()) {
            for (var sort : TaskQuery.Sort.values()) {
                queries.add(new TaskQuery(scope, null, null, null, null, null, null, null, sort, 0, 50));
                queries.add(new TaskQuery(scope, List.of(FormExecutionStatus.COMPLETED, FormExecutionStatus.PENDING,
                        FormExecutionStatus.ASSIGNED), null, null, null, null, null, null, sort, 0, 50));
            }
        }
        queries.add(new TaskQuery(null, null, 60, null, null, null, null, null, null, 0, 50));
        queries.add(new TaskQuery(null, null, null, true, null, null, null, null, null, 0, 50));
        queries.add(new TaskQuery(null, null, null, false, null, null, null, null, null, 0, 50));
        queries.add(new TaskQuery(null, null, null, null, NOW.plusDays(1).plusHours(1), null, null, null, null, 0, 50));
        queries.add(new TaskQuery(null, null, null, null, null, "p-1", null, null, null, 0, 50));
        queries.add(new TaskQuery(null, null, null, null, null, null, "bk-2", null, null, 0, 50));
        queries.add(new TaskQuery(null, null, null, null, null, null, null, "refund", null, 0, 50));
        queries.add(new TaskQuery(null, null, null, null, null, null, null, null, null, 1, 2));
        queries.add(TaskQuery.open().withNamespace("billing"));
        queries.add(TaskQuery.open().withNamespace("-"));
        for (var caller : CALLERS) {
            for (var query : queries) {
                search(query, caller);
            }
        }
    }

    @Test
    void aTaskThatNamesNobodyIsAnybodysAndOneThatNamesSomeoneIsTheirs() {
        assertThat(search(TaskQuery.open(), ANONYMOUS)).containsExactlyInAnyOrder("t-open", "t-legacy");
        // Most urgent first, then soonest due, then oldest; a legacy row has the default priority (50)
        // and an unknown creation, which reads as older than any known one.
        assertThat(search(TaskQuery.open(), ALICE)).containsExactly("t-alice", "t-legacy", "t-open");
        assertThat(search(TaskQuery.open(), BOB)).containsExactly("t-legacy", "t-open", "t-bob-held");
        assertThat(search(TaskQuery.open(), CAROL))
                .containsExactly("t-cand-group", "t-cand-user", "t-legacy", "t-open");
        assertThat(search(TaskQuery.open(), ERIN)).containsExactly("t-cand-group", "t-legacy", "t-open");
        assertThat(search(TaskQuery.open(), ADMIN)).containsExactly("t-alice", "t-cand-group", "t-cand-user",
                "t-group-held", "t-legacy", "t-open", "t-released", "t-bob-held");
    }

    @Test
    void theScopesNarrowToMineClaimableAndMyGroups() {
        assertThat(search(TaskQuery.open().withScope(TaskQuery.Scope.MINE), ALICE)).containsExactly("t-alice");
        assertThat(search(TaskQuery.open().withScope(TaskQuery.Scope.MINE), ANONYMOUS)).isEmpty();
        assertThat(search(TaskQuery.open().withScope(TaskQuery.Scope.CANDIDATE), CAROL))
                .containsExactly("t-cand-group", "t-cand-user");
        assertThat(search(TaskQuery.open().withScope(TaskQuery.Scope.GROUPS), CAROL)).containsExactly("t-cand-group");
        assertThat(search(TaskQuery.open().withScope(TaskQuery.Scope.GROUPS), ALICE)).isEmpty();
    }

    @Test
    void overdueAndDueFiltersReadTheDueDateAgainstNow() {
        var overdue = new TaskQuery(null, List.of(FormExecutionStatus.ASSIGNED, FormExecutionStatus.COMPLETED),
                null, true, null, null, null, null, null, 0, 50);
        // A completed task is not overdue, whatever its due date said.
        assertThat(search(overdue, ADMIN)).containsExactly("t-alice");
        var dueSoon = new TaskQuery(null, null, null, null, NOW.plusDays(1).plusHours(1), null, null, null,
                TaskQuery.Sort.DUE, 0, 50);
        assertThat(search(dueSoon, ADMIN)).containsExactly("t-alice", "t-cand-group");
    }

    @Test
    void aPageCountsEverythingItIsAPageOf() {
        var page = db.search(new TaskQuery(null, null, null, null, null, null, null, null, null, 1, 3), ADMIN, null);

        assertThat(page.total()).isEqualTo(8);
        assertThat(page.page()).isEqualTo(1);
        assertThat(ids(page)).containsExactly("t-group-held", "t-legacy", "t-open");
    }

    @Test
    void theFormsTheCallerMayWorkOnNarrowTheInbox() {
        assertThat(ids(db.search(TaskQuery.open(), ADMIN, Set.of("refund")))).containsExactly("t-cand-group");
        assertThat(ids(memory.search(TaskQuery.open(), ADMIN, Set.of("refund")))).containsExactly("t-cand-group");
        assertThat(db.search(TaskQuery.open(), ADMIN, Set.of()).total()).isZero();
    }

    /**
     * A transition decides on the task as it is stored when it writes: told to leave it alone, nothing is
     * written; a task that is not there is left out; and of two writers at once neither loses the other's
     * change — which is what keeps an escalation from reopening a task completed at the same moment.
     */
    @Test
    void anUpdateIsAppliedToTheTaskAsStoredAndTwoAtOnceDoNotOverwriteEachOther() throws Exception {
        for (var store : List.of(db, memory)) {
            assertThat(store.update("missing", task -> task.withPriority(1))).isEmpty();
            assertThat(store.update("t-done", task -> task.isOpen() ? task.withUserId("mallory") : null)).isEmpty();
            assertThat(store.findById("t-done").orElseThrow().userId()).isEqualTo("alice");
            assertThat(store.update("t-open", task -> task.withStatus(FormExecutionStatus.CANCELLED)))
                    .get().extracting(FormExecution::status).isEqualTo(FormExecutionStatus.CANCELLED);
            assertThat(store.findById("t-open").orElseThrow().status()).isEqualTo(FormExecutionStatus.CANCELLED);

            var rounds = 25;
            var writers = java.util.concurrent.Executors.newFixedThreadPool(4);
            try {
                var done = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int writer = 0; writer < 4; writer++) {
                    done.add(writers.submit(() -> {
                        for (int i = 0; i < rounds; i++) {
                            store.update("t-cand-group", task -> task.withEscalationLevel(task.escalations() + 1));
                        }
                    }));
                }
                for (var writer : done) {
                    writer.get(60, java.util.concurrent.TimeUnit.SECONDS);
                }
            } finally {
                writers.shutdownNow();
            }
            var counted = store.findById("t-cand-group").orElseThrow();
            assertThat(counted.escalations()).isEqualTo(4 * rounds);
            assertThat(counted.candidateGroups()).as("the rest of the task is kept").containsExactly("finance");
        }
    }

    @Test
    void aClaimIsAtomicAndAssignsTheTask() {
        assertThat(db.claim("t-cand-group", "carol")).isTrue();
        assertThat(db.claim("t-cand-group", "erin")).isFalse();
        assertThat(db.claim("t-done", "erin")).isFalse();
        var claimed = db.findById("t-cand-group").orElseThrow();
        assertThat(claimed.userId()).isEqualTo("carol");
        assertThat(claimed.status()).isEqualTo(FormExecutionStatus.ASSIGNED);
        // What it offered survives the claim: a release hands it back to the same people.
        assertThat(claimed.candidateGroups()).containsExactly("finance");
        assertThat(memory.claim("t-cand-group", "carol")).isTrue();
        assertThat(memory.claim("t-cand-group", "erin")).isFalse();
        assertThat(memory.claim("t-done", "erin")).isFalse();
        assertThat(memory.claim("missing", "erin")).isFalse();
    }

    /**
     * What a request does with open-in-view, and a page's action inside a transaction: it reads the task, somebody
     * else completes it, and it changes it. The change decides on the completed task, not on the one read before.
     */
    @Test
    void aChangeDecidesOnTheTaskAsItIsStoredAlsoWhenTheRequestReadItBefore() {
        Runnable reassignAfterReading = () -> {
            assertThat(db.findById("t-alice").orElseThrow().isOpen()).isTrue();
            inAnotherThread(() -> db.update("t-alice", task -> task.withStatus(FormExecutionStatus.COMPLETED)
                    .withCandidateUsers(List.of("carol")).withValues(List.of(new Value("decision", "OK")))));
            assertThat(db.update("t-alice", task -> task.isOpen()
                    ? task.withUserId("bob").withStatus(FormExecutionStatus.ASSIGNED) : null)).isEmpty();
        };
        for (var context : List.of("a persistence context", "a transaction")) {
            db.update("t-alice", task -> task.withStatus(FormExecutionStatus.ASSIGNED).withUserId("alice").withValues(List.of()));
            if ("a transaction".equals(context)) {
                inATransaction(reassignAfterReading);
            } else {
                inAPersistenceContext(reassignAfterReading);
            }
            var after = db.findById("t-alice").orElseThrow();
            assertThat(after.status()).as(context).isEqualTo(FormExecutionStatus.COMPLETED);
            assertThat(after.userId()).as(context).isEqualTo("alice");
            assertThat(after.values()).as(context).containsExactly(new Value("decision", "OK"));
        }
    }

    /** What the same transaction wrote before is part of the task it changes. */
    @Test
    void aChangeSeesWhatItsOwnTransactionWrote() {
        inATransaction(() -> {
            db.save(db.findById("t-open").orElseThrow().withPriority(77));
            assertThat(db.update("t-open", task -> task.withEscalationLevel(1)).orElseThrow().priority()).isEqualTo(77);
        });
        assertThat(db.findById("t-open").orElseThrow().priority()).isEqualTo(77);
        assertThat(db.findById("t-open").orElseThrow().escalations()).isEqualTo(1);
        assertThat(db.update("t-nothing", task -> task)).isEmpty();
    }

    /** Two nodes given the same request at once: one stores the task, and the other leaves it as it is. */
    @Test
    void aTaskIsCreatedOnceHoweverManyNodesTry() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 10; round++) {
                var id = "t-new-" + round;
                var gate = new java.util.concurrent.CyclicBarrier(4);
                var created = new ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int node = 0; node < 4; node++) {
                    var who = "node-" + node;
                    created.add(pool.submit(() -> {
                        gate.await(30, java.util.concurrent.TimeUnit.SECONDS);
                        return db.create(task(id).userId(who).candidateGroups(List.of("finance")).build());
                    }));
                }
                int stored = 0;
                for (var one : created) {
                    stored += one.get(60, java.util.concurrent.TimeUnit.SECONDS) ? 1 : 0;
                }
                assertThat(stored).isEqualTo(1);
                assertThat(db.create(task(id).userId("late").build())).isFalse();
                assertThat(db.findById(id).orElseThrow().userId()).startsWith("node-");
                assertThat(db.findByStepExecutionId("se-" + id)).hasSize(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }


    /** The use case over the store under test; {@code sent} gets what the process is told. */
    private io.mateu.workflow.application.usecases.completetask.CompleteTaskUseCase completing(
            java.util.function.Consumer<io.mateu.workflow.dtos.events.integration.TaskStatusChanged> sent) {
        var forms = org.mockito.Mockito.mock(io.mateu.workflow.application.out.FormRepository.class);
        org.mockito.Mockito.when(forms.findById("approve")).thenReturn(java.util.Optional.of(new io.mateu.workflow.domain.Form(
                "approve", "Approve", null, List.of(new io.mateu.workflow.domain.Field("decision", "Decision",
                io.mateu.uidl.data.FieldDataType.string, io.mateu.uidl.data.FieldStereotype.regular, false, null)))));
        var stream = org.mockito.Mockito.mock(org.springframework.cloud.stream.function.StreamBridge.class);
        org.mockito.Mockito.when(stream.send(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> {
                    if (call.getArgument(1) instanceof io.mateu.workflow.dtos.events.integration.TaskStatusChanged reply) {
                        sent.accept(reply);
                    }
                    return true;
                });
        var authorization = org.mockito.Mockito.mock(io.mateu.workflow.application.services.TaskAuthorization.class);
        return new io.mateu.workflow.application.usecases.completetask.CompleteTaskUseCase(db, forms, stream,
                org.mockito.Mockito.mock(io.mateu.workflow.application.out.FormsMetrics.class), authorization,
                org.mockito.Mockito.mock(io.mateu.workflow.application.services.HumanTaskEvents.class),
                new io.mateu.workflow.application.services.TaskInbox(db, forms, authorization));
    }

    private static io.mateu.workflow.application.usecases.completetask.CompleteTaskCommand deciding(String id, String decision) {
        return new io.mateu.workflow.application.usecases.completetask.CompleteTaskCommand(id,
                decision == null ? List.of() : List.of(new Value("decision", decision)));
    }

    private void withKeys(io.mateu.workflow.crypto.VariableEncryption keys) {
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(db, "encryption", new Object[] {keys});
    }

    /**
     * Answers an open task already has — a task admin's correction in an earlier version, an application's draft —
     * are nobody's submission: what its holder submits is what the process gets and what the record keeps. The same
     * with the answers sealed and with a draft from before there was a key.
     */
    @Test
    void whatTheHolderSubmitsReplacesADraft() {
        var keys = new io.mateu.workflow.crypto.VariableEncryption(
                new io.mateu.workflow.crypto.AesGcmVariableCodec("forms", java.util.Map.of("forms", new byte[32])));
        for (var decision : new String[] {"REJECT", null}) {
            for (var encryption : List.of(io.mateu.workflow.crypto.VariableEncryption.DISABLED, keys)) {
                var what = decision + ", sealed: " + encryption.enabled();
                withKeys(io.mateu.workflow.crypto.VariableEncryption.DISABLED);
                db.save(task("t-draft").status(FormExecutionStatus.ASSIGNED).userId("alice")
                        .values(List.of(new Value("decision", "APPROVE"))).build());
                withKeys(encryption);
                var sent = new ArrayList<io.mateu.workflow.dtos.events.integration.TaskStatusChanged>();

                completing(sent::add).handle(deciding("t-draft", decision), ALICE);

                var expected = decision == null ? List.<String>of() : List.of(decision);
                assertThat(sent).as(what).singleElement().satisfies(reply -> assertThat(reply.variables())
                        .extracting(io.mateu.workflow.dtos.Variable::value).isEqualTo(expected));
                var closed = db.findById("t-draft").orElseThrow();
                assertThat(closed.status()).as(what).isEqualTo(FormExecutionStatus.COMPLETED);
                assertThat(closed.values()).as(what).extracting(Value::value).isEqualTo(expected);
                assertThat(closed.submittedAt()).as(what).isNull();
                withKeys(io.mateu.workflow.crypto.VariableEncryption.DISABLED);
                assertThat(db.findById("t-draft").orElseThrow().values()).as(what).allSatisfy(stored ->
                        assertThat(stored.value().startsWith("ec:enc:v1:forms:")).isEqualTo(encryption.enabled()));
            }
        }
    }

    /** A submission whose node stopped before it closed the task has its mark in the store, and is the one that counts. */
    @Test
    void anUnfinishedSubmissionIsKnownByItsMarkAndFinishedWithItsAnswers() {
        db.save(task("t-half").status(FormExecutionStatus.ASSIGNED).userId("alice")
                .values(List.of(new Value("decision", "DRAFT"))).build());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> completing(reply -> {
            throw new StackOverflowError("the node stops here");
        }).handle(deciding("t-half", "APPROVE"), ALICE)).isInstanceOf(StackOverflowError.class);
        var half = db.findById("t-half").orElseThrow();
        assertThat(half.isOpen()).isTrue();
        assertThat(half.submittedAt()).isNotNull();
        assertThat(half.values()).containsExactly(new Value("decision", "APPROVE"));

        var sent = new ArrayList<io.mateu.workflow.dtos.events.integration.TaskStatusChanged>();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> completing(sent::add).handle(deciding("t-half", "REJECT"), ALICE))
                .isInstanceOf(io.mateu.workflow.application.services.TaskActionRefusedException.class);

        assertThat(sent).singleElement().satisfies(reply -> assertThat(reply.variables())
                .extracting(io.mateu.workflow.dtos.Variable::value).containsExactly("APPROVE"));
        var closed = db.findById("t-half").orElseThrow();
        assertThat(closed.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(closed.values()).containsExactly(new Value("decision", "APPROVE"));
        assertThat(closed.submittedAt()).isNull();
    }

    private static void inAnotherThread(Runnable work) {
        try {
            java.util.concurrent.CompletableFuture.runAsync(work).get(60, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** As one request in one transaction; the MongoDB store has none, and runs it as it is. */
    void inATransaction(Runnable work) {
        new org.springframework.transaction.support.TransactionTemplate(
                context.getBean(org.springframework.transaction.PlatformTransactionManager.class)).executeWithoutResult(s -> work.run());
    }

    /** As one request with open-in-view: one persistence context, no transaction around it. */
    void inAPersistenceContext(Runnable work) {
        var factory = context.getBean(jakarta.persistence.EntityManagerFactory.class);
        var entityManager = factory.createEntityManager();
        org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(factory,
                new org.springframework.orm.jpa.EntityManagerHolder(entityManager));
        try {
            work.run();
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(factory);
            entityManager.close();
        }
    }

    @Test
    void everyAssignmentColumnRoundTrips() {
        var task = task("t-full").userId("alice").status(FormExecutionStatus.ASSIGNED)
                .candidateUsers(List.of("bob", "carol")).candidateGroups(List.of("finance"))
                .priority(85).dueDate(NOW.plusDays(3)).followUpDate(NOW.plusDays(1)).businessKey("order-1")
                .createdAt(NOW).escalationLevel(2).escalatedAt(NOW.plusHours(1)).restricted(true)
                .values(List.of(new Value("decision", "OK"))).build();
        db.save(task);

        var stored = db.findById("t-full").orElseThrow();
        assertThat(stored.candidateUsers()).containsExactlyInAnyOrder("bob", "carol");
        assertThat(stored.candidateGroups()).containsExactly("finance");
        assertThat(stored.priority()).isEqualTo(85);
        assertThat(stored.dueDate()).isEqualTo(NOW.plusDays(3));
        assertThat(stored.followUpDate()).isEqualTo(NOW.plusDays(1));
        assertThat(stored.businessKey()).isEqualTo("order-1");
        assertThat(stored.createdAt()).isEqualTo(NOW);
        assertThat(stored.escalationLevel()).isEqualTo(2);
        assertThat(stored.escalatedAt()).isEqualTo(NOW.plusHours(1));
        assertThat(stored.isRestricted()).isTrue();
        assertThat(stored.values()).containsExactly(new Value("decision", "OK"));

        // Reassigned: the candidates are replaced, not added to.
        db.save(stored.withCandidateUsers(List.of()).withCandidateGroups(List.of("managers")));
        var reassigned = db.findById("t-full").orElseThrow();
        assertThat(reassigned.candidateUsers()).isEmpty();
        assertThat(reassigned.candidateGroups()).containsExactly("managers");
    }

    @Test
    void aRowFromBeforeAssignmentReadsAsTheDefaults() {
        var legacy = db.findById("t-legacy").orElseThrow();

        assertThat(legacy.priorityOrDefault()).isEqualTo(50);
        assertThat(legacy.isRestricted()).isFalse();
        assertThat(legacy.escalations()).isZero();
        assertThat(legacy.candidateUsers()).isEmpty();
        assertThat(legacy.createdAt()).isNull();
    }

    @Test
    void anEscalationFindsItsTaskByItsStepExecution() {
        assertThat(db.findByStepExecutionId("se-t-cand-group")).extracting(FormExecution::id)
                .containsExactly("t-cand-group");
        assertThat(memory.findByStepExecutionId("se-t-cand-group")).extracting(FormExecution::id)
                .containsExactly("t-cand-group");
        assertThat(db.findByStepExecutionId("se-nothing")).isEmpty();
    }
}
