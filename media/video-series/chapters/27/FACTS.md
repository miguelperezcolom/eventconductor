# Chapter 27 (deep dive 10: TIMER) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| TIMER: no worker; the step stays PENDING and the timer scheduler completes it once the moment passes | `reference/step-types.md` TIMER ¶1; `StepExecution.start` (TIMER branch), `CompleteTimerStepHandler` |
| Durable: the moment is kept with the step (materialised deadline), the wait survives restarts | step-types.md TIMER ¶1 ("recomputed from persisted state"); `TimeoutScheduler` / `StepDeadlines` javadoc (deadline materialised on the step execution) |
| Three ways to say when: `duration`, `untilVariable`, `until` (exactly one family) | step-types.md "Required fields"; `WorkflowDefinition` validation messages; graph panel fields Duration / Until variable / Until (`eventconductor-workflow-graph.ts`) |
| `duration` counted from when the step starts | step-types.md TIMER ("counted from the moment the step starts"); graph field title |
| `until`: date + offset (calendar days) + zone; follows the variables when they change | `guides/scheduling-and-deadlines.md` "A moment", "When the date changes" |
| `ifPast`: `fire` (default) fires at once; `timeout` → `onTimeoutStepId`, else fails | scheduling-and-deadlines.md table; `StepExecution.start` (timesOutIfPast → TIMEOUT) |
| A past moment with `fire` fires on the scheduler's next tick (here 1 s: `--workflow.timeout-scan-interval-ms=1000`; default 10 s) | `TimeoutScheduler` `workflow.timeout-scan-interval-ms:10000`; `DeepDivesTimerTest.aBookingMadeTooLateIsRemindedAtOnce`; filmed (Jonas) |
| The `timeout` field is ignored for TIMER steps | step-types.md TIMER last ¶ |
| Log lines "Timer armed for step …, due at … (moment → zoned)" and "Timer fired, was due at …" | `StepExecution` (TaskLogEmitted), `CompleteTimerStepHandler` (LogMessage); filmed |
| Palette: Waiting & time = TIMER, WAIT_FOR_MESSAGE | `PALETTE_SECTIONS` in eventconductor-workflow-graph.ts; filmed |
| timeout = per-attempt budget, restarts with a retry; deadline = a moment to finish by, retries do not move it, reaching it → onTimeoutStepId else fail; deadline on ACTION, USER_TASK, RULE, WAIT_FOR_MESSAGE, PROCESS, HTTP_CALL | scheduling-and-deadlines.md "Finishing by a moment: deadline" |
| USER_TASK escalation: reassign, notify, escalateTo while nobody acts | `guides/human-tasks-assignment-and-escalation.md`; deep dive 6 (ch23) |
| Durations shortened for the camera (PT20S for P1D; arrival three days and twenty seconds away) | `pre-arrival.ec.yaml` comments; said on screen |
| Marta: due 20 s after start, reminded, then a day to pay; Jonas (two days ahead): reminded at once | filmed; `DeepDivesTimerTest` |
