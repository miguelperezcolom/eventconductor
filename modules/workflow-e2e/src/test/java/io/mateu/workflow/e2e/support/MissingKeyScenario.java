package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.IncidentRepository;
import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.SensitiveVariableMasking;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * A node starts without a key that sealed what is stored. The processes sealed with it wait for it, listed with
 * their values masked; every other one goes on; and with the key back they go on by themselves.
 */
public abstract class MissingKeyScenario {

    private static final Duration SOON = Duration.ofSeconds(30);
    private static final AuthorizationContext ANN = new AuthorizationContext("ann", List.of(), List.of());

    /** The key of before, which a node has only when it is given. */
    protected static final String[] FORMER_KEY = {
            "--workflow.encryption.keys.former=AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM="};
    private static final String[] SEALING_WITH_IT = {FORMER_KEY[0], "--workflow.encryption.active-key=former"};

    private ConfigurableApplicationContext node;

    /** A node on this test's database. */
    protected abstract ConfigurableApplicationContext up(String... properties);

    @AfterEach
    void down() {
        if (node != null) {
            node.close();
        }
    }

    private void restart(String... properties) {
        down();
        node = up(properties);
    }

    private static Variable[] card() {
        return new Variable[] {new Variable("cardNumber", "4111111111111111"), new Variable("amount", "120")};
    }

    private void start(String definition, String key, Variable... variables) {
        node.getBean(ProcessOperationsService.class).start(definition, key, List.of(variables), ANN, null);
    }

    private Optional<Process> listed(String key) {
        return node.getBean(ProcessRepository.class).findAll().stream().filter(p -> key.equals(p.getBusinessKey())).findFirst();
    }

    private void ends(String key) {
        await().atMost(SOON).untilAsserted(() -> assertThat(listed(key).map(Process::getStatus)).contains(ProcessStatus.COMPLETED));
    }

    private boolean pauses(String key) {
        return node.getBean(StepExecutionRepository.class).findByProcessId(listed(key).orElseThrow().id()).stream()
                .anyMatch(step -> "pause".equals(step.getStepId()) && StepExecutionStatus.PENDING.equals(step.getStatus()));
    }

    @Test
    void theDeadlinesOfTheOthersAreMetWhileOneCannotBeOpened() {
        node = up(SEALING_WITH_IT);
        start("sensitive-timer", "former", card());
        await().atMost(SOON).until(() -> pauses("former"));

        restart();
        start("sensitive-timer", "current", card());
        ends("current");

        var waiting = listed("former").orElseThrow();
        assertThat(waiting.getStatus()).isEqualTo(ProcessStatus.RUNNING);
        assertThat(SensitiveVariableMasking.asMap(waiting)).containsEntry("cardNumber", "••••").containsEntry("amount", "120");

        restart(FORMER_KEY);
        ends("former");
    }

    @Test
    void anEventThatCannotBeOpenedWaitsForItsKeyAndLetsTheOthersThrough() throws Exception {
        node = up(SEALING_WITH_IT);
        leaveItsFirstEventPending("former");

        restart();
        start("sensitive-timer", "current", card());
        ends("current");
        Thread.sleep(1_000);
        assertThat(listed("former").map(Process::getStatus)).isPresent().get().isNotEqualTo(ProcessStatus.COMPLETED);
        assertThat(eventsSetAsideAsDefective()).isZero();

        restart(FORMER_KEY);
        ends("former");
    }

    /** Creates the process and stops its node before its events are handled. */
    protected abstract void leaveItsFirstEventPending(String key);

    protected abstract long eventsSetAsideAsDefective();

    protected ConfigurableApplicationContext node() {
        return node;
    }

    protected void started(String key) {
        start("sensitive-timer", key, card());
    }

    @Test
    void aValueThatOnlyLooksEncryptedIsRefusedAtTheDoorAndLeavesNoProcess() {
        node = up();
        assertThatThrownBy(() -> start("sensitive-timer", "forged", new Variable("cardNumber", "ec:enc:v1:nokey:AAAA")))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("cardNumber");
        assertThatThrownBy(() -> start("sequential-3", "forged", new Variable("note", "ec:enc:v1:nokey:AAAA")))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("note");
        assertThat(listed("forged")).isEmpty();
    }

    @Test
    void anAnswerThatOnlyLooksEncryptedIsKeptAsTheTextItIs() {
        node = up();
        node.getBean(TestWorker.class).on("s1", TestWorker.succeed(new Variable("note", "ec:enc:v1:nokey:AAAA")));
        start("sequential-3", "odd-answer");
        ends("odd-answer");
        var id = listed("odd-answer").orElseThrow().id();
        restart();
        assertThat(node.getBean(ProcessRepository.class).findById(id).orElseThrow().getVariables())
                .contains(new Variable("note", "ec:enc:v1:nokey:AAAA"));
    }

    private void message(String name, String key) {
        node.getBean(ProcessUpstreamEventUseCase.class).handle(new ProcessUpstreamEventCommand(
                new MessageReceived(name, key, List.of())));
    }

    private boolean waits(String key, String stepId, StepExecutionStatus... statuses) {
        return listed(key).map(process -> node.getBean(StepExecutionRepository.class).findByProcessId(process.id()).stream()
                .anyMatch(step -> stepId.equals(step.getStepId()) && List.of(statuses).contains(step.getStatus()))).orElse(false);
    }

