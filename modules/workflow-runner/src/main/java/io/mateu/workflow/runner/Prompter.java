package io.mateu.workflow.runner;

import io.mateu.workflow.test.WaitingTask;

import java.util.Map;

/** Whoever answers, during a run, what nothing else does: the person at the console, or no one. */
interface Prompter {

    /** How a waiting task or a waiting step is answered. */
    sealed interface Answer {
    }

    /** Complete the task (or send the message) with these values. */
    record Complete(Map<String, Object> values) implements Answer {
    }

    /** Fail the task as its worker would. */
    record Fail(String code, boolean retryable) implements Answer {
    }

    /** Send nothing yet: let the engine's clock move to what falls due next (a deadline, a timeout). */
    record Wait() implements Answer {
    }

    /** Stop the run: the process is cancelled. */
    record Abort() implements Answer {
    }

    /**
     * The answer to a task nothing answered — a USER_TASK, or a task no stub and no handler serves — or null when
     * there is no one to ask.
     *
     * @param label how the step is named ({@code 'Approve' (USER_TASK)})
     * @param formId the USER_TASK's form, or null
     */
    Answer answerTask(WaitingTask task, String label, String formId);

    /**
     * The variables of the message a step waits for, to send it — or null when there is no one to ask.
     *
     * @param label          how the step is named
     * @param messageName    the message it waits for
     * @param correlationKey the key the message must carry
     * @param nextDue        what falls due next if the message does not come (a deadline …), or null: then
     *                       {@link Wait} is not an answer
     */
    Answer answerMessage(String label, String messageName, String correlationKey, java.time.LocalDateTime nextDue);

    /** No one: a run with {@code --no-input}. */
    Prompter NO_ONE = new Prompter() {
        @Override
        public Answer answerTask(WaitingTask task, String label, String formId) {
            return null;
        }

        @Override
        public Answer answerMessage(String label, String messageName, String correlationKey,
                                    java.time.LocalDateTime nextDue) {
            return null;
        }
    };
}
