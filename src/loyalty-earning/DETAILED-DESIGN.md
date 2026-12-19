# loyalty-earning — Detailed Design & User Guide

Self-contained companion to the [C4 L3 view](../../docs/c4/level-3-loyalty-earning.md). You should not
need to read the code to understand how earning evaluates rules and awards points.

---

> **[Policy controls](../../docs/dsl/business-policies.md).** Bank profiles select the published v2 policy at the transaction timestamp. The policy evaluator handles typed expressions, grouped awards, shared limits and missing facts. Pending decisions, archived counters and delivery state survive a restart. The decision tables and dry runs below describe v1 unless stated otherwise.

## 0. What this service is

`loyalty-earning` is the **Rule Engine**. One job: given a translated, customer-scoped `EarnEvent`,
decide how many points to award and write the resulting `Earned` entries to the Ledger. It is
event-driven. It persists replay, target and delivery state, rules and counters. The points
themselves live in `loyalty-core`. It is the only component permitted to interpret the rule DSL.

Two execution modes:
- **Event-driven (hot path):** consume `loyalty.earn.translated.v1` → resolve member → evaluate rules →
  award. §3.
- **Request-driven (authoring):** BEP operators CRUD rules and dry-run them via `loyalty-admin-bff`. §4.

---

## 1. Bounded context & neighbours

| Edge | Counterparty | Mechanism |
|---|---|---|
| Async in | `loyalty-integration-bridge` | Kafka `loyalty.earn.translated.v1` |
| Sync out | `loyalty-core` | REST `POST /ledger/earn-events`, no-target acknowledgment and `GET /members/earn-targets` for profiles |
| Async out | downstream (notification, …) | Kafka `loyalty.earning.points_earned.v1` (via outbox) |
| Sync in | `loyalty-admin-bff` | REST rule CRUD / dry-run / status |
| JDBC | `loyalty-earning RDS` | the 6 owned tables + replay store |

---

## 2. The DSL (the heart of the service)

An Earning Rule is a **constrained decision table** (`docs/dsl/schema/earning-rule.schema.json`).
Non-Turing-complete by design: a fixed operator vocabulary, two earn formulas, a closed set
of caps. Validated at save (`DslValidator`, networknt) and evaluated by a **pure function**
(`DslInterpreter`) shared by the hot path and dry-run.

```jsonc
{
  "dslVersion": 1,
  "earnSource": "CARD_SPEND",
  "hitPolicy": "FIRST",          // FIRST = first matching row wins; COLLECT = sum every match
  "tierMultiplier": false,        // × member tier multiplier before rounding (resolved via Core in v1)
  "rounding": "FLOOR",            // FLOOR | ROUND | CEIL, applied per row
  "rows": [
    { "when": { "amount": { "gte": 1 } },
      "earn": { "type": "RATE", "perAmount": 10000, "points": 1,
                "balances": ["qualifying", "redeemable"] } }
  ],
  "caps": { "perEventMax": 500, "perMemberPerDay": 1000, "perMemberPerRule": null }
}
```

**Predicate operators** (per field, implicit AND; non-wildcard on an absent field never matches):
`eq` (shorthand: a bare value), `ne`, `in`, `nin`, `gt`, `gte`, `lt`, `lte`, `between [low,high]`, and
`"*"` wildcard (the catch-all / else row). Numbers coerce to `double` for comparison.

**Earn formulas:** `RATE` = `round(amount / perAmount) × points` (amount from the payload `amount`
field); `FIXED` = flat `points`. `balances` routes the delta to `qualifying` / `redeemable` / both
(default both).

**Evaluation order** (`DslInterpreter.evaluate`):
1. walk rows; a row fires when all its field conditions match;
2. per matching row: compute points → × tier multiplier (if `tierMultiplier`) → round (`FLOOR/ROUND/CEIL`);
3. route the points to the row's balance(s);
4. `hitPolicy`: FIRST stops at the first match, COLLECT sums all matches;
5. clamp each balance to `caps.perEventMax`.

> **perEventMax simplification (v1):** the schema calls it "max points from a single event". With the
> common `balances:[qualifying,redeemable]` this equals clamping the award; when a rule splits balances
> across rows we clamp each balance independently — documented divergence.

---

## 3. The hot path — `EarnEvent` → `Earned` entries

<p align="center">
  <img src="images/loyalty-earn-seq.svg" alt="Card-spend sequence">
</p>

