package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.RepeatedTest;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

class CrossOrderTest extends AbstractE2eTest {
    @RepeatedTest(5) void onePass() { check(1,false); }
    @RepeatedTest(5) void twoPasses() { check(2,false); }

    @RepeatedTest(5) void reusedName() { check(1,true); }

    private void check(int passes, boolean reuse) {
        String key = UUID.randomUUID().toString();
        var forward = new java.util.ArrayList<String>();
        for (String id : List.of("base", "extra")) {
            worker.on(id, (task, cb, n) -> {
                forward.add(id + n);
                cb.complete(List.of(new Variable(reuse ? "ticket" : id + "Ticket", id + n)));
            });
        }
        worker.on("check", (task, cb, n) -> cb.complete(List.of(new Variable("again", n < passes ? "yes" : "no"))));
        worker.on("pay", TestWorker.fail());
        createProcess("cross-order", key);
        assertThat(process(key).getStatus()).isEqualTo(ProcessStatus.COMPENSATED);
        assertThat(forward).hasSize(passes * 2);
        var undone = worker.received().stream().filter(t -> t.stepId().startsWith("undo-"))
                .map(t -> t.variables().stream().filter(v -> (reuse ? "ticket" : t.stepId().substring(5) + "Ticket").equals(v.name()))
                        .map(io.mateu.workflow.dtos.Variable::value).findFirst().orElse("missing")).toList();
        assertThat(undone).containsExactlyElementsOf(forward.reversed());
    }
}
