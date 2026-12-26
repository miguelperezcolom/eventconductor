package io.mateu.workflowdist;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static org.assertj.core.api.Assertions.assertThat;

/** The topic of one definition does not exist, and nobody but the administrators creates topics. See TopicOutOfReachSupport. */
@TestMethodOrder(MethodOrderer.MethodName.class)
class MissingTopicTest extends TopicOutOfReachSupport {

    @Test
    void a_control_healthyProcessesComplete() {
        assertThat(others("control-of-MissingTopicTest").values()).containsOnly("COMPLETED");
    }

    @Test
    void b_oneProcessOutOfReachDoesNotStopTheOthers() {
        oneOutOfReach("dist-missing-topic");
    }

    @Test
    void c_norDoesAnEventForADestinationWhoseTopicIsMissing() {
        oneOutOfReach("dist-missing-destination");
    }

    @Test
    void d_aTopicCreatedAMomentLaterGetsItsTask() throws Exception {
        create("dist-late-topic", "dist-late-topic-1");
        org.awaitility.Awaitility.await().atMost(PATIENCE).until(() -> "PENDING".equals(stepStatuses("dist-late-topic-1").get("s1")));
        Thread.sleep(1500);
        createTopic("dist-late");
        org.awaitility.Awaitility.await().atMost(PATIENCE).until(() -> recordsIn("dist-late") > 0);
        assertThat(stepStatuses("dist-late-topic-1")).containsEntry("s1", "PENDING");
    }
}
