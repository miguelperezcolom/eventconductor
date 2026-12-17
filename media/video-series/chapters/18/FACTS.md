# Chapter 18 (deep dive 1) — facts checked (against main, 2.53 in progress)

| Claim | Source |
|---|---|
| By default a working step's worker gets every variable and everything returned is written back | `doc/.../guides/step-inputs-and-outputs.md` l. 6; `reference/step-types.md` ACTION |
| `input` = what the worker receives, nothing else; `output` = what reaches the process, nothing else | step-inputs-and-outputs.md "Input"/"Output" |
| A value that is exactly one `${…}` keeps its type; text around makes a string | step-inputs-and-outputs.md "Input" |
| Output values are expressions over what the step returned (`id`, `now`) | step-inputs-and-outputs.md "Output" table |
| A value that renders to null fails the step; an output that is null fails it | step-inputs-and-outputs.md "Input" last ¶, "Output" |
| On ACTION, USER_TASK, RULE, PROCESS only | step-inputs-and-outputs.md "Validation" |
| The panel has Input and Output → process variables tables | filmed (VS Code extension 0.6.0) |
| Provider received only amount, currency, reference | filmed: `GET /fake/payments/last` |
| Process got depositId and depositTakenAt; status/providerTrace absent | filmed: `scripts/variables.sh DEP-1` |
| Values are stored as text (amount shows "120") | step-inputs-and-outputs.md "Input": "numbers and booleans as their text" — not said in the narration |
