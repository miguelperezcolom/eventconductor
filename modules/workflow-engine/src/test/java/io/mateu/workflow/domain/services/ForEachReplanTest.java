package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.ForEach;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.Variable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.mateu.core.infra.JsonSerializer.toJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ForEachReplanTest {

    private static final ForEach ROOMS = new ForEach("rooms", "room", null, null, null, null, null, null, null, null,
            "room.number");

    private static Step step(ForEach forEach) {
        return new Step("prepare", "wd-1", StepType.ACTION, "Prepare", null, "start", null, null, false, "work", null,
                null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null).withForEach(forEach);
    }

    private static Process process(String rooms) {
        return Process.builder().id("p-1").variables(new ArrayList<>(List.of(new Variable("rooms", rooms)))).build();
    }

    private final List<StepExecution> executions = new ArrayList<>();
    private StepExecution container;

    private void running(String rooms) {
        var step = step(ROOMS);
        container = StepExecution.create(step, "p-1", 0);
        var process = process(rooms);
        var items = MultiInstance.items(ROOMS, process);
        container.beginIterations(process, items.size(), null);
        executions.add(container);
        for (int i = 0; i < items.size(); i++) {
            var iteration = StepExecution.iterationOf(container, toJson(step), i, MultiInstance.scopeFor(ROOMS, items.get(i), i));
            iteration.start(process);
            executions.add(iteration);
        }
    }

    private StepExecution of(String number) {
        return executions.stream().filter(e -> e.getParentExecutionId() != null && e.scope().get("room").contains(number))
                .findFirst().orElseThrow();
    }

    @Test
    void keepsWhatStaysCancelsWhatWentAndAddsWhatIsNew() {
        running("[{\"number\": \"101\", \"beds\": 2}, {\"number\": \"102\", \"beds\": 1}]");
        var kept = of("102");

        var result = ForEachReplan.replan(container, step(ROOMS), executions,
                process("[{\"number\": \"102\", \"beds\": 3}, {\"number\": \"103\", \"beds\": 1}]"), 1000);

        assertThat(result.kept()).containsExactly("102");
        assertThat(result.refreshed()).containsExactly("102");
        assertThat(result.removed()).containsExactly("101");
        assertThat(result.added()).containsExactly("103");
        assertThat(kept.getItemIndex()).isZero();
        assertThat(kept.scope().get("room")).contains("\"beds\":3");
        var removed = of("101");
        assertThat(removed.isSuperseded()).isTrue();
        assertThat(removed.getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        assertThat(result.stopped()).containsExactly(removed);
        assertThat(result.changed()).anySatisfy(e -> {
            assertThat(e.getStatus()).isEqualTo(StepExecutionStatus.CREATED);
            assertThat(e.getItemIndex()).isEqualTo(1);
        });
        assertThat(container.totalIterations()).isEqualTo(2);
    }

    @Test
    void twoItemsWithOneKeyRefuseThePlan() {
        running("[{\"number\": \"101\"}]");

        assertThatThrownBy(() -> ForEachReplan.replan(container, step(ROOMS), executions,
                process("[{\"number\": \"104\"}, {\"number\": \"104\"}]"), 1000))
                .isInstanceOf(ForEachReplan.ReplanException.class).hasMessageContaining("two items have the key '104'");
        assertThat(container.totalIterations()).isEqualTo(1);
    }

    @Test
    void aStepThatIsNotRunningIsLeftAlone() {
        var notStarted = StepExecution.create(step(ROOMS), "p-1", 0);

        assertThat(ForEachReplan.replan(notStarted, step(ROOMS), List.of(notStarted), process("[]"), 1000))
                .isSameAs(ForEachReplan.Result.NOTHING);
    }
}
