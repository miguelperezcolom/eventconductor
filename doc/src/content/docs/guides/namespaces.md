---
title: Namespaces
description: Group workflows — and with them their processes and human tasks — by team or tenant, filter every listing by namespace, and optionally let each caller see only the namespaces it is granted.
---

One engine often serves several teams: billing's workflows next to HR's, each team wanting to see its own processes
and tasks and not wade through the others'. A **namespace** is that grouping. A definition declares it, its processes
and its human tasks belong to it, and every listing — the REST API, the MCP tools, the admin console and the task
inbox — can be filtered by it. With isolation on, each caller sees only the namespaces it is granted.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/qZEa0LqWFDg" title="EventConductor 2.52 · Namespaces: one engine, many teams" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor in N minutes</em> · What's new in 2.52 (2:23) · English, with English and Spanish subtitles</p>
</div>

## Declaring one

`namespace` is one line of the definition:

```yaml
id: invoice-approval
name: Invoice approval
namespace: billing
steps:
  - id: start
    name: Start
    type: START
  - id: approve
    name: Approve
    type: USER_TASK
    formId: approve-invoice
    preconditionStepId: start
  - id: end
    name: End
    type: END
    preconditionStepId: approve
```

A name is lower-case letters, digits, `.`, `_` and `-`, starting with a letter or digit, at most 63 characters
(`billing`, `team-a`, `acme.eu`). A definition without one is **global**.

A process belongs to the namespace of its definition — read through the definition, not stamped on the process, so
moving a definition to another namespace moves its processes with it. A child process started by a `PROCESS` step
over an inline body takes the namespace of the definition that declares it. A human task carries the namespace of
its process, copied when the task is created, so a forms engine running on its own knows it too.

## Filtering

Every listing takes a `namespace`; `-` asks for the ones with none:

| Where | How |
|---|---|
| REST | `GET /workflow/api/processes?namespace=billing`, `GET /forms/api/tasks?namespace=billing` |
| MCP | `listProcesses(namespace: "billing")`, `searchTasks(namespace: "billing")`; `listWorkflowDefinitions` shows each one's namespace |
| Console | the **Namespace** filter on *Processes* and *Tasks*; the *Workflows* list has a Namespace column, and its search box matches the name |

The filter combines with the others (status, tag, definition, search attributes).

## Isolation

Filtering alone hides nothing: anyone may still list every namespace. To let each caller see only its own, turn on
isolation:

```properties
workflow.security.namespaces.enabled=true
```

Then a caller is granted a namespace by a role or a scope named `namespace:<name>` — `namespace:billing` — and every
namespace by `namespace:*`. It sees:

- the global definitions, their processes and their tasks — what has no namespace is everyone's;
- what is in a namespace it is granted;
- nothing else. A process of another namespace is missing from every listing, and reading it, starting one,
  cancelling, retrying or otherwise operating on it is refused as a missing grant (`403`, naming `namespace:<name>`), exactly as
  a missing `requiredRoles` is.

The engine's own work (timers, schedules, triggers, the outbox) runs as the system caller and sees everything. A
task admin (`forms.tasks.admin-roles`) is an admin *within* the namespaces it is granted: isolation applies to it too.

### Every door, not only the process API

The rule is one, and every way in asks it — REST, the MCP tools and the admin console alike:

| What | Outside the caller's namespaces |
|---|---|
| Processes: read, logs, steps, variables, AI usage, start, cancel, retry, restart, pause, resume, migrate, set variables | refused (`403`); missing from listings. An MCP read answers *Process not found* |
| Synchronous invocations: `POST …/invocations`, and reading one by id or by `Idempotency-Key` | refused (`403`): an invocation carries its reply |
| Process updates, by id or business key, and update-with-start | refused (`403`) |
| Schedules and event triggers: create, edit, pause, resume, run now, delete, read, export | refused (`403`); missing from listings, and so are the received events they produced |
| Incidents | the groups, their members and their sample errors only count what the caller may read; retrying a group is refused |
| Batch operations | a batch only matches — and counts — processes of the caller's namespaces; another caller's batch is `404` unless they may operate on the definition it is over |
| Analytics and AI-usage summaries | only the definitions the caller may read |
| Messages (`POST /workflow/api/messages`, the `sendMessage` tool) | accepted, but the message completes only waits of processes in a namespace its **sender** is granted (see below) |
| Deploying or archiving a definition over the API | refused unless the caller is granted the namespace the definition is in *and* the one it declares; the `importWorkflowDefinitionsFromGit` tool needs `namespace:*` |
| Running a workflow's tests from the IDE | refused (`403`) |

A call that carries no caller the engine can identify — the API key alone, with no `CallerResolver` — holds no
grant: with isolation on it reaches the global definitions and nothing else. The deployment API is the
exception: a deployment key (`workflow.deployment.api-keys`) is a credential for publishing definitions, not
somebody with grants, and publishes to any namespace — as does `workflow.deployment.allow-unidentified`.

### Messages

A message is addressed by name and correlation key, not to a process, so it cannot be refused outright: the same
message may be for a wait the sender may reach and for one it may not. With isolation on, the door that takes a
message in records who sent it, and correlation delivers it only to waits of processes in a namespace that sender
is granted — the others stay waiting, exactly as if the message had matched nothing (a message no step can take is ignored, or kept for a wait with a `buffer`).
A webhook that authenticates with the API key alone is a sender with no grant: it completes waits of global
definitions only, so either give the integration an identity that is granted the namespace (a token your
`CallerResolver` reads) or leave the definitions it talks to global. With isolation off nobody is judged: a
message completes whatever waits for it.

Events are different, and are **not** judged per namespace: an event published to a destination
(`POST /workflow/api/events/{destination}`, a Kafka topic, a file drop) is a fact on a bus, and the triggers and
waits that react to it were set up by someone who was allowed to. Who may publish to a destination is decided by
the API's credentials and by [message authenticity](/guides/security-defaults/), not by namespaces — do not route
one team's private signal through a destination another team can publish to.

What a namespace does **not** decide is what the definition's `requiredScopes`/`requiredRoles` do: a message is
judged by namespace only, since a wait is the definition's own way of taking input from outside.

Isolation is in addition to a definition's `requiredScopes`/`requiredRoles`, not instead of them: a caller needs both
the namespace and every role the definition requires.

The forms engine reads the same property, so a standalone forms engine isolates the inbox the same way.

## What a namespace is not

It is not a separate database, schema or Kafka topic: every namespace shares the engine's storage and its workers.
Definition ids stay unique across namespaces. For hard tenant separation — data that must never share a database —
run one engine per tenant.
