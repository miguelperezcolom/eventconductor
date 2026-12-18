# Chapter 23 (deep dive 6: USER_TASK) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| USER_TASK: the process waits for a person (a form in the forms engine) | `reference/step-types.md` USER_TASK ¶1 |
| Palette: People & AI = USER_TASK, LLM_CALL, AGENT | `PALETTE_SECTIONS`, eventconductor-workflow-graph.ts; filmed |
| Panel: Form ID, Assignee, Candidate users/groups, Task priority, Due, Follow up; Escalation read-only ("Edit the escalation list in the YAML") | eventconductor-workflow-graph.ts (renderAssignment, `field("Escalation"…)`); filmed |
| The form is a file of its own; output fields / prefill shown in chapter 16 | `forms/goodwill-gesture.ecform`; guides/form-definitions.md |
| Assignment rendered from the process when the task is created; assignee / candidateUsers / candidateGroups / priority (template, 0–100) / dueDate | guides/human-tasks-assignment-and-escalation.md "Assignment" |
| Priority `${amount > 100 ? 80 : 40}`: Alba (120) → 80, Bruno (40) and Clara (30) → 40; inbox most urgent first | definition; guide "The task inbox" (UI sorted most urgent first); filmed |
| Escalation entries fire once, `after` a duration from the task's creation; `reassign` replaces assignee/candidates with `to`; `notify` (in the description only) | guide "Escalation" table |
| `escalateTo` (last entry only): the task is closed, the step ends TIMEOUT with its route set there — like `onTimeoutStepId`; target anchored with an `expression: "false"` link | guide "Escalation" table + rules |
| `timeout` stays the hard limit | guide "With timeout" |
| Ten minutes later GOOD-2 and GOOD-3 were offered to duty-managers, escalationLevel 1, "Escalated" badge | filmed (forms console Tasks, `GET /forms/api/tasks`) |
| Task API is always as the signed-in caller; list/claim/complete; values validated against the form; only the holder completes | guide "The task inbox" REST table |
| Complete step: from the process detail (the Complete step button; under More on a narrow window), reason mandatory, output variables optional; the step completes and the flow goes on | guides/operating-running-processes.md "Complete step"; CompleteStepForm.java; filmed |
| The form task is withdrawn: the forms engine cancels it (status CANCELLED) | checked on the series app: `GET /forms/api/tasks?businessKey=…&status=…,CANCELLED` after a manual completion |
| Operations tab records who and why: `[complete-step] by olga: completed step approve (was PENDING) — reason: …` | operating-running-processes.md "Audit"; filmed |
| Test tokens, trust-forwarded-token, laptop only | application.properties of the series app (comment) |
