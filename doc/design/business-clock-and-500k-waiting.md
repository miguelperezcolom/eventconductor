# Design note: a business clock, and a scale proof for 500k waiting processes

Status: proposal, no code. Two gaps found by an external evaluation of EventConductor for operations software that
runs on a business date (hotels, airlines, banks, logistics): **E-01** — timers that run on a business date
advanced by an explicit event rather than on the wall clock; **E-13** — evidence that the engine holds a large
population of processes that mostly *wait* (hundreds of thousands, for weeks) and wakes them on time.

---

## E-01 — Business clock

### The problem

Many businesses do not move from one day to the next at midnight. A property, a branch or a warehouse *closes* its
day — an end-of-day run that posts charges, rolls over availability and prints the reports — and only then is
it "tomorrow". The close can happen at 02:30 one night and 05:10 the next, can be late, and can be re-run. Rules
are written in business days: "the deposit is due 3 business days before arrival", "release the unpaid option at
the close of the day before arrival", "chase the invoice on the 5th business day".

Today a `TIMER` or a `deadline` waits for a wall-clock moment (`duration`, `until: {date, at, zone}`). Mapping a
business date to a wall-clock instant is a guess (the close time varies); if the close is late the timer fires
too early, on the wrong day's data. The workaround — a `WAIT_FOR_MESSAGE` per process for an "end of day" message
fanned out by the application — means the application has to know every waiting process.

### Model

- A **business clock** is a named scope with a current business date: `property:H042`, `branch:LIS`,
  `ledger:EU`. Many processes share one clock; the scope is evaluated per process (JEXL), so one definition
  serves every property.
- The date moves **only** when told: `POST /workflow/api/business-clocks/{scope}/advance {to, reason}`, the same
  as an MCP tool and a CloudEvent (`io.eventconductor.business-date.advanced`, data `{scope, to}`) on a
  configured destination, so the end-of-day job can publish it. Advancing is idempotent (to a date ≤ the current
  one: no-op, reported) and audited (who, when, from, to). Skipping days is allowed (`from` 20th, `to` 22nd);
  every business date in between counts as passed.
- A clock that was never advanced has no date: timers on it wait. A clock can be **seeded** (`PUT …/{scope}
  {date}`) when a property goes live.
- Optional `calendar` per clock (non-business days) for `businessDays` arithmetic; without one every day is a
  business day.

### In definitions

```yaml
businessClock: "'property:' + propertyId"      # definition default; a step may override
steps:
  - id: wait-deposit-due
    type: TIMER
    name: Wait until the deposit is due
    until: { businessDate: "${arrivalDate}", offsetDays: -3 }    # fires when the clock reaches it
  - id: confirm
    type: USER_TASK
    name: Confirm the booking
    deadline: { businessDays: 2 }                                 # two closes after it started
    onTimeoutStepId: remind
```

- `until.businessDate` (+ `offsetDays`, or `offsetBusinessDays` with a calendar) and `after: {businessDays: n}`
  on `TIMER`; the same forms for `deadline` and escalations.
- The timer is **due when the clock's date is ≥ its target date**, i.e. at the advance that crosses it — never
  between two advances. Several targets crossed by one advance fire in target order.
