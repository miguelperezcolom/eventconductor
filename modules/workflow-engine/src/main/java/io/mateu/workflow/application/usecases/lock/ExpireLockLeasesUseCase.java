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
        var stepOver = stepOverProcessUseCase.getObject();
        var renewed = new java.util.LinkedHashSet<String>();
        lockService.expireLeases(EngineClock.now(), processId -> {
            boolean needsThem = stepOver.stillNeedsItsLocks(processId);
            if (needsThem) {
                renewed.add(processId);
            }
            return needsThem;
        }, grant -> {
            log.warn("The lease on lock '{}' on '{}' expired; admitting process {}, the next waiter",
                    grant.lockName(), grant.lockKey(), grant.processId());
            wake(grant);
        });
        // One that was given its lock while it could not be opened was not told then: it takes it now.
        for (var processId : renewed) {
            try {
                if (stepOver.mayNotKnowItHasItsLock(processId)) {
                    stepOver.handle(new io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand(processId));
                }
            } catch (RuntimeException e) {
                log.warn("Process {} holds its lock but could not be stepped over; tried again when its lease is renewed",
                        processId, e);
            }
        }
    }

    private void wake(LockService.Grant grant) {
        stepOverProcessUseCase.getObject().wake(grant, "acquired (previous holder's lease expired)");
    }
}
