---
title: Transforming Data
description: Reshape a process's data without a worker — the TRANSFORM step and the function library (map, filter, sum, groupBy, formatDate…) every template and guard can call.
---

Integration flows are half data shaping: total an order, keep the VIP lines, group guests by country, format a date for an email. EventConductor does that in the engine, with no worker and no code to deploy:

- the **`TRANSFORM` step** computes process variables from the process's state;
- the **function library** — `map`, `filter`, `sum`, `groupBy`, `formatDate` and the rest — is available in every [payload template](/guides/payload-templates/) and every guard, not only in `TRANSFORM`.

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/yfM10E916E4" title="EventConductor deep dive · TRANSFORM: shape data without a worker" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 12 (1:54) · English, with English and Spanish subtitles</p>
</div>

## The TRANSFORM step

```yaml
id: order-summary
name: Summarise an order
version: 1
steps:
  - { id: start, type: START, name: Start }
  - { id: fetch, type: ACTION, name: Fetch the order, topic: orders, preconditionStepId: start }
  - id: shape
    type: TRANSFORM
    name: Prepare the summary
    preconditionStepId: fetch
    set:
      total:     "${sum(items, i -> i.price * i.qty)}"
      vipItems:  "${filter(items, i -> i.price > 100)}"
      byCountry: "${groupBy(guests, g -> g.country)}"
      title:     "Order ${orderId} · ${formatDate(placedAt, 'dd MMM yyyy')}"
    unset: [rawResponse]
  - { id: end, type: END, name: End, preconditionStepId: shape }
```

