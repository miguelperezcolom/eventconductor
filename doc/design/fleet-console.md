# One console for several installations

Status: **agreed design, not built yet** (December 2026).

## The need

An organisation that grows by adding independent EventConductor installations, sharded or not, ends up with one
console per installation. An operator looks for *order 1234* and wants to act on it, without knowing or caring which
installation runs it.

## The design: CQRS across installations

```mermaid
flowchart LR
  A[EC one] -->|ProcessStatusChanged| P[Projector]
  B[EC two, sharded] -->|ProcessStatusChanged| P
  C[EC three] -->|ProcessStatusChanged| P
  P --> D[(Console database)]
  D --> U[Search and list]
  U -->|detail and operations| R{Owning EC}
  R --> A
  R --> B
  R --> C
```

- **Read side.** The console has a database of its own, projected from the events of every installation. Searching,
  filtering, sorting and paging only touch that database, so they work the same with two installations or with twenty.
- **Detail and operations** go to the installation that owns the process, through its
  REST API. That installation applies its own rules and permissions, and what it answers is the current state.

It is what the [process index](../src/content/docs/guides/process-index.md) already does for the shards of one
installation, one level up. `ProcessStatusChanged` already carries what a listing needs: business key, name,
definition and version, status, progress, dates, shard and the declared search attributes.

## Why a central database does not bring back a common ceiling

It is not on the execution path. When it is slow, behind or down, every installation goes on running its processes
and only the list is late. It is derived data, so it can be rebuilt. It also receives a few events per
process and not one per transition: see the measured load of the index in the performance guide.

## Decisions

1. **The projector stamps the installation** on what it reads, from its own configuration (one source per
   installation). The engine and its events do not change.
2. **A row is identified by installation + process id**, and the same business key can appear once per installation. The
   list shows them all, with the installation as a column.
3. **Operations travel with the identity of the person**, never with a shared superuser. The installation decides
   whether they may do it. Today an engine does not record who cancelled, paused, resumed, retried or restarted a
   process (only who asked for a retry or a restart that was refused), so the console keeps its own record of every operation it sends: who, what, when, and the answer.
4. **The list says how old it is**, per installation: "two minutes behind". A process that has just finished may still
   appear as running; opening it shows the truth.
5. **An operation never trusts the list.** The owning installation checks the state again, and its refusal (`409`) is shown
   as it is.
6. **An installation that does not answer** does not stop the search. Its processes are still listed, and the operations on them say that
   it is unreachable.
7. **Whoever creates a process chooses its installation**, by any criterion. The console assumes none: it knows the
   installation of a process from its events. A creation that is retried has to go to the same installation, because each
   one only prevents duplicates within itself. The same goes for the messages sent to that process later.

## Who may do what

The people and their permissions come from [Modux Access](https://github.com/miguelperezcolom/modux-access). Every installation
uses the same one.

- **Permissions**: view, cancel, pause, resume, retry and restart.
- **Granted per installation**: the scope of a grant is `ec:<name>`, or `*` for all of them. A new installation is visible only to
  those who hold the permission everywhere, until somebody is granted it.
- **The list** holds only the processes of the installations where the person may view.
- **Each installation checks again**, looking only at the grants for itself and for all. So calling its API directly gets no
  further than the console does. It is done in the application that runs the engine, with its own Spring Security rules, one permission for
  each path; the engine does not change. Any path without a rule is closed.
- **The token** is the internal one of the gateway of Modux Access, which lives for a minute at most. All the installations accept the same audience, so
  the console passes on the token it received.

Tried with two engines (2.63.1) in their own processes and tokens written with the library of Modux Access: a person with
permissions in one can view and cancel there, and gets `403` in the other; whoever may only view cannot cancel; a token that is forged,
or meant for another service, gets `401`. Not tried yet: the real gateway, and an engine that signs people in to its own console as well.

Whoever may view an installation sees all its processes. Limiting that by namespace too would need scopes that combine, which Modux Access
does not have.

## First version

Search by business key, definition, status, dates and search attributes; the detail of a process; cancel, pause, resume,
retry and restart, one process at a time. A separate, optional application.

Later: bulk operations across installations, and a page with the health of each one.

## Open questions

- Loading the processes that existed before the console: can the projector's backfill be reused with an installation id?
- Do the search attributes of some definitions hold personal data that must not leave its installation (or its country)?
- Retention: when rows of finished processes leave the console database.
