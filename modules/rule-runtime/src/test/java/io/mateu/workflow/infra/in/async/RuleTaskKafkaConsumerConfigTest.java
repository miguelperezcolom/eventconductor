package io.mateu.workflow.infra.in.async;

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
import io.mateu.workflow.worker.WorkerReply;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.util.MimeType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The rules worker's job here is not evaluating rules — that is covered by the evaluator's own
 * tests. It is answering the engine: a RULE step waits for this reply and, until it arrives, the
 * process does not move. So what matters is the reply going out with the right shape, and a reply
 * the broker will not take escaping loudly rather than being logged and forgotten.
 */
class RuleTaskKafkaConsumerConfigTest {

    private static final TaskExecutionRequested TASK = new TaskExecutionRequested(
            "task-1", "process-1", "wf-1", "step-1", RuleTaskKafkaConsumerConfig.EVALUATE_RULE_TASK_ID,
            List.of(new Variable("ruleId", "discount"), new Variable("amount", "150")));

    /** A rule that matches when amount > 100 and answers with a discount. */
    private static RuleEvaluator evaluator() {
        var rule = new Rule("discount", "discount", null, RuleType.EXPRESSION, 1, 0, List.of(),
                "amount > 100", List.of(new Assignment("discount", "amount * 0.1")),
                null, null, null, null);
        return new RuleEvaluator(new RuleSource() {
            @Override
            public Optional<Rule> findById(String id) {
                return "discount".equals(id) ? Optional.of(rule) : Optional.empty();
            }

            @Override
            public List<Rule> findAll() {
                return List.of(rule);
            }
        });
    }

    private static java.util.function.Consumer<io.mateu.workflow.ddd.DomainEvent> workerWith(
            StreamOperations bridge) {
        return new RuleTaskKafkaConsumerConfig(evaluator(), new FactCoercer(), bridge)
                .consumeWorkerEventForRuleRuntime();
    }

