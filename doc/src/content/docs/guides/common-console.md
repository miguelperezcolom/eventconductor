---
title: One Console for Several Installations
description: Search and operate the processes of several EventConductor installations from one place, with shards or without, and with permissions per installation.
---

When you run several independent installations, the **common console** lets people find a process and operate it
without knowing which installation has it. Whoever starts a process chooses its installation; the console learns it
from the events.

It is a separate, optional application with its own versions:
[eventconductor-console](https://github.com/miguelperezcolom/eventconductor-console). With a single installation you
do not need it: the engine's own console already shows every process, and with shards so does its
[process index](/guides/process-index/).

## How it works

```mermaid
flowchart LR
  A[bookings, shard 1] -->|changes| K[Common console]
  B[bookings, shard 2] -->|changes| K
  C[billing] -->|changes| K
  K <--> D[(PostgreSQL)]
  P[Person] --> G[Gateway of Modux Access] -->|token| K
  K -->|detail and operations, with the person's token| A
  K --> B
  K --> C
```

- **Searches and the list** read the console's own database, filled from the changes each installation publishes in Kafka.
  They do not touch the installations, and work with one of them down.
- **The detail and the operations** go to the installation, and the shard, that has the process. It decides with the
  state the process has at that moment.
- **It is not on the path of the processes.** With the console down, every installation goes on working.

## What people can do

- Search by business key, name, status, installation, definition, dates and search attributes.
- See the detail of a process, and cancel, pause, resume, retry or restart it: one, or up to 200 selected in the list. Each
  one gets its own answer.
- See who asked for each operation from the console, when, and what the installation answered.
- See how far behind the list is, installation by installation.

## Set it up

**1. Each installation publishes its changes.** In Kafka mode:

| Installation | Settings | Topic the console reads |
|---|---|---|
| With shards | `workflow.projection.enabled=true` and `workflow.projection.mode=remote`, as for the [process index](/guides/process-index/) | `process-index` |
| Without shards | `workflow.projection.enabled=true` | its `outbox`, which must not be encrypted |

**2. Each installation checks the permissions.** The orchestrator image does it from 2.64.0. Give each one its own name:

```bash
WORKFLOW_MODUXACCESS_INSTALLATION=bookings
WORKFLOW_MODUXACCESS_JWKSETURI=https://gateway.internal/.well-known/permissions/jwks.json
WORKFLOW_MODUXACCESS_ISSUER=gateway
```

Leave `workflow.message-api.api-key` unset there: with it, the API asks for a key that the console does not send.
All the settings are in [People and permissions from Modux Access](/reference/configuration/#people-and-permissions-from-modux-access).

**3. Start the console** with a PostgreSQL database of its own and this file in `config/application.yaml`:

```yaml
console:
  installations:
    bookings:                    # the same name as in the installation
      brokers: kafka-bookings:9092
      shards:                    # the address of each shard, by its id
        s1: https://bookings-s1.internal
        s2: https://bookings-s2.internal
    billing:                     # without shards
      brokers: kafka-billing:9092
      topic: outbox
      url: https://billing.internal
  access:
    jwk-set-uri: https://gateway.internal/.well-known/permissions/jwks.json
    issuer: gateway
```

```bash
docker run -p 8096:8096 -v "$PWD/config:/opt/app/config:ro" \
  -e DB_URL=jdbc:postgresql://db.internal:5432/console -e DB_USERNAME=console -e DB_PASSWORD \
  ghcr.io/miguelperezcolom/eventconductor-console:0.1.0
```

**4. Put it behind the gateway of Modux Access**, and grant the permissions. The
[README](https://github.com/miguelperezcolom/eventconductor-console#who-may-do-what) has the catalog to publish, the route
and the Keycloak client.

## Permissions

Each permission (`view`, `cancel`, `pause`, `resume`, `retry`, `restart`) is granted for one installation,
`ec:bookings`, or for all, `*`. The installation checks it again with the person's own token, so the console cannot do
more than the person can.

## Good to know

- **What ended before you started the console** is listed only if the topic still has it. `process-index` keeps the last
  change of every process; `outbox`, only what its retention says.
- **Finished processes** stay in the list for ever unless you set `console.keep-ended-for`, for example `90d`. They leave the
  list, not their installation, and the ones in error stay.
- **Back up** the console's `operation` table, which holds who did what. The list can be filled again from the topics.
- **Search attributes** travel to the console's database. Do not declare as such personal data that must not leave its
  installation.
- **Time zone.** Keep the clocks of every installation in the same one: dates are shown as they come.

To try it on your machine, with two real installations, one of them with shards: `demo/demo.sh up` in the console's repository.
