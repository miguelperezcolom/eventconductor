package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.services.CommandDispatcher;
import io.mateu.workflow.application.services.ProcessOperationsService.ProcessStateConflictException;
import io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.dtos.events.integration.CompleteStepManuallyRequested;
import io.mateu.workflow.dtos.events.integration.RestartProcessRequested;
import io.mateu.workflow.dtos.events.integration.RetryFromStepRequested;
import io.mateu.workflow.dtos.events.integration.RetryProcessRequested;
import io.mateu.workflow.dtos.events.integration.RetryStepExecutionRequested;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Picking up a child process gets its parents going: that takes permission to operate each of them, whichever
 * operation and whichever door it is asked by. To be run with {@link #SWITCHES}.
 */
public interface WhoMayPickUpAChild extends OnEveryStore {

    String[] SWITCHES = {"workflow.security.namespaces.enabled=true", "workflow.security.flow-authorization.enabled=true"};

    AuthorizationContext SALES = new AuthorizationContext("eve", List.of(), List.of("namespace:sales"));
    /** In the namespace of the parent, and without the role its definition asks for. */
    AuthorizationContext CLERK = new AuthorizationContext("carl", List.of(), List.of("namespace:sales", "namespace:billing"));
    AuthorizationContext BOTH = new AuthorizationContext("dora", List.of(), List.of("namespace:sales", "namespace:billing", "billing-admins"));

    /** {@code key}: trip (billing) → office (sales) → hotel (sales), which failed; with two levels, trip → hotel. */
    private void aFailedChild(String key, boolean threeLevels, String forEach) {
        deploy("""
                id: sales-hotel
                name: books a hotel
                version: 1
                namespace: sales
                steps:
                  - {id: start, type: START, name: s}
                  - {id: book, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: book}
                """);
        deploy("""
                id: sales-office
                name: has a hotel booked
                version: 1
                namespace: sales
                steps:
                  - {id: start, type: START, name: s}
                  - {id: child, type: PROCESS, name: h, childWorkflowDefinitionId: sales-hotel, retries: 0, preconditionStepId: start}
                  - {id: sell, type: ACTION, name: c, topic: w, retries: 0, preconditionStepId: child}
                  - {id: end, type: END, name: e, preconditionStepId: sell}
                """);
        deploy("""
                id: billed-trip
                name: has a trip booked, and charges it
                version: 1
                namespace: billing
                requiredRoles: [billing-admins]
                steps:
                  - {id: start, type: START, name: s}
                  - {id: child, type: PROCESS, name: h, childWorkflowDefinitionId: %s, retries: 0, %s preconditionStepId: start}
                  - {id: charge, type: ACTION, name: c, topic: w, retries: 0, preconditionStepId: child}
                  - {id: end, type: END, name: e, preconditionStepId: charge}
                """.formatted(threeLevels ? "sales-office" : "sales-hotel", forEach));
        worker().on("book", TestWorker.failThenSucceed(1));
        operations().start("billed-trip", key, List.of(), BOTH, null);
        awaitIs(key, forEach.isEmpty() ? ProcessStatus.ERROR : ProcessStatus.COMPLETED);
    }

    private List<StepExecution> stepsOf(Process process) {
        return node().getBean(StepExecutionRepository.class).findByProcessId(process.getId());
    }

    private Process childOf(Process parent) {
        return stepsOf(parent).stream().flatMap(step -> ChildProcesses.of(node().getBean(ProcessRepository.class), step.getId()).stream())
                .filter(child -> child.getStatus() != ProcessStatus.COMPLETED).findFirst().orElseThrow();
    }

    private String bookStepOf(Process hotel) {
        return stepsOf(hotel).stream().filter(step -> step.getStepId().equals("book")).findFirst().orElseThrow().getId();
    }

    private Process again(Process process) {
        return node().getBean(ProcessRepository.class).findById(process.getId()).orElseThrow();
    }

    private Map<String, Consumer<AuthorizationContext>> everyWayToPickUp(Process hotel) {
        var id = hotel.getId();
        var step = bookStepOf(hotel);
        var ways = new LinkedHashMap<String, Consumer<AuthorizationContext>>();
        ways.put("retry", caller -> operations().retry(id, caller));
        ways.put("restart", caller -> operations().restart(id, caller));
        ways.put("retry a step", caller -> operations().retryStep(id, step, caller));
        ways.put("complete a step", caller -> operations().completeStep(id, step, List.of(), "by phone", caller));
        ways.put("retry from a step", caller -> operations().retryFromStep(id, "book", "again", caller));
        return ways;
    }

    private void nothingMoved(String what, Process... processes) {
        for (var process : processes) {
            var now = again(process);
            assertThat(now.getStatus()).as(what + ": " + now.getWorkflowDefinitionId()).isEqualTo(ProcessStatus.ERROR);
            assertThat(logOf(process)).as(what).noneMatch(line -> line.contains("go-on-with-child"));
        }
        assertThat(worker().received()).as(what).filteredOn(task -> !task.stepId().equals("book")).isEmpty();
        assertThat(worker().received()).as(what).filteredOn(task -> task.stepId().equals("book")).hasSize(1);
    }

    private List<String> logOf(Process process) {
        return node().getBean(LogMessageRepository.class).findByProcessId(process.getId()).stream()
                .map(line -> line.getWorkerId() + " " + line.getMessage()).toList();
    }

    @Test
    default void whoMayNotOperateTheParentDoesNotGetItGoing() {
        aFailedChild("P", false, "");
        var hotel = childOf(processOf("P"));
        everyWayToPickUp(hotel).forEach((what, ask) -> {
            for (var caller : List.of(SALES, CLERK)) {
                if (what.equals("restart") || caller == SALES || what.equals("retry")) {
                    assertThatThrownBy(() -> ask.accept(caller)).as(what).isInstanceOf(ProcessStateConflictException.class)
                            .hasMessageContaining("you may not operate every process that would go on with it")
                            .message().doesNotContain(processOf("P").getId(), "billed-trip", "billing", "step child", "ERROR and");
                }
            }
        });
        pause(500);
        nothingMoved("by the doors", processOf("P"), hotel);
    }

    /** The console asks the engine directly, and a request made straight to the topic says nothing of who asks. */
    @Test
    default void aRequestThatReachesTheEngineIsJudgedThere() {
        aFailedChild("Q", false, "");
        var hotel = childOf(processOf("Q"));
        var id = hotel.getId();
        var step = bookStepOf(hotel);
        for (var caller : new AuthorizationContext[]{SALES, CLERK, null}) {
            for (DomainEvent request : List.of(new RetryProcessRequested(id, caller), new RestartProcessRequested(id, caller),
                    new RetryStepExecutionRequested(step, id, caller),
                    new CompleteStepManuallyRequested(id, step, List.of(), "by phone", "dora", caller),
                    new RetryFromStepRequested(id, "book", "again", "dora", caller))) {
                node().getBean(CommandDispatcher.class).dispatch(request);
            }
        }
        pause(1500);
        nothingMoved("by the engine", processOf("Q"), hotel);
        assertThat(logOf(hotel)).filteredOn(line -> line.contains("NOT carried out")).hasSize(15)
                .noneMatch(line -> line.contains(processOf("Q").getId()) || line.contains("billing"));
    }

    /** Who may operate both is told what became of the parent; the log of the child is read by others too. */
    @Test
    default void theLogOfTheChildSaysNothingOfAParentNotEverybodyMayRead() {
        aFailedChild("W", false, "");
        var trip = processOf("W");
        var hotel = childOf(trip);
        operations().cancel(trip.getId(), BOTH);
        awaitIs("W", ProcessStatus.CANCELLED);
        assertThatThrownBy(() -> operations().refusePickUpNotApplied(hotel.getId(), null, "retry", BOTH)).hasMessageContaining(trip.getId());
        node().getBean(CommandDispatcher.class).dispatch(new RetryFromStepRequested(hotel.getId(), "book", "again", "dora", BOTH));
        await().atMost(SOON).untilAsserted(() -> assertThat(logOf(hotel)).filteredOn(line -> line.contains("NOT carried out")).hasSize(2)
                .allMatch(line -> line.startsWith("operator:dora ") && !line.contains(trip.getId()) && !line.contains("CANCELLED")));
    }

    /** The command says who asks where there is a parent to judge them by, and nowhere else. */
    @Test
    default void onlyTheCommandForAChildSaysWhoAsks() {
        aFailedChild("X", false, "");
        assertThat(operations().asking(childOf(processOf("X")).getId(), SALES)).isEqualTo(SALES);
        assertThat(operations().asking(processOf("X").getId(), BOTH)).isNull();
        assertThat(operations().asking("of-another-shard", BOTH)).isEqualTo(BOTH);
    }

    @Test
    default void whoMayOperateBothGetsTheParentGoingAndItsLogSaysWhoItWas() {
        aFailedChild("R", false, "");
        operations().retry(childOf(processOf("R")).getId(), BOTH);
        awaitIs("R", ProcessStatus.COMPLETED);
        assertThat(logOf(processOf("R"))).filteredOn(line -> line.contains("go-on-with-child")).singleElement().asString()
                .startsWith("operator:dora ");
    }

    /** The one in between may be operated, and the one above may not: none of the three moves, and nothing is said of it. */
    @Test
    default void everyParentAboveIsJudged() {
        aFailedChild("S", true, "");
        var trip = processOf("S");
        var office = childOf(trip);
        var hotel = childOf(office);
        assertThatThrownBy(() -> operations().retry(hotel.getId(), SALES)).isInstanceOf(ProcessStateConflictException.class)
                .message().doesNotContain(trip.getId(), "billed-trip", "billing");
        node().getBean(CommandDispatcher.class).dispatch(new RetryProcessRequested(hotel.getId(), SALES));
        pause(1000);
        nothingMoved("three levels", trip, office, hotel);

        operations().retry(hotel.getId(), BOTH);
        awaitIs("S", ProcessStatus.COMPLETED);
        for (var parent : List.of(trip, office)) {
            assertThat(logOf(parent)).filteredOn(line -> line.contains("go-on-with-child")).singleElement().asString()
                    .startsWith("operator:dora ");
        }
    }

    /** What the parent went on without is the child's alone: its own operators deal with it. */
    @Test
    default void theChildOfAnItemTheParentWentOnWithoutIsPickedUpByItsOwnOperators() {
        aFailedChild("T", false, "forEach: { items: \"['A', 'B']\", as: item, onIterationFailure: continue },");
        var hotel = childOf(processOf("T"));
        operations().retry(hotel.getId(), SALES);
        await().atMost(SOON).until(() -> again(hotel).getStatus() == ProcessStatus.COMPLETED);
        assertThat(worker().received()).filteredOn(task -> task.stepId().equals("charge")).hasSize(1);
    }

    /** A user who happens to be called what the engine calls itself is a user. */
    @Test
    default void aUserCalledSystemIsNotTheEngine() {
        aFailedChild("U", false, "");
        var hotel = childOf(processOf("U"));
        var lookalike = new AuthorizationContext("system", List.of(), List.of());
        node().getBean(CommandDispatcher.class).dispatch(new RetryProcessRequested(hotel.getId(), AuthorizationContext.carried(lookalike)));
        pause(1000);
        nothingMoved("called system", processOf("U"), hotel);
    }

    /** A batch, and the retry of an incident, ask for each process as whoever created them. */
    @Test
    default void aBatchIsJudgedAsWhoCreatedIt() {
        aFailedChild("V", false, "");
        var trip = processOf("V");
        var hotel = childOf(trip);
        var incidents = node().getBean(io.mateu.workflow.application.services.IncidentService.class);
        var key = incidents.incidents("sales-hotel", SALES).groups().getFirst().key();
        var members = incidents.members(key, 10, SALES);
        assertThatThrownBy(() -> incidents.retryInProcess(key, members, "again", SALES))
                .isInstanceOf(ProcessStateConflictException.class).message().doesNotContain(trip.getId());
        pause(500);
        nothingMoved("by a batch", trip, hotel);
        incidents.retryInProcess(key, members, "again", BOTH);
        awaitIs("V", ProcessStatus.COMPLETED);
        assertThat(logOf(trip)).anyMatch(line -> line.startsWith("operator:dora [go-on-with-child]"));
    }
}
