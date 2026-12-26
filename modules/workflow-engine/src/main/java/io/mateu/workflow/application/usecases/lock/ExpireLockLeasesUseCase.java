package io.mateu.workflow.application.usecases.lock;

import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;


/**
 * Goes over the held locks whose lease has expired: one whose process still needs it is renewed, and any
 * other is released and whoever it is handed to is woken — the backstop for a lock whose process ended, or was
 * removed, without letting it go. The eviction, the waiter promotion and the waking are one transaction per lock inside
 * {@link LockService#expireLeases}: a waiter promoted and never woken would wait forever. The
 * waking reuses the ordinary paths, so a step-level waiter's parked step is completed and a
 * process-level waiter is simply stepped over.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ExpireLockLeasesUseCase {

    final LockService lockService;
    // An ObjectProvider for the same injection-cycle reason StepOverProcessUseCase uses them.
    final ObjectProvider<StepOverProcessUseCase> stepOverProcessUseCase;

    public void handle() {
        lockService.expireLeases(EngineClock.now(),
                processId -> stepOverProcessUseCase.getObject().stillNeedsItsLocks(processId), grant -> {
            log.warn("The lease on lock '{}' on '{}' expired; admitting process {}, the next waiter",
                    grant.lockName(), grant.lockKey(), grant.processId());
            wake(grant);
        });
    }

    private void wake(LockService.Grant grant) {
        stepOverProcessUseCase.getObject().wake(grant, "acquired (previous holder's lease expired)");
    }
}
