# Chapter 24 (deep dive 7: incidents) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| A step that runs out of retries stops its process in ERROR: an incident | guides/operating-running-processes.md "Incidents" ¶1 (a step execution in `ERROR`, or `TIMEOUT` with no route, of a process that is `ERROR`) |
| Grouped by workflow, step and error family | same ¶1; `IncidentService` class doc and `keyOf(definitionId, stepId, family)` |
| The family = the message with ids/UUIDs → `<id>`, numbers → `#`, quoted values → `'…'` | ops guide ¶2; `IncidentService.family` |
| Four bookings, one incident; the same step with a declined card is another; the group is a third | filmed: `PROVIDER_UNAVAILABLE: Payment provider unavailable (HTTP #) for booking GUAR-#` (4/4), `CARD_DECLINED: Card **** # declined by the issuer` (1/1, a different family on the same step), `group-guarantee / guarantee-group` `Child process <id> ended ERROR` (1/1) |
| Incident detail: family, latest error, failed steps, processes, first/last seen, each process a link, Retry all | `IncidentDetailView` fields + `members` table (links `../processes/<id>`) + `retryAll` |
| A PROCESS step fails when its child ends ERROR | reference/step-types.md PROCESS "When the child ends ERROR or CANCELLED, the parent step transitions to ERROR"; `NotifyParentStepService` ("Child process … ended ERROR") |
| The parent's Errors tab lists the child's error lines against the step that started it | `SimpleProcessViewModel.errorRows` / `childErrors` (row step = `guarantee-group › guarantee-card`); filmed |
| A declined card is not retried | `TaskFailure(code, reason, retryable=false)` → `[non-retryable]` marker, step fails at once (`TaskFailure` javadoc); filmed (`attemptCount` 0 retries on the child) |
| `eventconductor.incidents.open`: processes stopped on an incident (status ERROR), per `workflowDefinitionId`; alert when > 0 | `OpenIncidentsWatch`, `MicrometerWorkflowMetrics.OPEN_INCIDENTS` (#588); reference/observability.md table + alert row `max(eventconductor.incidents.open{…}) > 0`; series app sets `workflow.incidents.gauge-interval-ms=2000` (default 60000) |
| REST: list, processes, retry | ops guide: `GET /workflow/api/incidents`, `GET /{key}/processes`, `POST /{key}/retry` {"reason"}; `IncidentRestController`; filmed (the list) |
| MCP tools: listIncidents, getIncidentProcesses, retryIncident | `ProcessOperationsMcpTools`; CHANGELOG 2.30.0 "Incidents (#545)" |
| Retry from failure: the failed steps run again, the succeeded ones are left alone; no reason asked | `SimpleProcessViewModel.retryProcess` javadoc (no dialog) |
| Retry from step: that step and every step that depends on it start over | `RetryFromStepForm` help text; CHANGELOG 2.30.0 "Operate running processes (#545)" |
| Complete step: completes it by hand as if its worker had answered | `CompleteStepForm`, `CompleteStepManuallyUseCase` (an ERROR step of an ERROR process reopens the process) |
| Retry from step and Complete step ask for a reason; the Operations tab records the operation and who | both forms `@NotEmpty reason`, help "recorded in the process's audit trail together with who did it"; ops guide "Audit" (Operations tab, `operator:<subject>`); filmed (`[complete-step] by anonymous: …` — anonymous: the laptop app has no login) |
| The REST API returns the whole line, reason included | ops guide "Audit" (`GET /workflow/api/processes/{id}/logs`); filmed: `… the process is running again — reason: Tour operator guaranteed the group by phone` |
| Retry all asks for a reason and creates one RETRY batch over the incident, answers at once, runs in the background | `RetryIncidentForm.apply` ("Batch operation … retries the N failed steps … in the background"); `IncidentService.retryGroup` (filter with the incident key); CHANGELOG 2.30.0 (#547); ops guide ¶ "A group retry is a RETRY batch operation" |
| Batch page: progress bar, succeeded, failed, skipped with reasons | `BatchOperationDetailView` (Progress, Succeeded, Failed, Skipped "(status does not apply / not authorized / gone: n)", Errors) |
| After the batch nothing is left on the Incidents page | filmed (the group completed by hand, the declined child cancelled, the four bookings retried); `IncidentDetailView.load` calls such a group resolved |
| No ignore button | no ignore/dismiss action in `pages/incidents`, `IncidentRestController` or the MCP tools: an incident disappears only when its processes leave ERROR (retry, manual completion, cancel) |
| The declined card's run was cancelled (off camera, `POST /workflow/api/processes/{id}/cancel`) | live.mjs; a cancel takes no reason over REST |
| Never auto-cancel a guest booking | the definitions only guarantee and confirm; a failed guarantee waits for an operator (card-guarantee.ec.yaml, IncidentHandlers javadoc) |

## Product issues found while recording (not fixed here)

1. **A resolved incident's page fails.** `/workflow/incidents/<key>` after its processes left ERROR → "Not found" +
   "Something went wrong" (Mateu `ReflectionFormFieldMapper.getFormField` NPE: `component` is null).
   `IncidentDetailView.load` returns early with the "This incident is resolved" text but leaves the `members`
   `Element` field null, which Mateu 3.0.27 cannot render. Repro: Retry all on an incident, wait for the batch,
   reload the incident's page. The video ends on the Incidents list instead.
2. **The Operations tab cuts the audit line before the reason** when the operation reopened an ERROR process
   (`[complete-step] by anonymous: completed step guarantee-group (was ERROR); the process is running again …`):
   the grid's Message column ellipsizes, with no tooltip or detail. The video shows the full line from
   `GET /workflow/api/processes/{id}/logs`.
3. Nit: the Incidents list's Error column is ~20 characters wide, so two families of one step are told apart by an
   ellipsized prefix (`PROVIDER_UNAVAILABL…` / `CARD_DECLINED: Card …`).
4. Behaviour to know: a child retried after its parent's PROCESS step went ERROR does not resume the parent
   (`NotifyParentStepService` drops notifications for a non-PENDING parent step), so "Retry all" on a child's
   incident leaves the parent's incident open. The chapter avoids it (the group is completed by hand).