    @Test
    void repliesCompletedWithTheRuleOutputs() {
        var bridge = new RecordingBridge(true);

        workerWith(bridge).accept(TASK);

        var reply = bridge.replies().getFirst();
        assertThat(reply.taskExecutionId()).isEqualTo("task-1");
        assertThat(reply.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(reply.variables()).extracting(Variable::name).contains("discount");
    }

    /** The worker answers through the same conversion the trial run uses: exact, and never 1.5049999E1. */
    @Test
    void anOutputComputedFromADecimalVariableIsExact() {
        var bridge = new RecordingBridge(true);
        var task = new TaskExecutionRequested("task-3", "process-3", "wf-1", "step-1",
                RuleTaskKafkaConsumerConfig.EVALUATE_RULE_TASK_ID,
                List.of(new Variable("ruleId", "discount"), new Variable("amount", "150.50")));

        workerWith(bridge).accept(task);

        assertThat(bridge.replies().getFirst().variables()).containsExactly(new Variable("discount", "15.050"));
    }

    @Test
    void echoesTheProcessSoTheReplyReachesItsOwner() {
        // Without the key the reply lands on whichever partition the partitioner picks, and the
        // pod that owns the process never sees it.
        var bridge = new RecordingBridge(true);

        workerWith(bridge).accept(TASK);

        assertThat(bridge.replies().getFirst().partitionKey()).isEqualTo("process-1");
    }

    @Test
    void reportsAnUnevaluableRuleAsAnErrorStatusRatherThanSilence() {
        var bridge = new RecordingBridge(true);
        var noRuleId = new TaskExecutionRequested("task-2", "process-2", "wf-1", "step-1",
                RuleTaskKafkaConsumerConfig.EVALUATE_RULE_TASK_ID, List.of());

        workerWith(bridge).accept(noRuleId);

        assertThat(bridge.replies().getFirst().status()).isEqualTo(TaskStatus.ERROR);
    }

    @Test
    void throwsWhenTheBrokerWillNotTakeTheReply() {
        // The point of the whole exercise: the consumer must fail so the offset is not committed
        // and Kafka hands the task back. A quiet return here is a step that waits forever.
        var bridge = new RecordingBridge(false);

        assertThatThrownBy(() -> workerWith(bridge).accept(TASK))
                .isInstanceOf(WorkerReply.ReplyNotAcceptedException.class);
    }

    @Test
    void throwsWhenTheRuleFailedAndTheErrorReplyCannotBePublishedEither() {
        // The evaluation failure is a business outcome and is reported, not retried — but a
        // failure to publish that report is still a lost reply, and must escape the catch.
        var bridge = new RecordingBridge(false);
        var noRuleId = new TaskExecutionRequested("task-2", "process-2", "wf-1", "step-1",
                RuleTaskKafkaConsumerConfig.EVALUATE_RULE_TASK_ID, List.of());

        assertThatThrownBy(() -> workerWith(bridge).accept(noRuleId))
                .isInstanceOf(WorkerReply.ReplyNotAcceptedException.class);
    }

    @Test
    void aLostLogLineDoesNotStopTheReply() {
        // The log line annotates the timeline; the reply moves the process. Losing the first must
        // not cost the second.
        var bridge = new RecordingBridge(true) {
            @Override
            public boolean send(String binding, Object payload) {
                if (payload instanceof TaskLogEmitted) {
                    throw new IllegalStateException("broker refused the log line");
                }
                return super.send(binding, payload);
            }
        };

        workerWith(bridge).accept(TASK);

        assertThat(bridge.replies()).hasSize(1);
        assertThat(bridge.replies().getFirst().status()).isEqualTo(TaskStatus.COMPLETED);
    }

    private static final VariableEncryption KEYS = keys("engine");

    private static VariableEncryption keys(String id) {
        return new VariableEncryption(new AesGcmVariableCodec(id, Map.of(id, new byte[32])));
    }

    /** Someone earning over 1000 is approved with a limit of twice that; {@code greeting} reads nothing sensitive. */
    private static final RuleEvaluator CREDIT = new RuleEvaluator(new RuleSource() {
        @Override
        public Optional<Rule> findById(String id) {
            return findAll().stream().filter(rule -> rule.id().equals(id)).findFirst();
        }

        @Override
        public List<Rule> findAll() {
            return List.of(
                    new Rule("credit", "credit", null, RuleType.EXPRESSION, 1, 0, List.of(), "income > 1000",
                            List.of(new Assignment("creditLimit", "income * 2"), new Assignment("income", "income + 1"),
                                    new Assignment("decision", "'approve'")), null, null, null, null),
                    new Rule("greeting", "greeting", null, RuleType.EXPRESSION, 1, 0, List.of(), null,
                            List.of(new Assignment("greeting", "'Hello ' + name")), null, null, null, null));
        }
    });

    private static TaskExecutionRequested withIncome(String ruleId, String income) {
        return new TaskExecutionRequested("task-9", "process-9", "wf-1", "step-1",
                RuleTaskKafkaConsumerConfig.EVALUATE_RULE_TASK_ID, List.of(new Variable("ruleId", ruleId),
                new Variable("name", "Ana"), new Variable("income", income)));
    }

    private static RecordingBridge answers(VariableEncryption encryption, TaskExecutionRequested task) {
        var bridge = new RecordingBridge(true);
        new RuleTaskKafkaConsumerConfig(CREDIT, new FactCoercer(), bridge, encryption, List.of("credit*"))
                .consumeWorkerEventForRuleRuntime().accept(task);
        return bridge;
    }

    private static String logLine(RecordingBridge bridge) {
        return bridge.payloads.stream().filter(TaskLogEmitted.class::isInstance).map(TaskLogEmitted.class::cast)
                .findFirst().orElseThrow().message();
    }

    private static Map<String, String> outputs(RecordingBridge bridge) {
        var outputs = new java.util.LinkedHashMap<String, String>();
        bridge.replies().getFirst().variables().forEach(v -> outputs.put(v.name(), v.value()));
        return outputs;
    }

    /** A sensitive variable crosses the broker sealed: the rule decides on its value and not on its envelope. */
    @Test
    void aRuleDecidesOnTheValueOfASensitiveVariableAndItsOutputGoesBackSealed() {
        var bridge = answers(KEYS, withIncome("credit", KEYS.seal("98765")));

        assertThat(bridge.replies().getFirst().status()).isEqualTo(TaskStatus.COMPLETED);
        var outputs = outputs(bridge);
        assertThat(outputs).containsEntry("decision", "approve");
        // Named like one that came sealed, and configured: back sealed.
        assertThat(outputs.get("income")).startsWith("ec:enc:v1:engine:");
        assertThat(KEYS.open(outputs.get("income"))).isEqualTo("98766");
        assertThat(outputs.get("creditLimit")).startsWith("ec:enc:v1:engine:");
        assertThat(KEYS.open(outputs.get("creditLimit"))).isEqualTo("197530");
        // And one that earns less is not approved.
        assertThat(outputs(answers(KEYS, withIncome("credit", KEYS.seal("10"))))).isEmpty();
    }

    @Test
    void aRuleThatReadsAVariableWhoseKeyIsNotHereFailsSayingWhich() {
        for (var encryption : List.of(VariableEncryption.DISABLED, keys("another"))) {
            var bridge = answers(encryption, withIncome("credit", KEYS.seal("98765")));

            assertThat(bridge.replies().getFirst().status()).isEqualTo(TaskStatus.ERROR);
            assertThat(outputs(bridge)).isEmpty();
            assertThat(logLine(bridge)).contains("'income'", "workflow.encryption.keys.engine").doesNotContain("ec:enc");
        }
    }

    /** A worker without keys goes on doing what it could do. */
    @Test
    void aRuleThatDoesNotReadTheSensitiveVariableNeedsNoKey() {
        for (var encryption : List.of(VariableEncryption.DISABLED, keys("another"))) {
            var bridge = answers(encryption, withIncome("greeting", KEYS.seal("98765")));

            assertThat(bridge.replies().getFirst().status()).isEqualTo(TaskStatus.COMPLETED);
            assertThat(outputs(bridge)).containsExactly(Map.entry("greeting", "Hello Ana"));
        }
    }

    /** The process log is read by whoever sees the process; which outputs are sensitive is not known here. */
    @Test
    void theLogLineNamesTheOutputsWithoutTheirValues() {
        assertThat(logLine(answers(VariableEncryption.DISABLED, withIncome("credit", "98765"))))
                .isEqualTo("Rule credit matched: creditLimit, income, decision");
        assertThat(logLine(answers(VariableEncryption.DISABLED, withIncome("credit", "10"))))
                .isEqualTo("Rule credit did not match");
    }

    /** With the engine's own settings and nothing else, the worker has the keys. */
    @Test
    void theWorkerTakesTheKeysFromTheSameSettingsAsTheEngine() {
        var bridge = new RecordingBridge(true);
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
                        io.mateu.workflow.crypto.VariableEncryptionAutoConfiguration.class))
                .withUserConfiguration(RuleTaskKafkaConsumerConfig.class)
                .withBean(RuleEvaluator.class, () -> CREDIT)
                .withBean(FactCoercer.class)
                .withBean(StreamOperations.class, () -> bridge)
                .withPropertyValues("workflow.mode=kafka",
                        "workflow.encryption.keys.engine=" + java.util.Base64.getEncoder().encodeToString(new byte[32]),
                        "eventconductor.worker.encryption.sensitive-variables=creditLimit, other")
                .run(context -> context.getBean(RuleTaskKafkaConsumerConfig.class).consumeWorkerEventForRuleRuntime()
                        .accept(withIncome("credit", KEYS.seal("98765"))));

