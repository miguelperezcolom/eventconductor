package io.mateu.workflow.runner;

import com.fasterxml.jackson.core.type.TypeReference;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.test.Scenario;
import io.mateu.workflow.test.TestProcess;
import io.mateu.workflow.test.WaitingTask;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes a run down as a test-kit scenario: its start variables, every answer given at the console and every clock
 * move, in order, as {@code then} actions, and how it ended as {@code expect}. Run it with {@code @ScenarioSource}
 * and what was tried by hand is a test.
 *
 * <p>Calls made for real (HTTP_CALL, LLM_CALL, AGENT steps nothing stubbed) cannot be replayed from what the engine
 * kept of them; the file lists them in a comment, to be stubbed before it is used as a test.
 */
final class ScenarioRecorder {

    private static final Set<StepType> CALLS_OUT = EnumSet.of(StepType.HTTP_CALL, StepType.LLM_CALL, StepType.AGENT);
    private static final Map<StepType, String> STUB_SECTION = Map.of(StepType.HTTP_CALL, "http",
            StepType.LLM_CALL, "llm", StepType.AGENT, "agents");

    private final Steps steps;
    private final Map<String, Object> scenario = new LinkedHashMap<>();
    private final List<Object> then = new ArrayList<>();
    private final Set<String> calledForReal = new LinkedHashSet<>();
    private String businessKey;

    ScenarioRecorder(Steps steps) {
        this.steps = steps;
    }

    void started(String workflow, String businessKey, Map<String, Object> variables) {
        scenario.put("name", "recorded run of " + workflow);
        scenario.put("workflow", workflow);
        if (businessKey != null) {
            scenario.put("businessKey", businessKey);
        }
        if (variables != null && !variables.isEmpty()) {
            scenario.put("variables", variables);
        }
        this.businessKey = businessKey;
    }

    /** The scenario the run started from: its keys are kept, its {@code then} goes on with this run's, its {@code expect} is this run's. */
    void startedFrom(Scenario source) {
        var spec = Json.JSON.convertValue(source.spec(), new TypeReference<LinkedHashMap<String, Object>>() {
        });
        spec.remove("expect");
        var played = spec.remove("then");
        scenario.putAll(spec);
        if (played instanceof List<?> actions) {
            then.addAll(actions);
        }
        businessKey = source.spec().hasNonNull("businessKey") ? source.spec().get("businessKey").asText() : null;
    }

    void answered(WaitingTask task, Prompter.Answer answer) {
        switch (answer) {
            case Prompter.Complete complete -> then.add(task.isUserTask()
                    ? Map.of("completeUserTask", Map.of("step", task.stepId(), "values", complete.values()))
                    : Map.of("completeTask", Map.of("step", task.stepId(), "variables", complete.values())));
            case Prompter.Fail fail -> then.add(Map.of("failTask",
                    Map.of("step", task.stepId(), "code", fail.code(), "retryable", fail.retryable())));
            case Prompter.Abort ignored -> then.add(Map.of("cancel", true));
            case Prompter.Wait ignored -> {
                // The clock move it leads to is recorded as such.
            }
        }
    }

    void clockMoved(Duration by) {
        if (by.isZero() || by.isNegative()) {
            return;
        }
        // Consecutive moves are one: a test moves straight to the sum and the engine stops on the way anyway.
        if (!then.isEmpty() && then.getLast() instanceof Map<?, ?> last && last.containsKey("advanceTime")) {
            by = by.plus(Duration.parse(String.valueOf(last.get("advanceTime"))));
            then.removeLast();
        }
        then.add(Map.of("advanceTime", by.toString()));
    }

    void messageSent(String name, String correlationKey, String processBusinessKey, Map<String, Object> variables) {
        var message = new LinkedHashMap<String, Object>();
        message.put("name", name);
        // The key a test's process will have is its own: name it only when it is not the business key.
        if (!correlationKey.equals(processBusinessKey) || businessKey != null) {
            message.put("correlationKey", correlationKey);
        }
        if (!variables.isEmpty()) {
            message.put("variables", variables);
        }
        then.add(Map.of("sendMessage", message));
    }

    void ended(TestProcess process) {
        var expect = new LinkedHashMap<String, Object>();
        expect.put("status", process.status().name());
        var passed = new LinkedHashSet<String>();
        for (var execution : process.stepExecutions()) {
            if (execution.isIteration()) {
                continue;
            }
            if (execution.getStatus() == io.mateu.workflow.domain.aggregates.StepExecutionStatus.COMPLETED) {
                passed.add(execution.getStepId());
            }
            steps.find(execution.getProcessId(), execution.getWorkflowDefinitionId(), execution.getStepId())
                    .filter(step -> CALLS_OUT.contains(step.type()))
                    .filter(step -> !stubbed(STUB_SECTION.get(step.type()), step.id()))
                    .ifPresent(step -> calledForReal.add(step.type() + " '" + step.id() + "'"));
        }
        if (!passed.isEmpty()) {
            expect.put("passedSteps", List.copyOf(passed));
        }
        scenario.put("expect", expect);
    }

    private boolean stubbed(String section, String stepId) {
        return scenario.get(section) instanceof Map<?, ?> stubs && stubs.containsKey(stepId)
                || scenario.get("steps") instanceof Map<?, ?> answers && answers.containsKey(stepId);
    }

    void write(Path file) {
        var document = new LinkedHashMap<>(scenario);
        if (!then.isEmpty()) {
            document.remove("expect");
            document.put("then", then);
            if (scenario.containsKey("expect")) {
                document.put("expect", scenario.get("expect"));
            }
        }
        var header = new StringBuilder("# Recorded by workflow-runner. Run it with @ScenarioSource (workflow-test).\n");
        if (!calledForReal.isEmpty()) {
            header.append("# Called for real in this run, so not replayable as they are — stub them (http:, llm:,"
                    + " agents:) before using this file as a test:\n");
            calledForReal.forEach(call -> header.append("#   ").append(call).append('\n'));
        }
        try {
            var parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, header + Json.YAML.writeValueAsString(document).replaceFirst("^---\\s*\\n", ""));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
