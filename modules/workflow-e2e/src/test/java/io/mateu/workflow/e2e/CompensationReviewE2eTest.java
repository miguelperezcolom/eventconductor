package io.mateu.workflow.e2e;
import io.mateu.workflow.application.usecases.process.pause.*;
import io.mateu.workflow.application.usecases.process.resume.*;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.*;
import io.mateu.workflow.dtos.events.integration.*;
import io.mateu.workflow.e2e.support.*;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.Duration;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** What a compensation, its fallback and an engine-run compensation are given and report, and the order work is undone in. */
class CompensationReviewE2eTest extends AbstractE2eTest {
    @Autowired PauseProcessUseCase pause; @Autowired ResumeProcessUseCase resume; @Autowired ProcessOperationsService operations;
    static Variable v(String n, String x) { return new Variable(n, x); }
    String var(String key, String n) { return process(key).getVariables().stream().filter(x -> x.name().equals(n)).map(Variable::value).findFirst().orElse(null); }
    String seen(String step, String n) { return worker.received().stream().filter(t -> t.stepId().equals(step)).findFirst().orElseThrow().variables().stream().filter(x -> x.name().equals(n)).map(io.mateu.workflow.dtos.Variable::value).findFirst().orElse(null); }
    void end(String key, ProcessStatus s) { await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(process(key).getStatus()).isEqualTo(s)); }
    void tickets() { for (var id : List.of("base", "extra")) worker.on(id, (t, cb, n) -> cb.complete(List.of(v("ticket", id + n)))); worker.on("pay", TestWorker.fail()); }

    @Test void whatACompensationReportsReachesTheProcess() {
        var k = "review-" + UUID.randomUUID(); tickets();
        worker.on("undo-extra", (t, cb, n) -> cb.complete(List.of(v("refund", "R-1"))));
        createProcess("undo-own-output", k); end(k, ProcessStatus.COMPENSATED);
        assertThat(var(k, "refund")).isEqualTo("R-1");
    }
    @Test void aVariableCalledIterationIsStillTheProcesss() {
        var k = "review-" + UUID.randomUUID(); tickets();
        createProcess("undo-own-output", k, new io.mateu.workflow.dtos.Variable("iteration", "mine")); end(k, ProcessStatus.COMPENSATED);
        assertThat(seen("undo-extra", "iteration")).isEqualTo("mine");
    }
    @Test void theFallbackSeesWhatItsCompensationSaw() {
        var k = "review-" + UUID.randomUUID(); tickets(); worker.on("undo-base", TestWorker.fail());
        createProcess("undo-own-output", k); end(k, ProcessStatus.COMPENSATED);
        assertThat(seen("by-hand", "ticket")).isEqualTo("base1");
    }
    @Test void aRetriedCompensationStillSeesWhatItUndoes() {
        var k = "review-" + UUID.randomUUID(); tickets(); worker.on("undo-base-again", TestWorker.failThenSucceed(1));
        createProcess("undo-with-retry", k);
        end(k, ProcessStatus.COMPENSATED);
        assertThat(worker.received().stream().filter(t -> t.stepId().equals("undo-base-again")).map(t -> t.variables().stream().filter(x -> x.name().equals("ticket")).findFirst().orElseThrow().value()).toList())
            .containsExactly("base1", "base1");
    }
    @Test void anAnswerGivenTwiceUndoesOnce() {
        var k = "review-" + UUID.randomUUID(); tickets();
        worker.on("undo-extra", (t, cb, n) -> { cb.complete(List.of(v("refund", "R-1"))); cb.complete(List.of(v("refund", "R-2"))); });
        createProcess("undo-own-output", k); end(k, ProcessStatus.COMPENSATED);
        assertThat(var(k, "refund")).isEqualTo("R-1");
        assertThat(worker.received().stream().filter(t -> t.stepId().startsWith("undo")).map(t -> t.stepId()).toList()).containsExactly("undo-extra", "undo-base");
    }
    @Test void aTransformCompensationSeesItsRun() {
        var k = "review-" + UUID.randomUUID(); tickets(); worker.on("other", (t, cb, n) -> cb.complete(List.of(v("ticket", "none"))));
        createProcess("undo-engine-steps", k); end(k, ProcessStatus.COMPENSATED);
        assertThat(var(k, "extraUndone") + "," + var(k, "baseUndone")).isEqualTo("extra1,base1");
    }
    @Test void everyPassOfALongLoopIsUndoneOnce() {
        var k = "review-" + UUID.randomUUID(); tickets(); int passes = 60;
        worker.on("check", (t, cb, n) -> cb.complete(List.of(v("again", n < passes ? "yes" : "no"))));
        createProcess("undo-many-passes", k); end(k, ProcessStatus.COMPENSATED);
        assertThat(worker.received().stream().filter(t -> t.stepId().startsWith("undo")).count()).isEqualTo(2L * passes);
    }
    @Test void anAbandonedLoopIsUndoneInReverse() {
        var k = "review-" + UUID.randomUUID(); tickets(); var forward = new ArrayList<String>();
        for (var id : List.of("base", "extra")) worker.on(id, (t, cb, n) -> { forward.add(id + n); cb.complete(List.of(v("ticket", id + n))); });
        worker.on("check", (t, cb, n) -> cb.complete(List.of(v("again", n < 2 ? "yes" : "no")))); worker.on("hang", TestWorker.deferForever());
        createProcess("undo-abandoned-loop", k);
        processUpstreamEventUseCase.handle(new io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand(new MessageReceived("go", k, List.of())));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(worker.received().stream().filter(t -> t.stepId().startsWith("undo")).count()).isEqualTo(4));
        assertThat(worker.received().stream().filter(t -> t.stepId().startsWith("undo")).map(t -> t.variables().stream().filter(x -> x.name().equals("ticket")).findFirst().orElseThrow().value()).toList())
            .containsExactlyElementsOf(forward.reversed());
    }
    @Test void aClearedDateStillBoundsTheStepAfterAPause() {
        var k = "review-" + UUID.randomUUID(); var due = EngineClock.now().withNano(0).plusSeconds(90);
        var p = createProcess("deadline-and-timeout", k, new io.mateu.workflow.dtos.Variable("due", due.toString()));
        assertThat(step(k, "ask").getDeadlineAt()).isBefore(due);
        operations.setVariables(p.getId(), List.of(), List.of("due"), "cleared", new AuthorizationContext("ops", List.of(), List.of()));
        pause.handle(new PauseProcessCommand(p.getId()));
        var paused = processRepository.findById(p.getId()).orElseThrow();
        processRepository.save(paused.withPausedAt(paused.getPausedAt().minusMinutes(5)));
        resume.handle(new ResumeProcessCommand(p.getId()));
        assertThat(step(k, "ask").getDeadlineAt()).isEqualTo(due);
    }
    @Test void aGroupIsUndoneInReverse() {
        var k = "review-" + UUID.randomUUID(); var forward = new ArrayList<String>();
        var car = new Object[1];
        worker.on("rooms", (t, cb, n) -> { forward.add("room" + n); cb.complete(List.of(v("ticket", "room" + n))); if (n == 1) { sleep(); forward.add("car1"); ((TestWorker.WorkerCallback) car[0]).complete(List.of(v("ticket", "car1"))); sleep(); } });
        worker.on("car", (t, cb, n) -> car[0] = cb);
        worker.on("pay", TestWorker.fail());
        createProcess("undo-group-in-turns", k); end(k, ProcessStatus.COMPLETED);
        assertThat(undone()).containsExactlyElementsOf(forward.reversed());
    }
    @Test void aRequestRendersAReportedJsonAsItAlwaysDid() {
        var k = "review-" + UUID.randomUUID(); worker.on("base", (t, cb, n) -> cb.complete(List.of(v("guests", "[1,2]")))); worker.on("pay", TestWorker.fail());
        createProcess("undo-http-text", k); end(k, ProcessStatus.COMPENSATED);
        assertThat(seen("undo-base", "__http").replace("\\", "")).contains("\"guests\":\"for [1,2]\"");
    }
    static void sleep() { try { Thread.sleep(30); } catch (InterruptedException e) { throw new RuntimeException(e); } }
    List<String> undone() { return worker.received().stream().filter(t -> t.stepId().startsWith("undo")).map(t -> t.variables().stream().filter(x -> x.name().equals("ticket")).findFirst().orElseThrow().value()).toList(); }
}