        assertThat(KEYS.open(outputs(bridge).get("creditLimit"))).isEqualTo("197530");
        assertThat(outputs(bridge).get("creditLimit")).startsWith("ec:enc:v1:engine:");
        assertThat(outputs(bridge)).containsEntry("decision", "approve");
    }

    @Test
    void ignoresTasksThatAreNotRuleEvaluations() {
        var bridge = new RecordingBridge(true);

        workerWith(bridge).accept(new TaskExecutionRequested(
                "task-3", "process-3", "wf-1", "step-1", "send-email", List.of()));

        assertThat(bridge.payloads).isEmpty();
    }

    /** Answers each send from a scripted list, repeating the last answer once it runs out. */
    private static class RecordingBridge implements StreamOperations {

        private final boolean[] answers;
        final List<Object> payloads = new ArrayList<>();

        RecordingBridge(boolean... answers) {
            this.answers = answers;
        }

        List<TaskStatusChanged> replies() {
            return payloads.stream()
                    .filter(TaskStatusChanged.class::isInstance)
                    .map(TaskStatusChanged.class::cast)
                    .toList();
        }

        @Override
        public boolean send(String binding, Object payload) {
            payloads.add(payload);
            return answers[Math.min(payloads.size() - 1, answers.length - 1)];
        }

        @Override
        public boolean send(String binding, Object payload, MimeType mimeType) {
            return send(binding, payload);
        }

        @Override
        public boolean send(String binding, String contentType, Object payload) {
            return send(binding, payload);
        }

        @Override
        public boolean send(String binding, String contentType, Object payload, MimeType mimeType) {
            return send(binding, payload);
        }

        @Override
        public boolean sendToBinding(String bindingName, Object data) {
            return send(bindingName, data);
        }

        @Override
        public boolean sendToBinding(String bindingName, Object data, MimeType outputContentType) {
            return send(bindingName, data);
        }
    }
}
