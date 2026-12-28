---
title: User Tasks
description: Pausing workflows for human input using USER_TASK steps and form executions.
---

A `USER_TASK` step pauses a workflow process until a human submits a form. This is useful for approval flows, data entry, and any step that requires human judgement.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/bfbAxTrIpN4" title="EventConductor · 7. People in the loop" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;">Chapter 7 of <em>EventConductor in N minutes</em> (2:18) · English, with English and Spanish subtitles</p>
</div>

## How it works

1. The orchestrator reaches a `USER_TASK` step
2. The forms engine creates a **FormExecution** — a specific instance of the form linked to this process and step
3. The step transitions to `RUNNING` and the process pauses
4. The user opens the management UI (or a custom front-end), finds the pending task, fills the form, and submits
5. The forms engine marks the `FormExecution` as `COMPLETED` and notifies the orchestrator
6. The step transitions to `COMPLETED` and the workflow advances

## Defining a USER_TASK step

```json
{
  "id": "approve-expense",
  "type": "USER_TASK",
  "name": "Manager Approval",
  "formId": "expense-approval-form",
  "preconditionStepId": "register-expense",
  "timeout": 86400000
}
```

- `formId` references a form definition by its ID
- `timeout` (optional) — if the user doesn't submit within this time, the step transitions to `TIMEOUT`
- `assignment` (optional) — who the task is for (assignee, candidate users and groups), its priority and due date, rendered from the process
- `escalation` (optional) — what happens while it stays open: reassign, notify, or route the process to another step

Assignment, visibility and claim rules, escalation, the task inbox and lifecycle events are described in [Human tasks: assignment and escalation](/guides/human-tasks-assignment-and-escalation/).

## Names the engine keeps for itself

The task a `USER_TASK` creates is told its form and who it is for by the engine, in two variables added to the process's own when the task is dispatched: `formId` and `__task`. Process data cannot stand in for either. Every variable name starting with `__` is **reserved for the engine**: a process never takes one from the variables it is started with, a worker's result, a message, a form's answers or a child process's outputs (they are dropped), and an operator's *set variables*, *complete step* or batch that names one is refused (400). A process may hold a variable called `formId` of its own — the task still gets the form its step declares.

A task whose form is not in the catalogue (the definition names a form that was never imported) cannot be answered: its page says which form is missing, and completing it is refused (409 over REST) until the form is imported. The task stays open.

## Form execution lifecycle

| Status | Description |
|---|---|
| `PENDING` | Waiting for somebody to claim it (nobody holds it) |
| `ASSIGNED` | Held by a person — its assignee, or whoever claimed it — waiting for their submission |
| `COMPLETED` | User submitted the form |
| `CANCELLED` | The task (or its process) was cancelled |

## Querying pending user tasks

### Via the management UI

**Tasks** lists the open tasks you may work on — yours, the ones offered to you or your groups, and those that name nobody — most urgent first, with filters for *Mine*, *Claimable*, *My groups*, *Overdue only*, priority, process and business key. **Form Executions** (administration) lists the tasks whatever their status — to a task admin all of them, to anybody else the ones they may see, by the same rules as the inbox.

### Via REST

`GET /forms/api/tasks?scope=mine&overdue=true` — and `claim`, `release`, `complete`, `assign` on `/forms/api/tasks/{id}/…`. See [the task inbox](/guides/human-tasks-assignment-and-escalation/#the-task-inbox).

### Via MCP (natural language)

```
"Show me all pending user tasks for the onboarding workflow"
"List the form executions that are still assigned"
"Get the details of form execution abc-123"
```

### Programmatically

```java
@Autowired
TaskInbox taskInbox;
@Autowired
TaskCallers taskCallers;

// The open tasks the current caller may see, most urgent first
TaskPage page = taskInbox.search(TaskQuery.open(), taskCallers.current());
```

## Submitting a form

### Via the management UI

Click on a pending task, fill the form fields, and click Submit.

### Programmatically

Over HTTP, `POST /forms/api/tasks/{id}/complete` with `{"values": {...}}`, as the person who holds the task.

Each answer becomes a process variable, and the same one whether it is given over HTTP or in the console:

| Answer | Variable |
|---|---|
| a text | the text |
| a number: `12345678.90`, `0.0005` | its digits, never with an exponent: `12345678.90`, `0.0005`. Over HTTP they are the ones that were sent; the console's number fields go through the browser, which keeps some 15 significant digits and no trailing zeros. For more than that use a text field |
| a list: `["VIP", "Sea view, balcony"]` | the list as JSON, which a [`forEach`](/guides/loops-and-multi-instance/#foreach--once-per-item) reads |
| `null`, for a field that opened with a value of the process | an empty text: the field was emptied. For any other field, `null` is no answer, and the variable is not touched |

**A task is submitted once.** Of two submissions at the same time with different answers, two tabs for instance, the first is the one the process gets and the one the task keeps, and the other is answered 409. If a node stops in the middle of a submission, the task stays open with those answers, and submitting it again closes it with them. Answers that an open task holds for any other reason, a draft your application saved for instance, are only what the form opens with: the ones the person submits replace them.
In code, through `CompleteTaskUseCase` (this stores the values, marks the execution `COMPLETED` and
notifies the orchestrator with a `TaskStatusChanged` event) — `handle(command, caller)` to act for a
person (only the holder may), `handle(command)` for trusted code:

```java
@Autowired
CompleteTaskUseCase completeTaskUseCase;

completeTaskUseCase.handle(new CompleteTaskCommand(
    formExecutionId,
    List.of(
        new Value("decision", "APPROVE"),
        new Value("comments", "Looks good to me.")
    )
));
```


## Submitted values as process variables

The submitted form values are converted to process variables and merged into the process. They are then available to subsequent steps and JEXL expressions:

```json
{
  "id": "notify-requester",
  "type": "ACTION",
  "name": "Notify Requester",
  "topic": "notification-service",
  "preconditionStepId": "approve-expense",
  "preconditionExpression": "decision == 'APPROVE'"
}
```
