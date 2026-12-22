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
| Sync in | `loyalty-admin-bff` | Rules, policy simulation, shared fact upgrades, module review and inspection |
| Sync in | Core | Verify a target and apply an approved rule or fact upgrade |
| Sync out | Private module runner | Verify a package and evaluate an authorized classification |
| Async in | Core | `loyalty.ledger.cap_released.v1` restores recovered usage once |
| JDBC | Earning PostgreSQL | [17 application tables](../../docs/supporting-artifacts/data-catalogue.md#4-loyalty-earning) through V16 |

---

## 2. The DSL (the heart of the service)

A v1 rule is a **constrained decision table** (`docs/dsl/schema/earning-rule.schema.json`).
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
`"*"` wildcard (the catch-all / else row). Both `ne` and `nin` require a value and
reject null, empty and whitespace-only fields. Numeric comparisons use decimal values.

**Earn formulas:** `RATE` = `round(amount / perAmount) × points` (amount from the payload `amount`
field); `FIXED` = flat `points`. `balances` routes the delta to `qualifying` / `redeemable` / both
(default both).

**Evaluation order** (`DslInterpreter.evaluate`):
1. walk rows; a row fires when all its field conditions match;
2. per matching row: compute points → × tier multiplier (if `tierMultiplier`) → round (`FLOOR/ROUND/CEIL`);
3. route the points to the row's balance(s);
4. `hitPolicy`: FIRST stops at the first match, COLLECT sums all matches;
5. clamp each balance to `caps.perEventMax`.

Each numeric v1 cap must be an integer from 0 through 2,147,483,647. A null
`perMemberPerRule` means unlimited. Saving a rule, activating an older draft and parsing a stored rule all enforce this range.

> **perEventMax simplification (v1):** the schema calls it "max points from a single event". With the
> common `balances:[qualifying,redeemable]` this equals clamping the award; when a rule splits balances
> across rows we clamp each balance independently — documented divergence.

---

### Typed policies and evidence

In [DSL v2](../../docs/dsl/business-policies.md), `PolicyEvaluator` evaluates typed
facts, resolves competing benefits and allocates limited capacity. An approved successor
preserves the cap epoch unless a reset was approved. Shadow mode records a comparison
and leaves active v1 rules responsible for actual postings.

`PolicyFacts` derives `hour` and `dayOfWeek` from `occurredAt` in the bank time zone
for live policies and historical v1 events. A raw event cannot establish historical
membership. Simulations retain the evidence from saved v2 decisions.

`PolicyFacts` resolves observations for retries and historical simulations. It keeps a saved
value when the fact definition still matches and the current Program grant, type, unit and
reference requirements allow it. Otherwise it selects the latest eligible local observation
within the inclusive window ending at purchase. Historical simulations skip connector fetches
and leave the original decision and its delivery status intact.

`BankModules` checks the Program's grant
for the exact package ID, version and digest. Retiring a grant blocks new references.
Revoking it blocks execution and preserves saved classifications for investigation.

A blocked dependency holds the competing group and any benefits sharing its capacity.
Independent groups may settle first. A supplement must retain every previously accepted
grant. Core applies earlier refunds to new grants in the same posting transaction.

`PolicyDelivery` saves partial requests with the decision and the final request with
the per-program idempotency key. A partial acknowledgement must match the outstanding
request while the decision is still in `WAITING_FACTS`. A delayed or duplicate reply
leaves progress unchanged. Only the first matching final acknowledgement with entry IDs
stages `PointsEarned` for the full grant set.

The decision lookup and historical baseline use the saved final evaluation as soon
as it exists. Until then they use the last confirmed partial, or zero. Check
`deliveryPending` for an outstanding Core request. A decision awaiting facts can
remain in the queue after Core confirms its available grants.

## 3. The hot path — `EarnEvent` → `Earned` entries

```mermaid
sequenceDiagram
    participant Bridge as Bridge
    participant Earning as Earning
    participant db as Earning DB
    participant Core as Core
    participant Kafka as Kafka
    Bridge->>Kafka: Canonical event and original time
    Kafka->>Earning: Deliver event
    Earning->>db: Record and compare source ID and payload
    alt No saved snapshot
        Earning->>Core: Resolve memberships at occurredAt
        Core-->>Earning: Eligible targets and tier multipliers
        Earning->>db: Freeze targets, rules and source caps
    else Snapshot exists
        Earning->>db: Read frozen targets and per-program progress
    end
    alt No eligible program
        Earning->>Core: Record no-target receipt
    else Eligible programs
        loop Each incomplete program
            alt Final request already saved
                Earning->>Earning: Reuse request without a membership lookup
            else Further evaluation needed
                Earning->>db: Commit cap use and available grants
            end
            Earning->>Core: POST /ledger/earn-events
            Core->>Core: Post grants, persist receipt and check refunds
            Core-->>Earning: Entry IDs or empty receipt
            Earning->>db: Confirm only the matching pending request
            Note right of Earning: Stage PointsEarned only on the first nonempty<br/>final acknowledgement.
        end
    end
    Earning->>Kafka: Publish outbox and await broker acknowledgment
```

**Transaction boundaries.** Write the canonical source before requesting membership
history. On a bank profile evaluate each program at the transaction instant. A conflict
from missing historical evidence needs review. A valid empty set produces a no-target
receipt. Select rules still active when the target is first evaluated and valid at `occurredAt`.
Store the target list, member multipliers, rule definitions and source caps.
For each target commit cap use and pending grants together, call Core outside the local
transaction, then record the acknowledgement in a separate transaction.

On a `PLANNED` retry, `RuleEngine` reads the ordered targets while `PolicyDelivery`
reads the per-program receipts under the same event lock. Only unresolved targets
can require membership history or an enrollment check. Recheck the key after that
lookup under the event lock in case another worker has prepared the grants.
`PolicyDelivery` skips confirmed receipts and uses the same send and acknowledgement
path for first delivery, replay and scheduled retry. The original Unicode `eventId`
travels in the JSON body. A zero-point receipt completes an eligible target.
Only an entirely excluded set uses `no-targets`.

## 4. Authoring & dry-run

```mermaid
sequenceDiagram
    participant abff as loyalty-admin-bff
    participant api as RuleController
    participant registry as EarnSourceRegistry
    participant validator as DslValidator
    participant dryrun as DryRunService
    participant dsl as DslInterpreter
    participant audit as AuditLogWriter
    participant db as earning RDS<br/>(rules, audit, replay<br/>store)
    Note over abff,db: Create (always DRAFT)
    abff->>api: POST /programs/{id}/rules<br/>{dslJson, earnSourceId, window} (X-Actor-Id)
    api->>registry: createRule(actor, ...)<br/>[dslJson → Jackson-2 node]
    registry->>db: earn_source exists? (else 400 EARN_SOURCE_UNKNOWN)
    registry->>validator: validate(dslJson)
    validator-->>registry: [] ∣ list of errors
    Note right of registry: non-empty → 400 DSL_INVALID
    registry->>db: INSERT earning_rule (status=DRAFT)
    registry->>audit: record(actor, RuleCreated, rule, before=null,<br/>after=dslJson)
    audit->>db: append hash-chained row (insert-only trigger)
    api-->>abff: 201 Created {status=DRAFT}
    Note over abff,abff: Dry-run (read-only, side-effect-free)
    abff->>api: POST /programs/{id}/rules/{ruleId}/dry-run<br/>{from, to}
    api->>dryrun: dryRun(ruleId, from, to)
    dryrun->>db: load earning_rule + earn_source
    dryrun->>db: SELECT earn_event_log by source, occurredAt in<br/>[from,to]
    loop each replayed event
        dryrun->>dsl: evaluate(dsl, payload, MemberContext.none())
        dsl-->>dryrun: {qualifyingDelta, redeemableDelta}
    end
    Note right of dryrun: No cap decrement, no Ledger write, no<br/>idempotency write — same interpreter the hot<br/>path uses.
    dryrun-->>api: DryRunReport {matched, totalEvents,<br/>ΣqualifyingDelta, ΣredeemableDelta, ≤10 samples}
    api-->>abff: 200 OK DryRunReport
    Note over abff,abff: Draft activation
    participant approvals as Core approvals
    abff->>approvals: Request activation of draft
    approvals->>api: Read draft program and revision
    approvals-->>abff: Pending request for independent checker
    abff->>approvals: Confirm with checker and bank evidence
    approvals->>approvals: Validate decision and persist APPLYING
    approvals->>api: GET /rules/{ruleId} and check activation receipt
    opt No receipt, expected version unchanged
        approvals->>api: PATCH /rules/{ruleId} with approved reference,<br/>request ID and version
        api->>db: Persist ACTIVE and activation request ID
        api->>audit: Record activation
        api-->>approvals: Activated revision
    end
    approvals-->>abff: APPLIED or REVIEW
```

- **Create** (`POST /programs/{id}/rules`): `dslJson` is schema-validated; a valid rule is stored
  `DRAFT`. Every write is hash-chain audited (`earning_audit_log`, insert-only + DB trigger).
- **Activation.** An Admin PATCH to `ACTIVE` opens a pending approval. After independent confirmation Core supplies the public reference, `approvalRequestId` and `expectedVersion`. The owner returns `activationRequestId` on reads so Core can distinguish a lost response from a conflicting change. V1 supports direct archive. Replace an active v2 policy with an approved successor.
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
| `idempotency_key` | Prepared delivery and acknowledgment per event and program. |
| `earn_source_cap`, `cap_history` | Shared limits and archived window usage. |
| `cap_release`, `returnable_grant` | Original usage and deduplicated refund recovery. |
| `policy_fact`, `policy_decision` | Observations, source references, selected revisions, decisions and delivery progress. |
| `fact_upgrade` | Reviewed proposal for a set of draft versions. |
| `bank_module`, `module_access` | Immutable package and program-specific review history. |
| `earning_audit_log` | Hash-chained, insert-only admin-write trail. |
| `outbox` | Transactional-outbox staging for `points_earned.v1`. |
| `earn_event_log` | Replay store: every consumed event, for dry-run. |
| `shedlock` | ShedLock distributed-lock table. |

**Cap windows** (`CapWindow`): `perMemberPerDay → DAY:yyyy-MM-dd`, `perMemberPerMonth → MONTH:yyyy-MM`,
`perMemberPerRule → LIFE`, in the configured bank business zone; `perEventMax` is stateless (interpreter). DAY/MONTH counters carry
an `expires_at`. The nightly `CapPurgeJob` archives closed windows in `cap_history` so late delivery cannot reset usage. LIFE counters stay live.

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
