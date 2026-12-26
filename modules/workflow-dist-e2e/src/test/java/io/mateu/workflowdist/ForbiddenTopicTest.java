package io.mateu.workflowdist;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static org.assertj.core.api.Assertions.assertThat;

/** The topic of one definition exists and the engine's user may not write to it. See TopicOutOfReachSupport. */
@TestMethodOrder(MethodOrderer.MethodName.class)
class ForbiddenTopicTest extends TopicOutOfReachSupport {

    @Test
    void a_control_healthyProcessesComplete() {
        assertThat(others("control-of-ForbiddenTopicTest").values()).containsOnly("COMPLETED");
    }

    @Test
    void b_oneProcessOutOfReachDoesNotStopTheOthers() {
        oneOutOfReach("dist-forbidden-topic");
    }
}
