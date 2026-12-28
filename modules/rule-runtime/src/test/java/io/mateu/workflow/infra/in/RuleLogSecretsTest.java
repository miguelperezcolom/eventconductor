package io.mateu.workflow.infra.in;

import io.mateu.workflow.application.out.RuleSource;
import io.mateu.workflow.application.services.FactCoercer;
import io.mateu.workflow.application.services.RuleEvaluator;
import io.mateu.workflow.crypto.AesGcmVariableCodec;
import io.mateu.workflow.crypto.VariableEncryption;
import io.mateu.workflow.domain.Assignment;
import io.mateu.workflow.domain.Rule;
import io.mateu.workflow.domain.RuleType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.infra.in.async.RuleTaskKafkaConsumerConfig;
import io.mateu.workflow.infra.in.embedded.RuleTaskHandler;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.api.TaskTracing;
import io.mateu.workflow.worker.api.WorkerVariableEncryption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * A rules worker with the engine's keys works with the values: whatever a rule does with one, neither the worker's
 * log — messages, exceptions and their causes — nor the reason it gives for a failure repeats it.
 */
@ExtendWith(OutputCaptureExtension.class)
class RuleLogSecretsTest {

    private static final VariableEncryption KEYS = new VariableEncryption(
            new AesGcmVariableCodec("engine", Map.of("engine", new byte[32])));

    /** Ways to fail with a value in hand, and ways to be told off by the expression engine without failing. */
    private static final List<String> EXPRESSIONS = List.of("income + 0 > 1000", "income * 2 > 1", "income / 0 > 1", "-income > 1",
            "limits[income] > 1", "limits[income].amount > 1", "income.nope()", "income.nope", "income.substring(99) != ''",
            "income.charAt(99) != ''", "income.repeat(-1) != ''", "'a' =~ income", "income =~ '('", "income.matches(income + '(')",
            "card.number * 2 > 1", "card.nope.nope > 1", "nope(income)", "income > 1000", "size(income) > 1000 / 0", "income % 0 > 1");

    private static final List<Variable> VARIABLES = List.of(new Variable("limits", "{\"a\": 1}"),
            new Variable("income", KEYS.seal("(SECRET-4711 EUR")),
            new Variable("card", KEYS.seal("{\"number\": \"SECRET-4111 x\"}")));

    private static RuleEvaluator evaluating(String expression) {
        var rule = new Rule("r", "r", null, RuleType.EXPRESSION, 1, 0, List.of(), expression,
                List.of(new Assignment("out", "income")), null, null, null, null);
        return new RuleEvaluator(new RuleSource() {
            @Override
            public Optional<Rule> findById(String id) {
                return Optional.of(rule);
            }

            @Override
            public List<Rule> findAll() {
                return List.of(rule);
            }
        });
    }

    private static TaskExecutionRequested task() {
        var variables = new ArrayList<>(VARIABLES);
        variables.add(new Variable("ruleId", "r"));
        return new TaskExecutionRequested("task", "process", "wf", "step", RuleTaskHandler.TASK_ID, variables);
    }

    @Test
    void theKafkaWorker(CapturedOutput output) {
        var failed = 0;
        for (var expression : EXPRESSIONS) {
            var sent = new ArrayList<Object>();
            var bridge = mock(StreamOperations.class, call -> {
                if (!"send".equals(call.getMethod().getName())) {
                    return null;
                }
                sent.add(call.getArgument(1));
                return true;
            });
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("encryption", KEYS);

            new RuleTaskKafkaConsumerConfig(evaluating(expression), new FactCoercer(), bridge,
                    beans.getBeanProvider(VariableEncryption.class), new MockEnvironment())
                    .consumeWorkerEventForRuleRuntime().accept(task());

            assertThat(sent).as(expression).filteredOn(TaskLogEmitted.class::isInstance).singleElement().asString()
                    .doesNotContain("SECRET");
            failed += sent.stream().anyMatch(s -> s instanceof TaskStatusChanged reply && reply.status() == TaskStatus.ERROR) ? 1 : 0;
        }
        assertThat(failed).as("expressions that failed").isGreaterThan(5);
        assertThat(output.getAll()).contains("Rule evaluation failed for task execution task").doesNotContain("SECRET");
    }

    /** The dispatcher every other worker runs on: embedded, HTTP, gRPC and the worker SDK over Kafka. */
    @Test
    void theHandlerInAnyOtherWorker(CapturedOutput output) {
        var reasons = new ArrayList<String>();
        for (var expression : EXPRESSIONS) {
            var sink = mock(TaskReplySink.class, call -> {
                if ("failed".equals(call.getMethod().getName())) {
                    reasons.add(call.getArgument(2));
                }
                return null;
            });
            new TaskDispatcher(new TaskRegistry(List.of(RuleTaskHandler.registration(evaluating(expression), new FactCoercer()))),
                    sink, mock(Cancellations.class), true, TaskTracing.NOOP, new WorkerVariableEncryption(KEYS, List.of()))
                    .dispatch(task());
        }
        assertThat(reasons).hasSizeGreaterThan(5).allSatisfy(reason -> assertThat(reason).doesNotContain("SECRET"));
        assertThat(output.getAll()).doesNotContain("SECRET");
    }
}
