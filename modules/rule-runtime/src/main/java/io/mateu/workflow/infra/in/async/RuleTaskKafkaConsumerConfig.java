package io.mateu.workflow.infra.in.async;

import io.mateu.workflow.application.services.FactCoercer;
import io.mateu.workflow.application.services.RuleEvaluator;
import io.mateu.workflow.application.services.RuleFailures;
import io.mateu.workflow.crypto.SensitiveNames;
import io.mateu.workflow.crypto.VariableEncryption;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.worker.WorkerReply;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Turns the runtime into a rules worker: reacts to RULE workflow steps
 * (taskId "evaluate-rule"), evaluates the rule named by the ruleId variable
 * against the process variables and reports the outputs back upstream.
 *
 * <p>Like any other worker, it answers through {@link WorkerReply}: a refused reply is retried
 * and then thrown, so the listener fails, the offset is not committed and Kafka hands the task
 * back. Evaluation runs on the consumer thread for exactly that reason — handing it to a thread
 * of its own, as this once did, commits the offset immediately and there is nothing left to
 * redeliver when the reply cannot be published. A rule is an in-process expression or decision
 * table, so holding the consumer for its duration costs nothing worth having.
 */
@Configuration
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@ConditionalOnClass(StreamBridge.class)
public class RuleTaskKafkaConsumerConfig {

    public static final String EVALUATE_RULE_TASK_ID = "evaluate-rule";

    private static final Logger log = LoggerFactory.getLogger(RuleTaskKafkaConsumerConfig.class);

    /** Output names (or globs) to seal besides the ones that arrived sealed: the same setting as any other worker. */
    static final String SENSITIVE_VARIABLES = "eventconductor.worker.encryption.sensitive-variables";

    private final RuleEvaluator ruleEvaluator;
    private final FactCoercer factCoercer;
    /** The {@code StreamBridge} bean, as the interface it implements — the final class cannot be
     *  stood in for, and a reply path nobody can test is not a reply path anyone should trust. */
    private final StreamOperations streamBridge;

    /** The engine's keys, when this worker has them ({@code workflow.encryption.keys.<id>}). */
    private final VariableEncryption encryption;
    private final SensitiveNames alsoSensitive;

    public RuleTaskKafkaConsumerConfig(RuleEvaluator ruleEvaluator,
                                       FactCoercer factCoercer,
                                       StreamOperations streamBridge) {
        this(ruleEvaluator, factCoercer, streamBridge, VariableEncryption.DISABLED, List.of());
    }

    @Autowired
    public RuleTaskKafkaConsumerConfig(RuleEvaluator ruleEvaluator,
                                       FactCoercer factCoercer,
                                       StreamOperations streamBridge,
                                       ObjectProvider<VariableEncryption> encryption,
                                       Environment environment) {
        this(ruleEvaluator, factCoercer, streamBridge, encryption.getIfAvailable(() -> VariableEncryption.DISABLED),
                Binder.get(environment).bind(SENSITIVE_VARIABLES, Bindable.listOf(String.class)).orElse(List.of()));
    }

    RuleTaskKafkaConsumerConfig(RuleEvaluator ruleEvaluator, FactCoercer factCoercer, StreamOperations streamBridge,
                                VariableEncryption encryption, List<String> alsoSensitive) {
        this.ruleEvaluator = ruleEvaluator;
        this.factCoercer = factCoercer;
        this.streamBridge = streamBridge;
        this.encryption = encryption;
        this.alsoSensitive = SensitiveNames.of(alsoSensitive);
    }

    @Bean
    public java.util.function.Consumer<DomainEvent> consumeWorkerEventForRuleRuntime() {
        return event -> {
            // A type pattern, not a record pattern: the shared DTOs gain components over time (attempt,
            // priority, invocationId), and a deconstruction would stop compiling at every one.
            if (event instanceof TaskExecutionRequested task && EVALUATE_RULE_TASK_ID.equals(task.taskId())) {
                evaluate(task.taskExecutionId(), task.processId(), task.variables(), task.attempt());
            }
        };
    }

    /**
     * Evaluates and replies. A rule that fails to evaluate is a business outcome — it is reported
     * as an ERROR status, not retried — so the reply is published outside the catch below: a
     * failure to <em>publish</em> must escape, and swallowing it here is the bug this shape
     * exists to prevent.
     */
    private void evaluate(String taskExecutionId, String processId, List<Variable> variables, Integer attempt) {
        var outputs = new ArrayList<Variable>();
        TaskStatus status;
        MessageType logType;
        String logMessage;
        try {
            // The engine's ruleId — the last of that name, never a process variable called the same.
            var ruleId = io.mateu.workflow.dtos.ReservedVariables.engineValue(variables,
                    io.mateu.workflow.dtos.ReservedVariables.RULE_ID);
            if (ruleId == null) {
                throw new java.util.NoSuchElementException("Missing ruleId variable");
            }
            var sealedNames = new HashSet<String>();
            var facts = factCoercer.toFacts(opened(variables, sealedNames));
            var result = ruleEvaluator.evaluate(ruleId, facts);
            result.outputs().forEach((name, value) ->
                    outputs.add(new Variable(name, sealed(name, FactCoercer.asVariableValue(value), sealedNames))));
            status = TaskStatus.COMPLETED;
            logType = MessageType.Info;
            // What the rule gave a value to; the values are in the process.
            logMessage = "Rule " + ruleId
                    + (result.matched() ? " matched: " + String.join(", ", result.outputs().keySet()) : " did not match");
        } catch (Exception e) {
            logMessage = RuleFailures.describe(e);
            log.error("Rule evaluation failed for task execution {} of process {}: {}", taskExecutionId, processId, logMessage);
            outputs.clear();
            status = TaskStatus.ERROR;
            logType = MessageType.Error;
        }

        emitLog(taskExecutionId, logType, logMessage);

        WorkerReply.send(streamBridge, new TaskStatusChanged(taskExecutionId, status, outputs, processId, false, attempt));
    }

    /**
     * The variables with the sensitive ones, which the engine sends sealed, opened. One whose key is not here is
     * left as it came: it only matters to a rule that reads it, and that rule fails saying so.
     */
    private List<Variable> opened(List<Variable> variables, Set<String> sealedNames) {
        return variables.stream().map(variable -> {
            if (variable == null || !encryption.canOpen(variable.value())) {
                return variable;
            }
            sealedNames.add(variable.name());
            return new Variable(variable.name(), encryption.open(variable.value()));
        }).toList();
    }

    /** An output named like a variable that arrived sealed, or configured sensitive, goes back sealed. */
    private String sealed(String name, String value, Set<String> sealedNames) {
        return value != null && encryption.enabled() && (sealedNames.contains(name) || alsoSensitive.test(name))
                ? encryption.seal(value) : value;
    }

    /**
     * The log line annotates the process timeline; losing it costs a line of history. It must
     * never be the reason the status reply does not go out.
     */
    private void emitLog(String taskExecutionId, MessageType type, String message) {
        try {
            streamBridge.send("upstream", new TaskLogEmitted(taskExecutionId, type, message));
        } catch (RuntimeException e) {
            log.warn("Could not publish the log line for task execution {}; continuing to the status reply",
                    taskExecutionId, e);
        }
    }
}
