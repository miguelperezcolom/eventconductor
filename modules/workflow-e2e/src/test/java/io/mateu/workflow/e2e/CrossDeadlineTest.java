package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.usecases.process.pause.*;
import io.mateu.workflow.application.usecases.process.resume.*;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

class CrossDeadlineTest extends AbstractE2eTest {
    @Autowired ProcessOperationsService operations;
    @Autowired PauseProcessUseCase pause;
    @Autowired ResumeProcessUseCase resume;

    private void check(String kind, String action) {
        String key = UUID.randomUUID().toString();
        var due = EngineClock.now().withNano(0).plusHours(6);
        var p = createProcess("cross-" + kind, key, new io.mateu.workflow.dtos.Variable("due", due.toString()));
        var before = step(key, "wait").getDeadlineAt();
        assertThat(before).isNotNull();
        if (kind.equals("group")) assertThat(before).isEqualTo(step(key,"wait").groupDeadline()).isBefore(due);
        else assertThat(before).isEqualTo(due);
        boolean clear = action.equals("clear");
        operations.setVariables(p.getId(), clear ? List.of() : List.of(new Variable("due", due.plusHours(4).toString())),
                clear ? List.of("due") : List.of(), "change arrival", new AuthorizationContext("ops",List.of(),List.of()));
        var expected = clear || kind.equals("group") ? before : due.plusHours(4);
        if (action.equals("pause")) {
            assertThat(step(key,"wait").currentDeadline()).isEqualTo(expected);
            pause.handle(new PauseProcessCommand(p.getId()));
            resume.handle(new ResumeProcessCommand(p.getId()));
        }
        assertThat(step(key,"wait").currentDeadline()).isEqualTo(expected);
        assertThat(step(key,"wait").getDeadlineAt()).isEqualTo(expected);
    }

    @RepeatedTest(5) void moveOnly() { check("plain","move"); }
    @RepeatedTest(5) void moveThenPause() { check("plain","pause"); }
    @RepeatedTest(5) void groupStillBoundsMovedDate() { check("group","move"); }
    @RepeatedTest(5) void clearOnly() { check("plain","clear"); }
    @RepeatedTest(5) void clearWithTimeout() { check("timeout","clear"); }
}
