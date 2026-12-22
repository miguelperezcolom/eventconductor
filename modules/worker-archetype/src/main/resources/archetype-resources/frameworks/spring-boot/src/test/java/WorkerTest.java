package ${package};

import io.mateu.workflow.worker.api.TaskRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The application starts and registers its tasks; enabled=false keeps it from asking an engine for work. */
@SpringBootTest(properties = "eventconductor.worker.remote.enabled=false")
class WorkerTest {

    @Autowired
    TaskRegistry tasks;

    @Test
    void registersItsTasks() {
        assertTrue(tasks.refs().contains("${stepId}@${stepVersion}"), tasks.refs().toString());
    }
}
