package io.mateu.workflow.infra.config;

import io.mateu.workflow.application.httpworkers.HttpTask;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.crypto.VariableDecryptionException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which old tasks of the HTTP queue nobody waits for any more. */
class HttpTaskOrphansTest {

    @Test
    void aTaskWhoseStepCannotBeOpenedIsNotAnOrphan() {
        var steps = mock(StepExecutionRepository.class);
        when(steps.findById("former")).thenThrow(new VariableDecryptionException("its key is missing"));
        when(steps.findById("gone")).thenReturn(Optional.empty());
        var beans = new StaticListableBeanFactory();
        beans.addBean("steps", steps);
        var maintenance = new HttpWorkersConfiguration().httpTaskMaintenance(null, null, null, null,
                new HttpWorkersProperties(), new MockEnvironment(), beans.getBeanProvider(StepExecutionRepository.class));
        @SuppressWarnings("unchecked")
        var orphan = (Predicate<HttpTask>) ReflectionTestUtils.getField(maintenance, "orphan");

        assertThat(orphan.test(task("former"))).isFalse();
        assertThat(orphan.test(task("gone"))).isTrue();
    }

    private static HttpTask task(String id) {
        return new HttpTask(id, "p", "d", "s", id, "t", List.of(), 1, null, null, null, null, 1, false, 50, null, null);
    }
}
