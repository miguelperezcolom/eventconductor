package io.mateu.workflow.infra.out.shared;

import io.mateu.workflow.crypto.VariableEncryption;
import io.mateu.workflow.crypto.VariableEnvelope;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.Value;
import io.mateu.workflow.domain.Variable;

/**
 * The values a task carries — the process's variables and the person's answers — as every store keeps them.
 *
 * <p>The forms engine is a worker: it does not know which variables a definition declares sensitive. So, when an
 * encryption key is configured (the same {@code workflow.encryption.*} as the engine), every one of them is sealed
 * before it is stored and opened when the task is read back. A value stored in clear before there was a key is read
 * as it is. One whose key is not here stays sealed, so a list of tasks is never refused for one of them.
 */
public final class TaskSealing {

    private TaskSealing() {
    }

    /** {@code task} as it is stored. */
    public static FormExecution seal(FormExecution task, VariableEncryption encryption) {
        if (task == null || !encryption.enabled()) {
            return task;
        }
        return task
                .withVariables(task.variables() == null ? null : task.variables().stream()
                        // Sealed by the engine: stays as it came.
                        .map(v -> v == null ? null : new Variable(v.name(), encryption.seal(v.value())))
                        .toList())
                .withValues(task.values() == null ? null : task.values().stream()
                        .map(v -> v == null ? null : new Value(v.name(), sealAnswer(v.value(), encryption)))
                        .toList());
    }

    /**
     * An answer that still opens here is what somebody typed, not what this store sealed (that was opened when it was
     * read): it is sealed as text, so that reading the task gives back what they wrote and never what is inside.
     */
    private static String sealAnswer(String answer, VariableEncryption encryption) {
        return encryption.canOpen(answer) ? encryption.sealText(answer) : encryption.seal(answer);
    }

    /** {@code task} as it is worked on. */
    public static FormExecution open(FormExecution task, VariableEncryption encryption) {
        if (task == null) {
            return null;
        }
        var opened = task;
        if (task.variables() != null && task.variables().stream().anyMatch(v -> v != null && VariableEnvelope.isSealed(v.value()))) {
            opened = opened.withVariables(task.variables().stream()
                    .map(v -> v == null ? null : new Variable(v.name(), encryption.openIfPossible(v.value()))).toList());
        }
        if (task.values() != null && task.values().stream().anyMatch(v -> v != null && VariableEnvelope.isSealed(v.value()))) {
            opened = opened.withValues(task.values().stream()
                    .map(v -> v == null ? null : new Value(v.name(), encryption.openIfPossible(v.value()))).toList());
        }
        return opened;
    }
}