```plantuml
@startuml loyalty-earn-seq
hide footbox
skinparam backgroundColor white
skinparam shadowing false
skinparam defaultFontName SansSerif
skinparam defaultFontSize 13
skinparam titleFontSize 19
skinparam titleFontColor #102F47
skinparam sequence {
  ArrowColor #156A78
  LifeLineBorderColor #92A8B0
  ParticipantBackgroundColor #EDF7F6
  ParticipantBorderColor #337B7B
  ParticipantFontColor #15394C
  ParticipantFontStyle bold
  GroupHeaderFontColor #173450
  GroupBackgroundColor #F3F6FA
}
title Accrual by program at transaction time
participant Bridge
participant Earning
database "Earning DB" as db
participant Core
queue Kafka
Bridge -> Kafka : Canonical event and original time
Kafka -> Earning : Deliver event
Earning -> db : Record and compare source ID and payload
alt No saved snapshot
  Earning -> Core : Resolve memberships at occurredAt
  Core --> Earning : Eligible targets and tier multipliers
  Earning -> db : Freeze targets, rules and source caps
else Snapshot exists
  Earning -> db : Read original target set
end
alt No eligible program
  Earning -> Core : Record no-target receipt
else Eligible programs
  loop Each incomplete program
    Earning -> db : Commit cap use and pending grant set
    Earning -> Core : POST /ledger/earn-events
    Core -> Core : Post grants, persist receipt and check refunds
    Core --> Earning : Entry IDs or empty receipt
    Earning -> db : Acknowledge and stage event for posted grants
  end
end
Earning -> Kafka : Publish outbox and await broker acknowledgment
@enduml
```

**Transaction boundaries.** Write the canonical source before requesting membership
history. On a bank profile evaluate each program at the transaction instant. A conflict
from missing historical evidence needs review. A valid empty set produces a no-target
receipt. Select rules still active when the target is first evaluated and valid at `occurredAt`.
Store the target list, member multipliers, rule definitions and source caps.
For each target commit cap use and pending grants together, call Core outside the local
transaction, then acknowledge and stage `PointsEarned` for a nonempty receipt. Resume
incomplete targets independently. A refund can arrive before the last target is posted.

## 4. Authoring & dry-run

<p align="center">
  <img src="images/loyalty-earn-authoring-seq.svg" alt="Rule authoring, dry-run & activation sequence">
</p>

```plantuml
@startuml loyalty-earn-authoring-seq
title loyalty-earning — Rule authoring, dry-run & activation

participant "loyalty-admin-bff" as abff
participant "RuleController" as api
participant "EarnSourceRegistry" as registry
participant "DslValidator" as validator
participant "DryRunService" as dryrun
participant "DslInterpreter" as dsl
participant "AuditLogWriter" as audit
database "earning RDS\n(rules, audit, replay store)" as db

== Create (always DRAFT) ==
abff -> api : POST /programs/{id}/rules\n{dslJson, earnSourceId, window}  (X-Actor-Id)
api -> registry : createRule(actor, ...)\n[dslJson -> Jackson-2 node]
activate registry
registry -> db : earn_source exists?  (else 400 EARN_SOURCE_UNKNOWN)
registry -> validator : validate(dslJson)
validator --> registry : [] | List<error>
note right of registry : non-empty -> 400 DSL_INVALID
registry -> db : INSERT earning_rule (status=DRAFT)
registry -> audit : record(actor, RuleCreated, rule, before=null, after=dslJson)
audit -> db : append hash-chained row (insert-only trigger)
deactivate registry
api --> abff : 201 Created {status=DRAFT}

== Dry-run (read-only, side-effect-free) ==
abff -> api : POST /programs/{id}/rules/{ruleId}/dry-run\n{from, to}
api -> dryrun : dryRun(ruleId, from, to)
activate dryrun
dryrun -> db : load earning_rule + earn_source
dryrun -> db : SELECT earn_event_log by source, occurredAt in [from,to]
loop each replayed event
  dryrun -> dsl : evaluate(dsl, payload, MemberContext.none())
  dsl --> dryrun : {qualifyingDelta, redeemableDelta}
end
note right of dryrun
  No cap decrement, no Ledger write,
  no idempotency write — same interpreter
  the hot path uses.
end note
dryrun --> api : DryRunReport {matched, totalEvents,\n ΣqualifyingDelta, ΣredeemableDelta, <=10 samples}
deactivate dryrun
api --> abff : 200 OK DryRunReport

== Draft activation ==
participant "Core approvals" as approvals
abff -> approvals : Request activation of draft
approvals -> api : Read draft program and revision
approvals --> abff : Pending request for independent checker
abff -> approvals : Confirm with checker and bank evidence
approvals -> approvals : Validate decision and persist APPLYING
approvals -> api : GET /rules/{ruleId} and check activation receipt
opt No receipt, expected version unchanged
  approvals -> api : PATCH /rules/{ruleId} with approved reference, request ID and version
  api -> db : Persist ACTIVE and activation request ID
  api -> audit : Record activation
  api --> approvals : Activated revision
end
approvals --> abff : APPLIED or REVIEW
@enduml
```

