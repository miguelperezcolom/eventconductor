package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.crypto.VariableDecryptionException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Which processes cannot be opened now, because the key that sealed them is not configured. What goes over
 * several processes asks first and leaves those out, so that one of them does not stop the rest.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class UnreadableProcesses {

    private final ProcessRepository processes;
    private final VariableProtection protection;

    /** Fails with the reason when the process does not open. */
    public void require(String processId) {
        processes.findById(processId);
    }

    /** Whether the process opens (or is not there: that is for whoever acts on it to find out). */
    public boolean canRead(String processId) {
        if (processId == null || !protection.policies().enabled()) {
            return true;
        }
        try {
            processes.findById(processId);
            return true;
        } catch (VariableDecryptionException e) {
            MissingKeyWarnings.warn(log, "Process " + processId, e);
            return false;
        }
    }
}