    /** Both wait for the same order: the message is for the two. */
    @Test
    void aMessageReachesWhoCanBeOpened() {
        node = up(SEALING_WITH_IT);
        start("sensitive-lock", "former", with(card(), "account", "A", "order", "7"));
        await().atMost(SOON).until(() -> waits("former", "go", StepExecutionStatus.PENDING));

        restart();
        start("sensitive-lock", "current", with(card(), "account", "B", "order", "7"));
        await().atMost(SOON).until(() -> waits("current", "go", StepExecutionStatus.PENDING));
        message("sensitive-lock-go", "7");
        ends("current");
        assertThatThrownBy(() -> message("sensitive-lock-go", "7")).as("not taken as delivered").hasMessageContaining("former");

        restart(FORMER_KEY);
        message("sensitive-lock-go", "7");
        ends("former");
    }

    /** The one in the queue cannot be opened when its turn comes; it keeps the lock, and goes on with its key back. */
    @Test
    void aLockGivenToOneThatCannotBeOpenedIsTakenWhenItsKeyIsBack() {
        var quick = new String[] {"--workflow.lock.lease-ms=1000", "--workflow.lock.lease-scan-interval-ms=200"};
        node = up(SEALING_WITH_IT[0], quick[0], quick[1]);
        start("sensitive-lock", "holder", with(card(), "account", "A", "order", "1"));
        await().atMost(SOON).until(() -> waits("holder", "go", StepExecutionStatus.PENDING));
        restart(SEALING_WITH_IT[0], SEALING_WITH_IT[1], quick[0], quick[1]);
        start("sensitive-lock", "former", with(card(), "account", "A", "order", "2"));
        await().atMost(SOON).until(() -> waits("former", "lock", StepExecutionStatus.WAITING_ON_LOCK));

        restart(quick);
        start("sensitive-lock", "last", with(card(), "account", "A", "order", "3"));
        await().atMost(SOON).until(() -> waits("last", "lock", StepExecutionStatus.WAITING_ON_LOCK));
        message("sensitive-lock-go", "1");
        ends("holder");
        assertThat(waits("last", "lock", StepExecutionStatus.WAITING_ON_LOCK)).as("the lock is the former's").isTrue();

        restart(FORMER_KEY[0], quick[0], quick[1]);
        await().atMost(SOON).until(() -> waits("former", "go", StepExecutionStatus.PENDING));
        message("sensitive-lock-go", "2");
        ends("former");
        await().atMost(SOON).until(() -> waits("last", "go", StepExecutionStatus.PENDING));
        message("sensitive-lock-go", "3");
        ends("last");
    }

    /** The same with the lock of the whole process, whose queue is before its first step. */
    @Test
    void aProcessLockGivenToOneThatCannotBeOpenedIsTakenWhenItsKeyIsBack() {
        var quick = new String[] {"--workflow.lock.lease-ms=1000", "--workflow.lock.lease-scan-interval-ms=200"};
        node = up(SEALING_WITH_IT[0], quick[0], quick[1]);
        start("sensitive-process-lock", "holder", with(card(), "account", "A", "order", "1"));
        await().atMost(SOON).until(() -> waits("holder", "go", StepExecutionStatus.PENDING));
        restart(SEALING_WITH_IT[0], SEALING_WITH_IT[1], quick[0], quick[1]);
        start("sensitive-process-lock", "former", with(card(), "account", "A", "order", "2"));
        await().atMost(SOON).until(() -> queued("former"));

        restart(quick);
        start("sensitive-process-lock", "last", with(card(), "account", "A", "order", "3"));
        await().atMost(SOON).until(() -> queued("last"));
        message("sensitive-process-lock-go", "1");
        ends("holder");
        await().during(Duration.ofSeconds(2)).atMost(SOON).until(() -> waits("last", "go", StepExecutionStatus.CREATED));

        restart(FORMER_KEY[0], quick[0], quick[1]);
        await().atMost(SOON).until(() -> waits("former", "go", StepExecutionStatus.PENDING));
        message("sensitive-process-lock-go", "2");
        ends("former");
        await().atMost(SOON).until(() -> waits("last", "go", StepExecutionStatus.PENDING));
        message("sensitive-process-lock-go", "3");
        ends("last");
    }

    /** Asking again for a lock one already queues for changes nothing. */
    private boolean queued(String key) {
        return listed(key).map(process -> node.getBean(LockService.class).acquire("charge", "A", process.id(), null)
                == LockService.Outcome.ENQUEUED).orElse(false);
    }

    /** The failed steps of everybody are listed, the ones of a process that cannot be opened included. */
    @Test
    void theIncidentsOfAllAreListed() {
        node = up(SEALING_WITH_IT);
        failing("former");
        restart();
        failing("current");
        assertThat(node.getBean(IncidentRepository.class).findFailedSteps("sensitive-timer", 10)).hasSize(2);

        restart(FORMER_KEY);
        node.getBean(ProcessOperationsService.class).retry(listed("former").orElseThrow().id(), ANN);
        ends("former");
    }

    private void failing(String key) {
        node.getBean(TestWorker.class).on("charge-later", TestWorker.fail());
        started(key);
        await().atMost(SOON).untilAsserted(() -> assertThat(listed(key).map(Process::getStatus)).contains(ProcessStatus.ERROR));
    }

    private static Variable[] with(Variable[] card, String... more) {
        var all = new java.util.ArrayList<>(List.of(card));
        for (int i = 0; i < more.length; i += 2) {
            all.add(new Variable(more[i], more[i + 1]));
        }
        return all.toArray(Variable[]::new);
    }
}
