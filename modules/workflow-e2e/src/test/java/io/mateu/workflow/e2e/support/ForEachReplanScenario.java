package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.ProcessUpdateRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.updates.ProcessUpdateService;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.application.updates.ProcessUpdate;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static io.mateu.workflow.e2e.support.ProcessUpdatesHttp.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * An update's {@code replan} on a keyed forEach, the same on every persistence (memory, Mongo, JPA): iterations of
 * items no longer there are cancelled, new items get one, the others stay with their item refreshed.
 */
public class ForEachReplanScenario {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final ProcessUpdatesHttp http;
    private final ProcessUpstreamEventUseCase upstream;
    private final ProcessRepository processes;
    private final StepExecutionRepository steps;
    private final ProcessUpdateRepository updates;
    private final TestWorker worker;

    public ForEachReplanScenario(ProcessUpdateService service, ProcessUpstreamEventUseCase upstream,
                                 ProcessRepository processes, StepExecutionRepository steps,
                                 ProcessUpdateRepository updates, TestWorker worker) {
        this.http = new ProcessUpdatesHttp(service);
        this.upstream = upstream;
        this.processes = processes;
        this.steps = steps;
        this.updates = updates;
        this.worker = worker;
    }

    private Process start(String definition, String businessKey, String variable, String json) {
        upstream.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested(definition, businessKey,
                List.of(new Variable(variable, json)))));
        await().atMost(TIMEOUT).until(() -> processes.findByBusinessKey(businessKey).isPresent());
        return processes.findByBusinessKey(businessKey).orElseThrow();
    }

    private List<StepExecution> iterations(Process process, String stepId) {
        return steps.findByProcessId(process.getId()).stream()
                .filter(s -> stepId.equals(s.getStepId()) && s.getParentExecutionId() != null && !s.isSuperseded())
                .toList();
    }

    private StepExecution iteration(Process process, String stepId, String label) {
        return iterations(process, stepId).stream().filter(s -> label.equals(s.getItemLabel())).findFirst().orElseThrow();
    }

    private StepExecution container(Process process, String stepId) {
        return steps.findByProcessId(process.getId()).stream()
                .filter(s -> stepId.equals(s.getStepId()) && s.getParentExecutionId() == null && !s.isSuperseded())
                .findFirst().orElseThrow();
    }

    /** The deadline of the TIMER of the child process an iteration started. */
    private LocalDateTime childDue(StepExecution iteration) {
        var child = processes.findByBusinessKey("parent:" + iteration.getId()).orElseThrow();
        return steps.findByProcessId(child.getId()).stream().filter(s -> "wait-due".equals(s.getStepId()))
                .findFirst().map(StepExecution::getDeadlineAt).orElse(null);
    }

    private static final String TWO_DEPOSITS =
            "[{\"seq\": 1, \"due\": \"2030-01-10\"}, {\"seq\": 2, \"due\": \"2030-02-10\"}]";

    /** Deposit 1 dropped, deposit 2 moved, deposit 3 added: only what changed changes. */
    public void aReplanKeepsMovesRemovesAndAdds() throws Exception {
        var booking = start("deposit-replan", "replan-1", "deposits", TWO_DEPOSITS);
        await().atMost(TIMEOUT).until(() -> iterations(booking, "deposits").size() == 2
                && iterations(booking, "deposits").stream().allMatch(i -> processes.findByBusinessKey("parent:" + i.getId())
                .map(child -> childDueOrNull(i) != null).orElse(false)));
        var first = iteration(booking, "deposits", "Deposit 1");
        var second = iteration(booking, "deposits", "Deposit 2");
        assertThat(childDue(second)).isEqualTo(nineUtc(2030, 2, 10));

        var response = http.update(booking.getId(), "changeDeposits",
                "{\"deposits\": [{\"seq\": 2, \"due\": \"2030-03-10\"}, {\"seq\": 3, \"due\": \"2030-04-10\"}]}");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).path("status").asText()).isEqualTo("COMPLETED");
        // Deposit 2 keeps its iteration (and child); its reminder now waits for the new date.
        var kept = iteration(booking, "deposits", "Deposit 2");
        assertThat(kept.getId()).isEqualTo(second.getId());
        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(childDue(kept)).isEqualTo(nineUtc(2030, 3, 10)));
        // Deposit 1 is gone: its iteration cancelled and set aside, its child cancelled.
        var dropped = steps.findById(first.getId()).orElseThrow();
        assertThat(dropped.isSuperseded()).isTrue();
        assertThat(dropped.getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(processes.findByBusinessKey("parent:" + first.getId())
                .orElseThrow().getStatus()).isIn(ProcessStatus.CANCELLED, ProcessStatus.COMPENSATED));
        // Deposit 3 is new, and running.
        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(childDue(iteration(booking, "deposits", "Deposit 3"))).isEqualTo(nineUtc(2030, 4, 10)));
        assertThat(container(booking, "deposits").totalIterations()).isEqualTo(2);
        assertThat(processes.findById(booking.getId()).orElseThrow().getStatus()).isEqualTo(ProcessStatus.RUNNING);
    }

    /** 09:00 UTC that day, as the engine holds moments (local date-time of its clock's zone). */
    private static LocalDateTime nineUtc(int year, int month, int day) {
        return java.time.ZonedDateTime.of(year, month, day, 9, 0, 0, 0, java.time.ZoneOffset.UTC)
                .withZoneSameInstant(io.mateu.workflow.time.EngineClock.zone()).toLocalDateTime();
    }

    private LocalDateTime childDueOrNull(StepExecution iteration) {
        try {
            return childDue(iteration);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** A room removed while being prepared is cancelled; the step completes once the rooms it has now are ready. */
    public void aReplannedStepCompletesWithTheItemsItHasNow() throws Exception {
        var pending = new ConcurrentHashMap<String, TestWorker.WorkerCallback>();
        worker.on("prepare", (request, callback, invocation) -> pending.put(request.variables().stream()
                .filter(v -> "room".equals(v.name())).findFirst().orElseThrow().value(), callback));
        var booking = start("rooms-replan", "replan-2", "rooms", "[\"101\", \"102\"]");
        await().atMost(TIMEOUT).until(() -> pending.size() == 2);

        var response = http.update(booking.getId(), "changeRooms", "{\"rooms\": [\"102\", \"103\"]}");
        assertThat(response.getStatus()).isEqualTo(200);
        await().atMost(TIMEOUT).until(() -> pending.containsKey("103"));

        pending.get("102").complete();
        pending.get("103").complete();

        await().atMost(TIMEOUT).until(() -> processes.findById(booking.getId()).orElseThrow().getStatus()
                == ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("prepare")).isEqualTo(3);
    }

    /** Two items with one key: the update fails and nothing changes. */
    public void aReplanThatCannotTellItemsApartFailsTheUpdate() throws Exception {
        var pending = new ConcurrentHashMap<String, TestWorker.WorkerCallback>();
        worker.on("prepare", (request, callback, invocation) -> pending.put(invocation + "", callback));
        var booking = start("rooms-replan", "replan-3", "rooms", "[\"201\"]");
        await().atMost(TIMEOUT).until(() -> pending.size() == 1);

        var response = http.update(booking.getId(), "changeRooms", "{\"rooms\": [\"202\", \"202\"]}");

        assertThat(json(response).path("reason").asText()).isEqualTo("FAILED");
        assertThat(updates.findByProcessId(booking.getId())).singleElement()
                .satisfies(u -> assertThat(u.status()).isEqualTo(ProcessUpdate.Status.FAILED));
        assertThat(iterations(booking, "prepare")).singleElement()
                .satisfies(i -> assertThat(i.scope()).containsEntry("room", "201"));
        assertThat(processes.findById(booking.getId()).orElseThrow().getVariables())
                .contains(new io.mateu.workflow.domain.aggregates.Variable("rooms", "[\"201\"]"));
    }
}
