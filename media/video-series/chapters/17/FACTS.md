# Chapter 17 — facts checked

| Claim | Source |
|---|---|
| New in 2.52 | CHANGELOG `[2.52.0]` → Added, "Namespaces" |
| A namespace is one line of the definition; without one a definition is global | guides/namespaces.md "Declaring one"; `WorkflowDefinition.namespace()`; `NamespacePolicy.normalise` (blank → null = global) |
| Processes belong to it, read through the definition; human tasks carry it | guides/namespaces.md:36-40; `NamespaceAccess.namespaceOf` (definition lookup); real run: `GET /forms/api/tasks` → `"namespace":"housekeeping"` |
| The workflow list shows a Namespace column; its search matches the namespace | `WorkflowDefinitionRow` namespace column; `WorkflowDefinition.searchableText` includes it; real browser (search "finance" → Refund approval) |
| Processes list has a Namespace filter beside status, tag, definition | `ProcessFilters` (namespace field); real browser filter menu |
| REST: `?namespace=` on processes and tasks; `-` asks for none | guides/namespaces.md "Filtering"; `NamespacePolicy.NO_NAMESPACE`; real runs (`namespace=finance` → REFUND-31, `namespace=-` → CLEAN-204, tasks `namespace=housekeeping` → ROOM-204) |
| MCP tools take the same filter | guides/namespaces.md table (listProcesses / searchTasks `namespace`); `WorkflowMcpTools`, `FormsMcpTools.searchTasks` |
| Filtering hides nothing; isolation = `workflow.security.namespaces.enabled=true` | guides/namespaces.md "Isolation"; `NamespaceAccess` constructor; `NamespacePolicy(enabled)` |
| A role or scope `namespace:<name>` grants it; `namespace:*` all | `NamespacePolicy.canSee` / `GRANT_PREFIX` / `ALL` (roles and scopes both) |
| What has no namespace stays everyone's; the engine's own work sees everything | `NamespacePolicy.canSee` (ns null → true; `AuthorizationContext.isSystem` → true); guides/namespaces.md:66, :72 |
| Hana sees CLEAN-204 + ROOM-204, Felix CLEAN-204 + REFUND-31 | real runs, REST and console (tokens hana `namespace:housekeeping`, felix `namespace:finance`) |
| Test tokens are a laptop-only switch | series app application.properties (`workflow.security.trust-forwarded-token=true`, "NEVER in anything reachable from a network"); `scripts/token.sh` |
| Hana's inbox: one task | real browser (Forms → Tasks); `TaskVisibility` namespace check |
| A task admin is an admin only within the namespaces it is granted | guides/namespaces.md:72-73; `TaskCallers` (namespaces applied to admins too) |
| Hidden process missing from listings; by id refused 403 naming `namespace:finance` | `NamespaceAccess.narrow` / `refuseIfHidden`; real run: `{"status":403,"detail":"Caller 'hana' may not read process '…': missing role(s) [namespace:finance]"}` |
| Starting, cancelling, retrying refused the same way | guides/namespaces.md:68-70; `ProcessOperationsService.authorize` → `refuseIfHidden`; real run: anonymous start of refund-approval → 403 `missing role(s) [namespace:finance]` |
| Console refuses with a message saying why | real browser: "Not allowed — Caller 'hana' may not view process …"; needs PR #814 (`ConsoleRefusals`), found while recording — before it the console showed "Something went wrong" |
| Not a separate database; one engine per tenant for hard separation | guides/namespaces.md "What a namespace is not" |