- **`set`** — variable name → [structured template](/guides/payload-templates/#structured-templates--json-with-typed-leaves). A leaf that is exactly one `${…}` keeps its type; text around expressions makes a string. Lists and maps are stored as JSON text, like a worker's output, so a later template reads `${vipItems}` back as a list.
- **`unset`** — variables to remove from the process: large intermediates (a raw API response) that no later step needs. Applied after `set`.
- At least one of the two.

`set` here takes **templates** (`"${sum(items, i -> i.price)}"`, or text around expressions), like every other payload a step builds. A definition's [process updates](/guides/updating-running-processes/) also have a `set:`, which takes **bare JEXL expressions** (`note: "payload.note"`) — the two are different blocks.

**How it runs.** Engine-internal, like `REPLY`: the step completes in the step-over that reaches it — no dispatch, no worker, no topic — so a `TRANSFORM` costs nothing on the [synchronous fast path](/guides/synchronous-invocation/). Every value is rendered before anything is written: the variables change together or not at all.

**Failures are loud.** A value whose expression fails, or that renders to `null`, fails the step (`ERROR`) at once and opens an incident. It is not retried automatically — rendering the same state again gives the same answer — so fix the data (for example with *Set variables*) and retry the step. A `null` is refused because in a `TRANSFORM` it is almost always a misspelt variable; to remove a variable, `unset` it. The step's log says which entry failed and why:

```text
TRANSFORM step Shape: set.greeting rendered to null — is a variable it reads missing or misspelt?
```

**Rules**, checked when the definition is imported and by [`eventconductor:validate`](/reference/maven-plugin/):

- names are identifiers (`[A-Za-z_][A-Za-z0-9_]*`), not starting with `__` (the engine's own variables) and not `process`, `step`, `now` or `businessKey` (names every template already reads);
- a name is not both in `set` and in `unset`;
- no `forEach` on a `TRANSFORM` — an iteration never writes the process; map over the list inside `set` instead (`${map(items, i -> …)}`);
- `set` and `unset` belong to `TRANSFORM` only.

In the graph editor, a TRANSFORM step's panel lists its `set` entries as rows: the variable on the left, its template on the right. **＋ var** inserts a known process variable at the caret. A last empty row adds an entry, ✕ removes one, and **Unset** takes a comma-separated list. A structured value (a map or a list) is shown read-only; edit it in the YAML.

## The function library

Called without a prefix, from any `${…}` in a definition — `TRANSFORM`, `REPLY`, `HTTP_CALL` bodies, `PUBLISH_EVENT` payloads, `LLM_CALL` prompts, trigger variables — and from guards and link conditions.

**Process variables are text.** A variable that holds a JSON array or object is read as that structure wherever a list or a map is expected, and text that reads as a number is a number: `sum(items, i -> i.price)` works on the `items` a worker reported.

### Lists

| function | result |
|---|---|
| `map(list, x -> …)` | each item through the function |
| `filter(list, x -> …)` | the items the function is truthy for |
| `find(list, x -> …)` | the first such item, or `null` |
| `count(list)`, `count(list, x -> …)` | how many items (that match) |
| `sum(list)`, `sum(list, x -> …)` | the sum — exact decimals, `0` for none |
| `min` / `max(list)`, `min` / `max(list, x -> …)` | the smallest / largest item (by the function); numbers compare as numbers |
| `sortBy(list, x -> …)`, `sortBy(list, x -> …, 'desc')` | sorted by the function, stable, nulls last |
| `groupBy(list, x -> …)` | a map: the function's text → the items with it, in order of first appearance |
| `distinct(list)`, `distinct(list, x -> …)` | without repeats (of the function), first kept |
| `flatten(list)` | a list of lists made one list (one level) |
| `chunk(list, n)` | lists of `n` items |
| `join(list, separator)` | the items' text joined |

### Maps

| function | result |
|---|---|
| `keys(map)`, `values(map)` | in order |
| `pick(map, 'a', 'b')`, `pick(map, ['a', 'b'])` | only those keys |
| `omit(map, 'raw')` | without those keys |
| `merge(a, b, …)` | shallow merge, later keys win |

### Dates

Values are ISO text — an instant (`2026-12-06T09:30:00Z`), a date-time with or without offset, a date — or epoch milliseconds, as a number or as a text of thirteen digits. Patterns are `DateTimeFormatter` patterns, in English.

| function | result |
|---|---|
| `formatDate(value, 'dd MMM yyyy')`, `formatDate(value, pattern, 'Europe/Madrid')` | formatted, in UTC or the given zone |
| `parseDate(text, 'dd/MM/yyyy')`, `parseDate(text, pattern, zone)` | ISO: a date, or an instant when the pattern has a time |
| `addDuration(value, 'P2D')` | moved by an ISO-8601 period (`P1D`, `P1M`, `-P1W`) or duration (`PT90M`, `P1DT12H`), same kind back; a date takes periods only |

### Text and JSON

| function | result |
|---|---|
| `lower`, `upper`, `trim` | as named |
| `split(text, ',')` | parts around a literal separator, empty parts kept |
| `regexReplace(text, pattern, replacement)` | every match replaced (`$1` for a group); RE2 syntax, linear time — no lookaround or backreferences |
| `jsonParse(text)`, `jsonStringify(value)` | JSON in and out. What is structure already, as a variable that holds JSON is, `jsonParse` returns as it is |
| `urlEncode(text)` | percent-encoded for a path segment, a query or a form value (a space is `%20`) |
| `formEncode(map)` | an `application/x-www-form-urlencoded` body: nested maps and lists in brackets (`metadata[bookingId]=B-1`), null members left out, members in the order they are written (the map literal, the connector, the JSON) — the same text on every render |
| `base64(text)` | the text's UTF-8 bytes as base64 |
| `uuid()` | a random UUID |

### Lambdas

`i -> i.price * i.qty` and `(a, b) -> …` are allowed **only as an argument of a library function**. A lambda anywhere else — called directly, put in a list or a map, passed to a method, returned from another lambda — is refused on import and by the Maven plugin:

```text
step 'shape' set.total expression has a lambda outside the argument list of a library function; a lambda (x -> …) may only be passed to a library function such as map, filter, sum or groupBy
```

That is what keeps the sandbox loop-free: a lambda is only ever called by the library, once per item of a list it was given, so no expression can recurse. A lambda reads its own parameters and the process's variables: `filter(items, i -> i.price > threshold)`.

An interpolated string (JEXL's text between backquotes) is refused for the same reason — it is a second expression the check would not see into. Build text with `+`.

### What one expression may cost

Loop-free is not the same as cheap: `map(1..9, a -> map(1..9, b -> …))` eight levels deep is forty-three million calls, and `sum(1..2000000000)` is two thousand million numbers. So every evaluation — a guard, each `${…}` of a template, a rule expression — runs against a **work budget**, and an expression that spends it fails as one that could not be evaluated (the guard does not hold, the template does not render):

| | Counts | Limit | JVM system property |
|---|---|---|---|
| **Steps** | one per item a library function reads from a list, a map or a range, and one per lambda call — nested lambdas multiply against the same budget, and a range is charged for its size before anything is read from it | 1,000,000 | `eventconductor.expression.max-steps` |
| **Text** | the characters of all the text the expression produces: `+` concatenations, what functions and string methods return, JSON it parses or writes, and what a list or a map it returns would serialise to | 16,777,216 (16 times the longest variable value) | `eventconductor.expression.max-text` |
| **Time** | CPU time of the evaluating thread (wall-clock time where the JVM cannot measure it) | 2000 ms | `eventconductor.expression.max-millis` |

```text
${sum(1..2000000000)} could not be evaluated: template expression did more than 1000000 steps (one per item read by a function and one per lambda call; eventconductor.expression.max-steps) and was stopped
```

A list of twenty thousand rows filtered, sorted, grouped and summed is a few tens of thousands of steps. The numbers the library does exact arithmetic on (`sum`, `min`, `max`, `sortBy`) may have up to 1000 digits before or after the point.

### Methods on values

The values an expression handles are text, numbers, lists and maps, and it may call their methods — within limits, because `'ab'.repeat(2147483647)` and `name.matches('(.*a){25}')` are short too:

- **Text**: the methods that read or cut a string work as in Java (`startsWith`, `endsWith`, `contains`, `indexOf`, `substring`, `length`, `isEmpty`, `isBlank`, `trim`, `strip`, `toUpperCase`, `toLowerCase`, `equalsIgnoreCase`, `compareTo`, `charAt`, `concat`, …). `matches`, `replaceAll`, `replaceFirst` and `split` work too, but on the same linear-time engine and RE2 syntax as `=~` and `regexReplace` (no lookaround, no backreferences); `replace` and `repeat` run within the text budget. Anything else (`format`, `formatted`, `indent`, `intern`, `getBytes`, `chars`, …) is refused.
- **Lists, maps and ranges** are read-only: `size`, `isEmpty`, `contains`, `get`, `getOrDefault`, `containsKey`, `containsValue`, `keySet`, `values`, `entrySet`, `indexOf`, `getFirst`, `getLast`. `['ES', 'PT'].contains(country)` and `(1..5).size()` work on an array literal and a range. To build a new list or map, use the library (`map`, `filter`, `merge`, `pick`, …).
- **Numbers**: conversions and comparisons (`intValue`, `longValue`, `doubleValue`, `compareTo`, `abs`, `negate`, `signum`, `scale`, `stripTrailingZeros`, …). Arithmetic is the operators'.

A refused method fails the expression with a message that names it — it does not evaluate to null:

```text
the method formatted() of text is not available in an expression: use the function library (regexReplace, split, join, …) instead
```

## Transforming vs. a worker

Use `TRANSFORM` for pure reshaping of data the process already has. Reach for a worker (`ACTION`) when the step needs the outside world, a library the function list does not cover, or code that deserves its own tests and deployment. There is no general-purpose code step (JavaScript, Python) in the engine on purpose: the library covers data shaping, and workers in any language cover the rest.

## See also

- [Payload Templates](/guides/payload-templates/) — structured and text templates, what an expression sees.
- [Step Types → TRANSFORM](/reference/step-types/#transform).
- [Request / Response](/guides/request-response/) — `TRANSFORM` + `REPLY` answer a synchronous caller without any worker.
