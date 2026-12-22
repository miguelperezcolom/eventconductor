# Chapter 16 — facts checked (against 2.52.0, main 0aa26c24)

| Claim | Source |
|---|---|
| New in 2.52: `output` fields and fields that start from the process's values | `CHANGELOG.md` [2.52.0] Added, l. 18 |
| The USER_TASK hands the task every process variable; matched by field id = variable name | `doc/.../guides/form-definitions.md` 193–203; `TaskFormValues.java` 18 |
| `output: true` shows the variable of the same id, read-only | form-definitions.md 199–201; filmed (Guest, reason as read-only text) |
| Never submitted: a value posted under its id is dropped, like an undeclared name | `FormSubmission.java` 79–82; filmed over the API (REFUND-17 keeps guest "Bruno Costa") |
| It cannot be `required` | CHANGELOG l. 18; form-definitions.md 84, 201; `FormSubmission.java` 102, `Task.java` 185 |
| An input field whose id matches a variable starts from its value | form-definitions.md 202–203; `TaskFormValues.java` 51–62; filmed (amount starts at 180) |
| What the manager leaves is submitted; the process goes on at once | filmed: REFUND-16 COMPLETED, variables amount=120, approved=true |
| Task inbox Forms → Tasks → Run → Claim → Complete | chapter 7 (same console); `doc/.../guides/user-tasks.md` |
| `trust-forwarded-token` is laptop-only | `examples/video-series/src/main/resources/application.properties` (forms section) |
| Not said: "an answer already saved on the task wins" (true, CHANGELOG l. 18, left out for length) | — |
