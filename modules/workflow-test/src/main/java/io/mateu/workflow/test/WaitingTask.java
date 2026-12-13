package io.mateu.workflow.test;

import java.util.Map;

/**
 * A task the engine dispatched and nothing answered: a USER_TASK, or a task no stub and no handler serves. A
 * test answers it with {@link WorkflowTestRuntime#completeTask} / {@link WorkflowTestRuntime#completeUserTask} /
 * {@link WorkflowTestRuntime#failTask}; a local run asks the person running it.
 *
 * @param processId            the process it belongs to
 * @param workflowDefinitionId the definition of that process (an inline body's own id, for its steps)
 * @param stepId               the step that dispatched it
 * @param taskId               the task reference ({@code complete-form} for a USER_TASK)
 * @param attempt              which dispatch of the step execution this is (1 on the first)
 * @param variables            what the task was sent, as the engine holds it (text)
 */
public record WaitingTask(String processId, String workflowDefinitionId, String stepId, String taskId,
                          Integer attempt, Map<String, String> variables) {

    /** Whether a person answers it: a USER_TASK's form. */
    public boolean isUserTask() {
        return "complete-form".equals(StubbingTaskExecutor.baseTaskId(taskId));
    }

    /** A variable the task was sent, or null. */
    public String variable(String name) {
        return variables.get(name);
    }
}
