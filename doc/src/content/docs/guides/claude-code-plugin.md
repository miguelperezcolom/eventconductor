---
title: Claude Code Plugin
description: Install the EventConductor plugin for Claude Code — skills that scaffold a Spring Boot app with the embedded engine, write and validate workflow definitions, implement task handlers, test them with the test kit, and run or debug a workflow locally.
---

EventConductor ships a [Claude Code](https://code.claude.com) plugin with three skills. Claude loads them on its own
when a task is about EventConductor — "create a Spring Boot project with an embedded EventConductor engine",
"add a step that waits for the manager's approval", "test the compensation path", "run this workflow locally" —
and reads only what the task needs (a short `SKILL.md`, then the reference page it points to).

| Skill | What it covers |
|---|---|
| `eventconductor` | Workflow definitions (`*.ec.yaml`) and which step or pattern to use, task handlers (`TaskHandler` + `TaskRegistration` in a `worker-api` module, hosted embedded, over Kafka or by a remote worker), the test kit (mocks, real handlers, the clock), the Java/REST/MCP API, security, gotchas and upgrade notes |
| `eventconductor-scaffold` | A new project from an empty folder: the pom, `@WorkflowEmbeddedApplication`, properties, a first workflow, who starts processes; the multi-module layout (tasks, app, remote worker) |
| `eventconductor-run` | The local runner and debugger (*Run / Debug Workflow Locally*), the app with `spring-boot:run`, a remote worker beside it, the distributed stack, and what to check when nothing runs |

## Install

In Claude Code:

```
/plugin marketplace add miguelperezcolom/eventconductor
/plugin install eventconductor@eventconductor
```

The first command registers this repository as a plugin marketplace named `eventconductor`; the second installs the
plugin from it. On Claude Code 2.1.275 or later one command does both:
`/plugin install eventconductor --marketplace miguelperezcolom/eventconductor`. From a shell (for a team setup
script, say): `claude plugin marketplace add miguelperezcolom/eventconductor` and
`claude plugin install eventconductor@eventconductor` (add `--scope project` to record it in the project's
`.claude/settings.json`).

Invoke a skill by hand with `/eventconductor:eventconductor-scaffold`, `/eventconductor:eventconductor-run` or
`/eventconductor:eventconductor`; otherwise Claude picks them up from what you ask.

**Updates.** The plugin's version is the engine release it describes (`2.55.0` today). `/plugin marketplace update
eventconductor` fetches a newer one; the skills then describe that release.

## Inside this repository

Sessions opened in a clone of the repository load the same skills without installing anything: `.claude/skills/<name>`
are links to `plugins/eventconductor/skills/<name>`, the single copy the plugin is made from. Edit the files under
`plugins/eventconductor/skills/`. Every JSON and YAML example in them is validated by the build
(`AiReferenceExamplesTest`, `AiReferenceExamplesEngineTest`), and CI checks the marketplace, the plugin manifest and
the links. `claude plugin validate .` checks the marketplace locally.

## Other assistants

The same knowledge, as single files, for tools without skills: [`llms.txt`](/llms.txt), the
[compact AI reference](/eventconductor-ai-compact.md) and the [full AI reference](/eventconductor-ai-full.md) —
paste them into Claude Projects, Cursor rules or a custom GPT. To let an assistant *operate* a running engine
(processes, incidents, messages), connect it over MCP: [Connect Claude Desktop](/guides/mcp-claude-desktop/).