- **Create** (`POST /programs/{id}/rules`): `dslJson` is schema-validated; a valid rule is stored
  `DRAFT`. Every write is hash-chain audited (`earning_audit_log`, insert-only + DB trigger).
- **Activation.** An Admin PATCH to `ACTIVE` opens a pending approval. After independent confirmation Core supplies the public reference, `approvalRequestId` and `expectedVersion`. The owner returns `activationRequestId` on reads so Core can distinguish a lost response from a conflicting change. Archiving applies directly.
- **Dry-run** (`POST /programs/{id}/rules/{ruleId}/dry-run`): replays a `[from,to]` window of events
  from the **replay store** (`earn_event_log`, populated by the consumer) through the same
  `DslInterpreter` — **no** cap decrement, **no** Ledger write, **no** idempotency write. The operator
  sees a simulation. Live membership intervals and cap capacity still determine the final grant.

---

## 5. Data & config reference

| Table | Purpose |
|---|---|
| `earn_source` | Catalogue of accepted Earn Source codes (seeded V2). |
| `earning_rule` | Per-Program rules; `dsl_json` (jsonb), `status`, validity window. Never deleted. |
| `cap_counter` | `(programId, ruleId, memberId, window_key)` remaining-points counters. |
| `idempotency_key` | One row per processed `eventId` — the replay gate. |
| `earning_audit_log` | Hash-chained, insert-only admin-write trail. |
| `outbox` | Transactional-outbox staging for `points_earned.v1`. |
| `earn_event_log` | Replay store: every consumed event, for dry-run. |
| `shedlock` | ShedLock distributed-lock table. |

**Cap windows** (`CapWindow`): `perMemberPerDay → DAY:yyyy-MM-dd`, `perMemberPerMonth → MONTH:yyyy-MM`,
`perMemberPerRule → LIFE`, in the configured bank business zone; `perEventMax` is stateless (interpreter). DAY/MONTH counters carry
an `expires_at` and are purged nightly (`CapPurgeJob`, ShedLock); LIFE counters are kept.

**Config** (`earning.*`): `topics.earn-translated` / `topics.points-earned`, `default-program-id` (compatibility fallback), `core.base-url`, `outbox.relay-batch-size`, `cap-purge.cron`.

---

## 6. Implementation notes

- **Jackson 2 vs 3.** Spring Boot 4's web layer uses Jackson 3 (`tools.jackson`); the platform pins
  Jackson 2 (`com.fasterxml`, used by networknt + the outbox, byte-compatible with bridge/core events).
  API DTOs carry `dslJson` as a plain `Object` (Map tree) to bridge the split; the service converts to
  a Jackson-2 node for validation/storage. The Ledger/lookup `RestClient` is pinned to **HTTP/1.1**.
- **Member resolution.** Profile mode uses `GET /members/earn-targets` and the historical
  multiplier. The default compatibility path uses `GET /members/lookup`. The dry-run
  interpreter consumes the same rule grammar. Simulations do not post grants.
- **Recovery.** V4–V7 record pending deliveries, program keys, target snapshots, resolution
  retries and activation receipts. Bank profiles set `earning.event-time-targets` and
  `earning.session-timeout-ms`. A retry of activation matches the captured request and revision.

## 7. Run & operate

```bash
./gradlew test     # unit (DSL/caps/engine) + Testcontainers IT (Postgres + Kafka + WireMock core)
./gradlew bootRun  # env: DB_URL, KAFKA_BOOTSTRAP_SERVERS, CORE_BASE_URL
```

Flyway owns the schema (`ddl-auto: validate`). Scheduled jobs (Outbox Relay every 1s; Cap Purge
nightly) run in-pod under ShedLock — exactly one pod per tick. Replays are safe (idempotency gate);
at-least-once delivery downstream, dedup by `eventId`.
