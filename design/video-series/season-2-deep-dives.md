# Season 2 · EventConductor deep dives

One short video per element of the graph editor's palette, plus one on what every working step reads and
writes. Owner's request, 2026-12-17. Same pipeline and rules as season 1 (`media/video-series`, see
[README.md](README.md)): English only for now, Kokoro `af_heart`, real product only — the palette and its
properties panel filmed in real Visual Studio Code with the EventConductor extension from the Marketplace,
the run filmed in the console of the series app (`examples/video-series`), real terminal output.

## Format

- **1.5–3 minutes**, one idea per episode.
- **Shape:** what the element is for, in one sentence → it in the palette (section, search keywords) and its
  properties panel → the YAML it writes → a realistic hotel example run for real in the console → the one
  thing people get wrong → close with the guide.
- **Examples** follow the series' rule for guest-facing flows: never cancel behind the guest's back — notify,
  offer alternatives, let the guest or the staff decide.
- **Title:** `EventConductor deep dive · <element>: <what it does>`. Chapters numbered on from season 1
  (`media/video-series/chapters/18`…), a playlist of their own: **EventConductor deep dives** (manual order).
- **Publishing:** unlisted first; the owner watches the batch; then the docs embed PR, public, LinkedIn.
  The 2.53 "what's new" batch goes public before this season.

## The palette (plugins 0.6.0, `PALETTE_SECTIONS` in `eventconductor-workflow-graph.ts`)

| Section | Elements |
|---|---|
| Flow | START, END, REPLY, CONTINUE_AS_NEW |
| Work | ACTION, RULE, TRANSFORM |
| People & AI | USER_TASK, LLM_CALL, AGENT |
| Decisions & branches | CHOICE, FORK, JOIN |
| Waiting & time | TIMER, WAIT_FOR_MESSAGE |
| Integrations & messages | HTTP_CALL, SEND_MESSAGE, PUBLISH_EVENT |
| Composition | PROCESS, DYNAMIC |
| Concurrency | LOCK, UNLOCK |
| Relations | Sequence, Compensation, On timeout, Loop back |

Plus what the palette does not list but every author meets: step groups (season 1, chapter 15) and the
step's own fields (retries, timeout, deadline, compensation).

## Episodes

| # | Ch. | Episode | Example (series app) | Batch |
|---|---|---|---|---|
| 1 | 18 | **Inputs and outputs** — what a step reads, what it writes (`input` / `output`) | `take-deposit`: the worker gets amount, currency, reference — not the card | 1 |
| 2 | 19 | **ACTION** — handing work to a worker; retries and backoff | `room-key`: the key encoder is busy twice, the third try works | 1 |
| 3 | 20 | **CHOICE** — one way out, the most specific guard first, the default | `late-checkout`: gold → free, short → paid, else keep the luggage | 1 |
| 4 | 21 | **START and END** — triggers, several ends, an END that compensates | booking created by event / API | 2 |
| 5 | 22 | **FORK and JOIN** — in parallel, AND vs XOR joins | prepare the room: clean + minibar + welcome pack | 2 |
| 6 | 23 | **USER_TASK** — a person decides; candidate groups, forms | refund approval (links ch. 16) | 2 |
| 7 | 24 | **TIMER** — wait for a moment or a duration; deadlines | balance reminder before arrival | 3 |
| 8 | 25 | **WAIT_FOR_MESSAGE** — wait for the world; correlation | the guest's flight lands | 3 |
| 9 | 26 | **TRANSFORM** — shape data without a worker | build the welcome message | 3 |
| 10 | 27 | **RULE** — business rules out of code | room-upgrade eligibility | 4 |
| 11 | 28 | **HTTP_CALL** — call an API: connections, credentials, mapping | the hotel API | 4 |
| 12 | 29 | **PUBLISH_EVENT and SEND_MESSAGE** — tell the world | booking confirmed event | 4 |
| 13 | 30 | **REPLY** — answer a synchronous caller | room quote | 5 |
| 14 | 31 | **PROCESS** — a child process, forEach over rooms | group arrival | 5 |
| 15 | 32 | **LLM_CALL and AGENT** — AI in a step, with a typed answer | special request | 5 |
| 16 | 33 | **DYNAMIC** — steps generated at run time | per-room preparation | 6 |
| 17 | 34 | **LOCK and UNLOCK** — one at a time | the last room of a type | 6 |
| 18 | 35 | **CONTINUE_AS_NEW** — long-lived processes that stay small | loyalty statement | 6 |
| 19 | 36 | **Relations** — sequence, compensation, on timeout, loop back | reserve a stay | 7 |

Batches of three; each batch reviewed by the owner before the next is recorded. Order may change if an
element changes in a release (re-record against the release it ships in: `recordedOn`).

## Batch 1 — added to the series app

- `workflows/take-deposit.ec.yaml`, `workflows/room-key.ec.yaml`, `workflows/late-checkout.ec.yaml`
- `workers/DeepDiveHandlers.java` (deterministic workers), `fakes/FakePaymentProvider.java`
  (`GET /fake/payments/last` — what the deposit worker received, to show what crossed)
