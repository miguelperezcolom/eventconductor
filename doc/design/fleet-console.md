# One console for several installations

Status: **released** (0.1.0, December 2026), in a repository of its own:
[eventconductor-console](https://github.com/miguelperezcolom/eventconductor-console). How to use it: the guide
[One console for several installations](../src/content/docs/guides/common-console.md). This note keeps why it is as it is.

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
   whether they may do it, and its audit log says who did it.
4. **The list says how old it is**, per installation: "two minutes behind". A process that has just finished may still
   appear as running; opening it shows the truth.
5. **An operation never trusts the list.** The owning installation checks the state again, and its refusal (`409`) is shown
   as it is.
6. **An installation that does not answer** does not stop the search. Its processes are still listed, and the operations on them say that
   it is unreachable.

## First version

Search by business key, definition, status, dates and search attributes; the detail of a process; cancel, pause, resume,
retry and restart, one process at a time. A separate, optional application.

A page says how up to date the list is, installation by installation.

Two things building it settled:

- **With shards, it asks the shard.** The engine routes a command to the shard that owns the process, but its steps and its log are only in
  that shard. The row says which one it is, so the console is given the address of each shard.
- **Without shards, it reads the `outbox` topic**, where the engine already publishes these changes with
  `workflow.projection.enabled=true`, and leaves out the other events.

Version 0.1.0 adds to that:

- **Several at once**, up to 200 selected processes. Each one is an operation of its own in its installation, with its own answer and its own
  line in the history; the ones that do not fit in the life of the person's token are not sent, and it says so.
- **Permissions per installation**, from Modux Access: the scope is `ec:<name>` or `*`. The orchestrator image checks them from 2.64.0.
- **Retention**, optional: completed, cancelled and compensated processes leave the list after the time chosen; the ones in error stay.
  The history of operations is kept.

## Open questions

- Processes that ended before the console existed and are no longer in the topic: can the projector's backfill be reused with an installation id?
- Operating everything a search finds, and not only what is selected.

Whether the search attributes of a definition may leave its installation is for whoever declares them to decide; the guide says that they travel.