- `${businessDate}` (the scope's current date) is readable in templates and guards.
- Mixed use stays possible: a step can have a wall-clock `timeout` (a technical guard) and a business `deadline`.

### Engine

- **Storage.** `business_clock(scope PK, current_date, updated_at, updated_by)` and a **business-date wait**
  table `business_wait(step_execution_id PK, process_id, scope, target_date)` with an index on
  `(scope, target_date)`. Waits are written in the transaction that starts (or re-arms) the step, like a message
  subscription — not in `deadline_at`, which stays wall-clock and keeps its index lean.
- **Advance.** Under the clock's row lock: store the new date, then page through
  `business_wait WHERE scope = ? AND target_date <= ?` in batches (e.g. 500) and hand each step to the same
  wake-up path as a due timer (per-process lock, step completes or times out). The advance returns once the new
  date is stored; the wake-ups drain asynchronously and are idempotent (a step that is no longer waiting is
  skipped), so a crash mid-drain resumes from the table. Progress is visible (`GET …/{scope}`: date, waits left
  to wake).
- **Re-arming.** When the variables a target reads change (an arrival date moves), the wait is recomputed, as
  wall-clock deadlines are today; a target already ≤ the current date fires at once. With E-05 (forEach re-plan),
  a per-item business timer follows its item.
- **Kafka/sharded.** The advance is broadcast (one record per scope on the upstream topic); each shard drains its
  own waits. The clock row lives in the shared store, or is replicated per shard by the same event.
- **Test kit.** `runtime.advanceBusinessDate("property:H042", LocalDate)` next to `advanceTime`.
- **Console.** Business clocks page (scope, date, last advance, waiting steps); a step's "waiting for business
  date 2027-03-14 on property:H042".

### Open questions

1. Per-scope time zone for `at:` on a business date (fire at the close, or at 09:00 local after it)? Proposed:
   v1 fires at the close only; an `at` is a wall-clock timer chained after it.
2. Rolling back a business date (a re-run close): refused in v1; timers that fired stay fired.
3. Should `deadline: {businessDays}` count the start day? Proposed: no — "2 business days" = the second close
   after the step started.

---

## E-13 — Scale proof: 500k waiting processes

### What we claim today, and what is missing

The reliability runs (Kubernetes, `modules/workflow-benchmark`) prove conservation and exactly-once at millions of
processes that **run through** (seconds to minutes each). What has not been shown is a large population that
**waits**: 500k processes parked for weeks on timers, messages and human tasks, woken in bursts (a business-date
close, a campaign deadline) — the profile of a reservation or billing system.

By construction a waiting process costs a few rows and nothing in memory: a timer is a `deadline_at` on its step
(indexed, `idx_step_exec_deadline`), a message wait a materialised subscription (indexed by name and key), a user
task a row. The proof has to show that the costs which *do* grow with the population stay flat or bounded.

### Workload

A generator (new `bench.workload=waiting` in `workflow-benchmark`) creates 500k processes over ~2 hours from four
definitions, each with a business key and realistic variables (~2 KB):

| Share | Definition | Waits on |
|---|---|---|
| 40% | deposit schedule (forEach of 1–4 dated timers, E-05 re-plan on 10% of them) | TIMERs spread over 60 days, 5% due in a single minute (a burst) |
| 30% | booking option | `WAIT_FOR_MESSAGE` with a 7-day `deadline`; 50% of messages arrive, 2% before the wait (E-07 buffer) |
| 20% | approval | `USER_TASK` with an escalation after 2 days |
| 10% | nightly reconciliation children | one cron start per scope, `overlap: skip` (E-02/E-11) |

Clock: the engine clock is moved (`EngineClock` offset in the benchmark image) so 60 days pass in ~6 hours,
with real wall-clock bursts at the chosen instants.

### Measurements and pass criteria

| # | Measure | Pass |
|---|---|---|
| S1 | Timer scan (`findDue`) p99 at 500k live deadlines, idle and during a burst | < 50 ms idle; the scan pages, never loads the population |
| S2 | Burst: 25k timers due in the same minute | all fired within 5 min at 4 orchestrators; none early; none twice (R4) |
| S3 | Message correlation p99 with 150k open subscriptions | < 20 ms end-to-end added by correlation; buffered messages taken exactly once |
| S4 | Orchestrator heap and CPU at rest with 500k waiting | flat vs 0 waiting (± 10%); no per-process memory |
| S5 | Cold start / failover of an orchestrator with 500k waiting | ready < 60 s; no scan of the population at start; no lost wake-ups |
| S6 | DB footprint and index sizes (step, subscription, outbox, process index) | reported per 100k; outbox drains to empty at rest |
| S7 | Console and REST listing (process index) filtered by definition/status/search attribute | p95 < 500 ms at 500k |
| S8 | Retention purge of the completed half (250k) while 250k still wait | no wake-up latency regression (S1/S3 during the purge) |
| S9 | Invariants of the reliability harness (R1–R7) at the end of the run | PASS |

Each run is repeated on PostgreSQL (primary) and on one of MariaDB/Oracle/MongoDB in turn; results go to
`doc/src/content/docs/guides/performance.md` with the cluster shape, as the existing runs do.

### Plan

1. **Generator + verifier** (`waiting` workload, reconciler extended: "every timer fired once, not before its
   moment", "every message correlated or timed out"). Compose first at 50k to shake out the harness.
2. **Explain plans** for `findDue`, subscription lookup, process-index listing at 500k rows; fix any sequential scan
   before the cluster run (indexes are covered by the vendor-migration twins rule).
3. **Cluster run** on the dedicated nodes used for the scale-validation runs (4 orchestrators, 3-broker Kafka,
   managed PostgreSQL), S1–S9, then the same with an orchestrator killed during the burst (S2/S5 under chaos).
4. **Publish** the numbers and the knobs that matter (scan interval, batch sizes, pool sizes), and turn the 50k
   compose variant into a nightly job so regressions show up.

Expected findings to watch: burst wake-ups contending on the per-process lock table, `findDue` page size vs scan
interval at 25k due, process-index write amplification during the burst, and Kafka-mode partition skew when one
business key range dominates.
