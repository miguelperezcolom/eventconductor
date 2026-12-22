# Season 2 · EventConductor deep dives

One short video per element of the graph editor's palette, plus one on what every working step reads and
writes. Owner's request, 2026-12-17. Same pipeline and rules as season 1 (`media/video-series`, see
[README.md](README.md)): English only for now, Kokoro `af_heart`, real product only — the palette and its
properties panel filmed in real Visual Studio Code with the EventConductor extension (this checkout's build packaged as a VSIX and installed into its own extensions folder, passed as `VSCODE_EXT_DIR`, so graph fixes are filmed before the plugins release; `VSCODE_EXT=dev` would put "[Extension Development Host]" in the title bar),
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
| 1 | 18 | **Inputs and outputs**: what a step reads, what it writes (`input` / `output`) | `take-deposit`: the worker gets amount, currency, reference, not the card | 1 |
| 2 | 19 | **ACTION**: handing work to a worker; retries and backoff | `room-key`: the key encoder is busy twice, the third try works | 1 |
| 3 | 20 | **CHOICE**: one way out, the most specific guard first, the default | `late-checkout`: gold → free, short → paid, else keep the luggage | 1 |
| 4 | 21 | **START and END**: triggers, several ends, an END that compensates | booking created by event / API | 2 |
| 5 | 22 | **FORK and JOIN**: in parallel, AND vs XOR joins | prepare the room: clean + minibar + welcome pack | 2 |
| 6 | 23 | **USER_TASK**, the thorough one: forms, assignment and candidate groups, escalation, timeout, completing from the forms console and over the API, the operator's Complete step | refund approval (links ch. 16) | 2 |
| 7 | 24 | **Incidents**: how they open and group, the Incidents page and detail, child-process reasons, retry from failure / retry from step / complete with a reason (audit), Retry all as a batch (progress, skip reasons), resolve or ignore, the `eventconductor.incidents.open` gauge in Prometheus/Grafana, REST/MCP | a failing worker in the series app (goes further than ch. 11) | 3 |
| 8 | 25 | **Workers I, writing one**: TaskHandler + TaskRegistration in a worker-api module, TaskFailure retryable or not, idempotency | the series app's handlers | 3 |
| 9 | 26 | **Workers II, connecting one**: embedded, Kafka, remote over HTTP long-poll, gRPC, SSE, Python (sdks/), the orchestrator's built-in workers; when to pick each; signed task assertions and on-behalf-of tokens in brief | the same handler on each transport | 3 |
| 10 | 27 | **TIMER**: wait for a moment or a duration; deadlines | balance reminder before arrival | 4 |
| 11 | 28 | **WAIT_FOR_MESSAGE**: wait for the world; correlation | the guest's flight lands | 4 |
| 12 | 29 | **TRANSFORM**: shape data without a worker | build the welcome message | 4 |
| 13 | 30 | **RULE**: business rules out of code | room-upgrade eligibility | 5 |
| 14 | 31 | **HTTP_CALL**: call an API: connections, credentials, mapping | the hotel API | 5 |
| 15 | 32 | **PUBLISH_EVENT and SEND_MESSAGE**: tell the world | booking confirmed event | 5 |
| 16 | 33 | **REPLY**: answer a synchronous caller | room quote | 6 |
| 17 | 34 | **PROCESS**: a child process, forEach over rooms | group arrival | 6 |
| 18 | 35 | **LLM_CALL and AGENT**: AI in a step, with a typed answer | special request | 6 |
| 19 | 36 | **DYNAMIC**: steps generated at run time | `room-setup`: the extras a guest asks for | 7 |
| 20 | 37 | **LOCK and UNLOCK**: one at a time | `last-suite`: the last room of a type | 7 |
| 21 | 38 | **CONTINUE_AS_NEW**: long-lived processes that stay small | `member-account`: one run per month | 7 |
| 22 | 39 | **Relations**: sequence, compensation, on timeout, loop back | `spa-visit`, its relations drawn live | 7 |
| 23 | 40 | **How EventConductor is tested**: the chaos campaign (DBs × modes × transports, seeded faults, invariants, soak), `scripts/chaos/run.sh`, the CI tiers, a pointer to ch. 12 for testing your own workflows. Recorded **last**, only after 2.53 is released and #867 is merged with the campaign clean | the campaign itself | 8 |
| 24 | 41 | **Security 1 · How EventConductor is built securely**: the four requirement questions, the trust boundaries, the checks main requires, the weekly scans, an honest NIST SSDF map (done / next) | no app: SDL guide + branch protection, real output | 9 |
| 25 | 42 | **Security 2 · Reporting a vulnerability, and how advisories work**: SECURITY.md (private reporting, 72 h, CVSS, 7/30/90), report → private fix → release with neutral commits → advisory without a recipe → CVE, supported versions | no app: SECURITY.md + published advisories (state=published only) | 9 |
| 26 | 43 | **Security 3 · Verifying a release**: cosign verify + digest pinning, gh attestation verify on the runner jar, Trivy on the image SBOM, the `.sha256` | no app: the published 2.55.0 release, verified for real | 9 |
| 27 | 44 | **Security 4 · Secure defaults: secrets, sign-in, who a process runs for**: nobody anonymous, a literal credential refused at load and a secret refused for an absolute URL (released runner), the initiator, signed tasks, on-behalf-of, the laptop switches | no app: the released 2.55.0 local runner on two definitions next to the script | 9 |

Incidents, workers and testing were added by the owner on 2026-12-18. Incidents is brought forward to batch 3.

Batches of three. The owner approved the style on 2026-12-18, so each batch is now published without waiting for a review. Order may change if an
element changes in a release (re-record against the release it ships in: `recordedOn`).

## Batch 1 — added to the series app

- `workflows/take-deposit.ec.yaml`, `workflows/room-key.ec.yaml`, `workflows/late-checkout.ec.yaml`
- `workers/DeepDiveHandlers.java` (deterministic workers), `fakes/FakePaymentProvider.java`
  (`GET /fake/payments/last` — what the deposit worker received, to show what crossed)

## Batch 9 — security (owner, 2026-12-22)

Four chapters from the secure-development-lifecycle work (`design/secure-development-lifecycle.md`), English (ES narration
written too, in `script.json`), no app: terminal scenes run real commands — the SDL guide, `SECURITY.md`, GitHub's branch
protection and published advisories, the published 2.55.0 release (cosign, gh attestation, trivy) and the released local
runner. Each chapter has `FACTS.md` and a `linkedin.md` with the EN and ES post **drafts** (never posted by an agent; the
coordinator publishes once the video is public). Same publishing rule as the season: unlisted → docs embed PR → public →
LinkedIn. Needs on the recording machine: `gh` signed in as the owner (branch protection is owner-readable), `cosign`,
`trivy`, Java 21, network.

| Ch. | Status (2026-12-22) |
|---|---|
| 41–44 | rendered EN from the SDL PR's branch (`build/out/ch41-en.mp4` … `ch44-en.mp4`), frame-checked; NOT uploaded |

Docs pages to embed them: 41 `guides/secure-development-lifecycle`, 42 the Response section of the same page (or the new
Security overview), 43 `guides/verifying-releases`, 44 `guides/security-defaults`.
