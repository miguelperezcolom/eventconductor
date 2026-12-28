---
title: Rule Definitions
description: Defining business rules (expression rules and decision tables) in the EventConductor rule engine. Supports JSON and YAML.
---

The rule engine is the **catalog** of business rules: it stores, validates, versions and serves rule definitions — it does not execute them. Evaluation happens in the embeddable [rule runtime](/guides/rule-evaluation/), wherever your data lives.

Rules can be written in **JSON** or **YAML** (`.json`, `.yaml`, `.yml`, or `.rule.yaml` — the older `.ecrule` is read too — which the IDE plugins highlight and validate against the rule schema), stored in version control, and referenced by `RULE` steps in workflow definitions. They can be imported from Git at startup, on demand via the MCP tool `importRulesFromGit`, or automatically via a **GitHub webhook** (`POST /rules/webhooks/github`, HMAC-signed with `rules.git-import.webhook-secret`).

There are two rule types:

- **`expression`** — a `when` condition plus `then` output assignments, all in [JEXL](https://commons.apache.org/proper/commons-jexl/) (the same expression language used by workflow step preconditions).
- **`decision-table`** — input/output columns and rows of cases, with a `FIRST` or `COLLECT` hit policy.

The sandbox is the same one, too: a rule catalogue is untrusted input for the same reasons a
workflow definition is, and it evaluates on the same threads. What an expression may contain — and
in particular which regular expressions `=~` accepts — is listed under
[What an expression may contain](/guides/workflow-definitions/#what-an-expression-may-contain).

## Expression rules

```yaml
id: high-value-order
name: High value order approval
description: VIP orders over 100 get a discount and need approval
type: expression
salience: 10
tags: [orders]
when: "order.total > 100 && customer.category == 'VIP'"
then:
  - name: discount
    expression: "order.total * 0.1"
  - name: approvalRequired
    expression: "true"
```

If `when` is omitted the rule always matches. Each `then` assignment produces one output, evaluated against the facts.

## Decision tables

```json
{
  "id": "shipping-costs",
  "name": "Shipping costs",
  "type": "decision-table",
  "hitPolicy": "FIRST",
  "inputs": ["customer.category", "order.total"],
  "outputs": ["shippingCost", "courier"],
  "rows": [
    { "when": ["VIP", "*"],     "then": ["0",  "'express'"]  },
    { "when": ["*",   "> 100"], "then": ["5",  "'standard'"] },
    { "when": ["*",   "*"],     "then": ["10", "'standard'"] }
  ]
}
```

Each row's `when` has one cell per input, and its `then` one JEXL expression per output.

**Cell semantics** (compiled to JEXL against the input column):

| Cell | Meaning |
|---|---|
| `*` or blank | always matches |
| `> 100`, `>= 10`, `< 5`, `<= 1`, `!= 0`, `== 3` | comparison against the input |
| `100`, `99.5` | numeric equality |
| `'express'` | equality, as written |
| `VIP` | string equality |

A cell is a **number** when it is a plain decimal literal — an optional minus, digits without a leading zero, an optional fraction: `100`, `-3`, `99.5`, `0.50`. Anything else is text: `12F` and `12D` (two seats, not the Java float 12.0 twice), `0123` (a code keeps its zeros), `1E5`, `NaN`. Process variables are typed by the same test before the rule sees them (see [Rule evaluation](/guides/rule-evaluation/#facts)), so a cell and a variable holding the same text are always the same kind of value, and a text equals a number only when it is that number written plainly: the row for `0123` does not answer `123`, nor the other way round. An operator cell asks for a number and still reads one leniently: `> 5000` matches the zip code `08001`.

:::caution[After an operator, quote the text]
What follows an operator is an expression, so there a word is the name of a variable: `!= GOLD` compares with a variable called `GOLD`, and when the process has none it matches every category, `GOLD` too. Write `!= 'GOLD'`. A date is the same: `>= '2026-01-01'`, since without quotes it is a subtraction. `GOLD` alone, with no operator, is the text.

A table that compares with a word that is not one of its `inputs`, or with a date outside quotes, is saved with a warning: in the rule's page, in the answer of the MCP tools `validateRule` and `saveRule`, and in the log, which is where an import says it. It is not refused, because a cell may compare with a process variable the table does not declare: `<= creditLimit`.
:::

**Hit policies:**

- `FIRST` (default): the first matching row wins; its outputs are the result.
- `COLLECT`: all matching rows are gathered; the merged outputs are last-write-wins in row order, and every row's outputs are also available individually in the evaluation result.

## Top-level fields

| Field | Type | Description |
|---|---|---|
| `id` | string | Unique identifier. Generated when a rule is saved without one; a rule **imported from a repository** without one is given an id derived from its path relative to the scan root — `pricing/discount.json` becomes `pricing.discount` — so the next import updates it rather than adding a copy. A rule invoked by a `RULE` step is better off declaring one. |
| `name` | string | **Required.** Human-readable name. |
| `description` | string | Optional description. |
| `type` | string | **Required.** `expression` or `decision-table`. |
| `version` | integer | Definition version number. |
| `salience` | integer | Priority for group (tag) evaluation: higher runs first. |
| `tags` | string[] | Tags for evaluating groups of rules together. |
| `when` / `then` | — | Expression rules only. |
| `inputs` / `outputs` / `rows` / `hitPolicy` | — | Decision tables only. |

Definitions are validated on save against the JSON schema (`rule-schema.json`) plus semantic checks: row arity must match `inputs`/`outputs`, and every expression must parse as valid JEXL.

## Storage, API and UI

- `rules.persistence=memory` (default), `jpa` or `mongo` (collection `ec_rule`; needs `spring.mongodb.uri`).
- Read API for remote runtimes: `GET /rules` (optional `?tag=`), `GET /rules/{id}` — and the same over **gRPC** (`RuleService.GetRule` / `ListRules`) when `rules.grpc.enabled=true` (port `rules.grpc.port`, default 9090; off by default). The gRPC API is **plaintext and unauthenticated** — anyone who reaches the port reads every rule — so enable it only behind mTLS from a service mesh and a network policy; the REST read API sits behind the application's authentication.
- Management UI at `/_rules` (Mateu), with the definition editable as JSON/YAML.
- MCP tools: `listRules`, `getRule`, `saveRule`, `validateRule`, `deleteRule`, `evaluateRule`, `importRulesFromGit`.
- On every save/delete in Kafka mode the catalog emits `RulePublished` / `RuleDeleted` on the `rules` destination, so remote runtimes refresh their caches instantly.

:::caution[Known issue in Kafka mode, up to 2.57.0]
Saving or deleting a rule from the rules screens, through MCP or by an import stores the change, but the remote runtimes are not told: the screen says "Something went wrong", and a runtime keeps using the rule it has cached until `rules.cache.ttl` runs out (5 minutes by default). Fixed in 2.58.0. Memory and embedded modes are not affected.
:::

## Importing from a directory

Rules already on disk — mounted into the container, checked out beside the app, written by whatever
generates them — are imported at startup from the directories you name:

```yaml
rules:
  directory-import:
    directories:
      - /definitions/rules
```

Each directory is scanned recursively, and every file with a `name` and a known rule `type` is
imported. Rules removed from the directory are **deleted** on the next import, tracked separately
per directory, and only ever rules that this import created.

It is the same import the Git one runs — a clone is a directory — which is the point of it existing.
Rules had no such place before, so the one filter they had drifted from the two that workflows and
forms share: `.ecrule` ended up declared in the engine's shared extension list and in the Maven
plugin's copy of it, and read by neither the engine nor either IDE plugin.

## Git import

```yaml
rules:
  git-import:
    # webhook-secret: mysecret   # for the GitHub webhook: without it an unsigned webhook is refused (401)
    #                            # unless Spring Security protects the app or workflow.message-api.allow-anonymous=true
    repositories:
      - url: https://github.com/your-org/your-rules-repo.git
        branch: main
        # username / password for private repos
```

At startup (and on webhook or MCP request) every `.json`/`.yaml`/`.yml`/`.ecrule` file with a `name` and a rule `type` is validated and upserted into the catalog. It is the file's *content* that decides — a repository holding workflows next to rules is harmless whatever the files are called.
