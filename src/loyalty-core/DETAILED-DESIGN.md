# `loyalty-core` — Detailed Design & User Guide

| Field | Value |
|---|---|
| Service | `loyalty-core` |
| Bounded contexts | Membership + Ledger (Shared Kernel) |
| Companion views | [C4 L3 `loyalty-core`](../../docs/c4/level-3-loyalty-core.md) · [C4 L2](../../docs/c4/level-2-containers.md) · [internal OpenAPI](../../docs/openapi/internal/loyalty-core.yaml) |
| Glossary | [`CONTEXT.md`](../../docs/domain-context.md) |

---

> **[Policy controls](../../docs/dsl/business-policies.md).** Core can close a pending enrollment target or accept immutable supplements to a partial receipt. Recovery floors preserve reservations and record the uncovered balance. Shortening an existing cohort needs separate approval, delivery evidence and a grace period.

## 0. How to read this document

Top to bottom is the intended order: what the service *is*, *why* it exists, the *vocabulary*, its
*runtime shape*, then each *flow* with a sequence diagram, then the *data / config* reference and the
*operate* guide. You should not need to read the code to understand the service.

## 1. What this service is, in one paragraph

`loyalty-core` is the system of record for a Member's points. It co-locates the **Membership** and
**Ledger** bounded contexts in one deployable so that a Point Ledger insert and all of its
consequences — the redeemable/qualifying balance update, FIFO cohort consumption, Tier
re-evaluation, any Reservation state change, and the outbound-event enqueue — happen inside a
**single Postgres transaction**. It exposes internal REST APIs (Ledger, Reservations, Projection,
Membership, Approval), consumes lifecycle, reversal and fraud events, and publishes
member and ledger events through a transactional outbox. Scheduled jobs handle
expiry, holds, terms, tier review and optional rule workflow reconciliation.

## 2. Why it exists — the context

### 2.1 The problem it solves

Points are money-like. The platform's correctness rests on a handful of invariants
([`CONTEXT.md` §Invariants](../../docs/domain-context.md)): the Ledger is append-only, every entry is
idempotency-keyed, and the denormalized balance is written by exactly one component in the same
transaction as the entry it reflects. Those guarantees are only cheap if Membership and Ledger share
a transaction boundary — otherwise they would need a distributed transaction or a saga over what is
conceptually one decision. So they are **one service**, not two (the "8 contexts → 7 services"
collapse, [C4 L2 §4.1](../../docs/c4/level-2-containers.md#41-application-containers-7)).

### 2.2 The decision that shaped it

Three patterns do the heavy lifting:

- **Append-only Ledger + idempotency** — corrections are compensating entries, never mutations;
  `(sourceRef, entryType)` uniqueness makes every write a safe replay.
- **Two-phase reservation** — a hold is a *mutable* row in `point_reservation`, deliberately **not**
  a Ledger entry (which would violate immutability for transient state). Only `commit` writes the
  permanent `Redeemed` entry.
- **Transactional outbox** — "the ledger insert and the event publish must both succeed" without a
  Postgres↔Kafka distributed transaction: stage the event in the same DB transaction, relay it later.

### 2.3 Where it sits

```mermaid
flowchart LR
    E["Earning"] -->|Earn| C["Core"]
    R["Redemption"] -->|Reserve, commit, release| C
    B["Mobile and Admin BFFs"] -->|Reads and admin| C
    T["Bridge"] -->|loyalty.member.lifecycle.v1| C
    C --> DB[("Core PostgreSQL")]
    C -->|Ledger and member events| K["Kafka"]
    K --> N["Notification consumer"]
```

## 3. Vocabulary you need first

Defined fully in [`CONTEXT.md`](../../docs/domain-context.md); the ones you must hold in your head here:

- **Member** — one per `(programId, customerId)`; owns balances, tier, lifecycle status. PII-free.
- **Point Ledger Entry** — one immutable row; carries `qualifying_delta`, `redeemable_delta`,
  `sourceRef`, `entryType` ∈ {`Earned`,`Redeemed`,`Expired`,`Reversed`,`Adjusted`}.
- **Redeemable / Qualifying Balance** — `SUM(redeemable_delta)` / windowed `SUM(qualifying_delta)`;
  denormalized onto `member`.
- **Reservation** — holds specific points until commit, release or timeout.
- **Point Cohort** — per-`Earned`-entry FIFO consumption tracker carrying `expires_at`.
- **Tier** — a *projection*, recomputed when Qualifying Balance moves; never an aggregate.

## 4. The runtime shape

### 4.1 Components

The table summarizes the posting path. The [data catalogue](../../docs/supporting-artifacts/data-catalogue.md#3-loyalty-core) lists the full storage model.

| Component | Package | Writes |
|---|---|---|
| REST API Layer | `api` | — |
| Membership Aggregate | `member` | `member` (status) |
| Balance Projection | `projection` | `member` (balances) |
| Tier Projection | `projection` | `member` (tier) |
| Ledger Service (Write) | `ledger` | `point_ledger` |
| Reservation Manager | `reservation` | `point_reservation`, `reservation_cohort` |
| Cohort Projection | `cohort` | `point_cohort` |
| Approval Request Store | `approval` | `approval_request` |
| Expiry Conversions | `approval` | `expiry_conversion`, approved cohort due dates |
| Rule Workflows and Workflow Relay | `workflow` | `rule_workflow_route`, `rule_workflow` |
| Audit Log Writer | `audit` | `core_audit_log` |
| Outbox Relay | `outbox` | `outbox` |
| Expiry Job + Processor | `job` | — (calls Ledger) |
| Reservation TTL Sweeper | `job` | — (calls Reservation Mgr) |
| Member-Lifecycle Consumer | `consume` | — (calls Membership) |

### 4.2 The defining property — one transaction

Every balance-affecting write loads the `Member` row `FOR UPDATE`, then within that one transaction:
insert the immutable Ledger entry → apply the balance delta → (if `qualifyingDelta ≠ 0`) recompute
the Tier → open/consume cohorts → enqueue the outbox row. The Outbox Relay drains in a *separate*
transaction. This is the whole reason Membership and Ledger are co-deployed.

## 5. The flows (each with a sequence diagram)

### 5.1 Earn receipts

Earning submits one set of grants to `POST /ledger/earn-events` for a source and program.
Each rule has its own ledger reference. A zero-grant evaluation still has a receipt.
`POST /ledger/earn-events/no-targets` records an empty program set. The legacy `POST /ledger/earn`
cannot prove the complete amount or rule set for a partial refund. A conflicting retry
requires reconciliation before any additional posting.

```mermaid
sequenceDiagram
    participant Earning as Earning
    participant Core as Core API
    participant DB as PostgreSQL
    participant Kafka as Kafka
    Earning->>Core: POST /ledger/earn-events with complete grant set
    Core->>DB: Lock source, validate target and prior evidence
    alt Identical committed request
        Core-->>Earning: Return original receipt
    else Conflicting evaluation
        Core-->>Earning: 409 conflict
    else New target
        Core->>DB: Check member, source and program
        loop Each posted rule grant
            Core->>DB: Append ledger, update projections, cohort and outbox
        end
        Core->>DB: Save receipt including zero, apply waiting refunds
        Core->>DB: Commit
        Core-->>Earning: Entry IDs
        Core->>Kafka: Relay outbox and wait for acknowledgment
    end
```

### 5.2 Redemption — reserve → commit / release

For cashback use `POST /reservations/cashback` with the bank order ID. After a lost
response, `GET /reservations/cashback/{orderId}` finds the original hold. A protected
`RECONCILING` reservation reduces the available balance even beyond the nominal deadline.
Commit or release requires the matching order. The ordinary reservation path below still
applies to voucher expiry.

Reserve checks the [effective balance](../../docs/domain-context.md) under the Member lock.
It uses a single cutoff for the balance check, FIFO allocation and TTL. The allocation fixes
the source of each hold. A later credit cannot replace points funded by an adjustment
or clawed back from the original grant. The posted balance changes on settlement or expiry.

```mermaid
sequenceDiagram
    participant redm as loyalty-redemption
    participant rm as ReservationManager
    participant svc as LedgerService
    participant db as core RDS
    Note over redm,db: reserve
    redm->>rm: POST /reservations {points} (Idempotency-Key)
    rm->>db: Member FOR UPDATE, deduct active holds and unreserved due points
    rm->>db: if effective less than points → 409 BALANCE_INSUFFICIENT
    rm->>db: INSERT point_reservation and FIFO allocations
    Note over redm,db: commit
    redm->>rm: POST /reservations/{id}/commit {externalRef}
    rm->>db: Lock reservation and Member, then check TTL
    rm->>svc: appendRedeemed(points, sourceRef = reservation-{id})
    svc->>db: INSERT Redeemed (0, −points) + UPDATE balance +<br/>consume allocated amounts
    rm->>db: UPDATE reservation = COMMITTED, external_ref
    rm->>db: enqueue loyalty.ledger.v1
    Note over redm,db: release (failure / TTL)
    redm->>rm: POST /reservations/{id}/release
    rm->>db: Lock reservation and Member, release and post any due expiry
```

### 5.3 Member lifecycle — `loyalty.member.lifecycle.v1` → close

Bridge translates v1 or v2 closure ingress to `loyalty.member.lifecycle.v1`. Core closes
the customer's memberships and retains historical intervals, including late closures.
When a closure overlaps a posted award, either arrival order creates a single `CLOSURE_REVIEW`.
A linked `ADJUSTMENT` needs a maker and an independent checker. Before posting, Core locks
the Member and rechecks the award against refunds and expiry.
The identity service must submit fresh evidence at `POST /members/reverification` before
a new opt-in. Verification alone leaves the membership closed. On return, Core locks
the member, processes due expiry and recomputes the tier before reporting the balance.

```mermaid
sequenceDiagram
    participant msk as loyalty.member.lifecycle.v1
    participant c as MemberLifecycleConsumer
    participant ma as MembershipAggregate
    participant db as core RDS
    msk->>c: {customerId, lifecycleType=CUSTOMER_CLOSED}
    c->>ma: closeForCustomer(customerId)
    ma->>db: for each member → UPDATE status = CLOSED + enqueue<br/>loyalty.member.v1
```

### 5.4 Expiry (scheduled) — unconsumed cohorts → `Expired` entries

The nightly job takes a per-program advisory lock. Each posting expires only the
unprotected remainder and its remaining qualifying amount. A later release may expire
more points. The source reference includes the cohort ID and, for a partial follow-up,
the amount already expired.

```mermaid
sequenceDiagram
    participant sched as Scheduler<br/>(core.expiry.cron,<br/>nightly)
    participant job as ExpiryJob
    participant proc as ProgramExpiryProcessor
    participant svc as LedgerService
    participant db as core RDS
    sched->>job: run() [ShedLock 'pointExpiry' — one pod/tick]
    job->>db: SELECT program (all)
    loop each Program
        job->>proc: expireProgram(programId, now) [own txn]
        proc->>db: pg_try_advisory_xact_lock(programId)
        alt lock held elsewhere
            proc-->>job: 0 (skip this Program)
        end
        proc->>db: Select Member IDs with due cohorts or conversions
        loop each Member by ID
            proc->>db: Lock Member and apply due conversions
            loop each due cohort with free points
                proc->>db: Expire the unprotected amount
                proc->>svc: appendExpired with qualifying and redeemable deltas
                svc->>db: Check replay, post entry, update projections and outbox
            end
        end
    end
```

### 5.5 Reservation TTL sweep (scheduled) — stale HELD → RELEASED

Every 60s, ShedLock-guarded, batched (LIMIT 500). Reuses `ReservationManager.release`; a hold that
was committed/released in the race is skipped.

```mermaid
sequenceDiagram
    participant sched as Scheduler<br/>(every 60s)
    participant sweep as ReservationTtlSweeper
    participant rm as ReservationManager
    participant db as core RDS
    sched->>sweep: sweep() [ShedLock 'reservationTtlSweeper' — one<br/>pod/tick]
    sweep->>db: findExpiredHeld(now, LIMIT 500)
    loop each stale HELD reservation
        sweep->>rm: release(reservationId, 'TTL_EXPIRED')
        rm->>db: reservation FOR UPDATE
        alt still HELD
            rm->>db: Lock Member, release and post any due expiry
        else committed / released in the race
            rm-->>sweep: CoreException → skip
        end
    end
    Note right of sweep: Batched at 500 to keep the txn bounded, any<br/>remaining stale holds are picked up next<br/>tick.
```

### 5.6 Manual adjustment — approval → `Adjusted` entry

Maker creates an `approval_request` (PENDING). The 4-eyes runs in **BEP's Approval Workflow**; core's
`confirm` requires a `bepApprovalRef` and is the only path that writes an `Adjusted` entry (linked back
via `point_ledger.approval_request_id`). Every step is recorded in the hash-chained `core_audit_log`.

```mermaid
sequenceDiagram
    participant abff as loyalty-admin-bff
    participant api as AdminApprovalController
    participant store as ApprovalRequestStore
    participant svc as LedgerService
    participant audit as AuditLogWriter
    participant db as core RDS
    Note over abff,db: Request (Maker)
    abff->>api: POST /approval-requests<br/>{memberId, programId, q, r, reason} (X-Actor-Id)
    api->>store: create(actor, ...)
    store->>db: INSERT approval_request (PENDING)
    store->>audit: record(ADJUSTMENT_REQUESTED, before=null,<br/>after=delta+reason)
    audit->>db: append hash-chained core_audit_log row
    api-->>abff: 201 Created {status=PENDING}
    Note over abff,api: 4-eyes runs in BEP's Approval Workflow<br/>(outside core)
    Note over abff,abff: Confirm (Checker — approval-gated)
    abff->>api: POST /approval-requests/{id}/confirm<br/>{bepApprovalRef}
    api->>store: confirm(actor, id, bepApprovalRef)
    Note right of store: blank bepApprovalRef → 400 BEP_REF_REQUIRED<br/>already APPLIED → idempotent return not<br/>PENDING → 409 APPROVAL_NOT_PENDING
    store->>svc: appendAdjusted(memberId, programId, q, r, reason,<br/>approvalRequestId, sourceRef = 'approval-{id}')
    svc->>db: find (sourceRef, Adjusted) — replay? return original
    svc->>db: Member FOR UPDATE, INSERT Adjusted(q, r),<br/>UPDATE balance, recompute tier,<br/>enqueue loyalty.ledger.v1
    svc-->>store: ledgerEntryId
    store->>db: approval_request.apply(proof fingerprint,<br/>ledgerEntryId) → APPLIED
    store->>audit: record(ADJUSTMENT_APPLIED, before=PENDING,<br/>after=APPLIED + ledgerEntryId)
    api-->>abff: 200 OK {status=APPLIED, ledgerEntryId}
    Note over abff,abff: Reject (alternative outcome)
    abff->>api: POST /approval-requests/{id}/reject {bepApprovalRef}
    api->>store: reject(...) → REJECTED<br/>(audit ADJUSTMENT_REJECTED, no Ledger entry)
```

### 5.7 Keyed rule approval and workflow routing

Base Compose observes Program 1 through `loyalty-rule` v1 on [Rochallor Engine](../../docs/guides/workflow-engine.md). An explicit program route takes precedence. Bank profiles disable the fallback. Rule activation uses the `WorkflowEngine` port with the REST adapter in `infra`. The SDK settlement worker runs in Redemption.

1. `ApprovalRequestStore` serializes a supplied key per bank. A matching retry returns
   the original request. A new proposal checks the expected version with Earning and
   saves the target revision and rule requirements.
2. `RuleWorkflows.enqueue` reads the program route in the same transaction. `OFF`
   needs no workflow row. `PAUSED` rejects new proposals, as does `COORDINATE`
   without its service key. A linked case pins the owner, version and business key.
3. `WorkflowRelay` finds the instance by business key, including closed instances after
   a lost start response. It verifies the definition, instance, execution and WAIT
   history. `COORDINATE` requires the live `decision` WAIT before a first decision.
   `OBSERVE` lets the checker proceed through provider outages.
4. Core verifies the checker and persists the decision before the owner call. On
   `APPLYING`, the original checker can resubmit the original proof. Match Earning's
   program, rule and approval receipt before `APPLIED`. A conflicting receipt needs review.
5. The relay reconciles the outcome with provider history. `MATCHED` describes
   reconciliation of an approved or rejected case. Neither a timer nor a provider
   variable authorizes a rule. Use the [workflow runbook](../../docs/guides/workflow-engine.md)
   for pause, cutover and recovery.

## 6. Data reference

The initial tables ([L3 §5](../../docs/c4/level-3-loyalty-core.md#5-loyalty-owned-tables-in-loyalty-core-rds)),
created by Flyway [`V1`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V1__baseline.sql): `member`, `point_ledger`
(append-only trigger + `UNIQUE(source_ref, entry_type)`), `point_reservation`, `point_cohort`,
`approval_request`, `core_audit_log` (insert-only trigger + hash chain), `outbox`, `shedlock`. Plus the
Core-owned `program` / `tier` configuration tables seeded by [`V2`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V2__seed_program.sql).

V8–V9 store complete grants, refund decisions and supporting lookups. V10–V12 pin
customer identity and deployment configuration. V13 records membership and tier history.
V14–V15 track each program's grant, pending refund and sources without targets. V16
captures approval target versions. V17–V19 cover enrollment cutoffs, recovery
shortfalls and partial receipts. V20–V22 add fact upgrade approvals, expiry
conversions and evidence for returning customers. V23–V25 persist the submission key,
reviewed requirements and rule workflow case alongside its program route. V26 persists FIFO
allocations and V27 adds closure receipts and review links. The authoritative definitions are the Flyway scripts
in `src/main/resources/db/migration`.

Refunds use cumulative fractions of posted grants after caps. Apply only the difference
from prior clawbacks. Missing or expired evidence can require review. Approval decisions
retain the checker and a fingerprint of the original proof. API responses expose a
public reference. Recovery must present the original decision and actor.

Outbound event envelopes (`event` package): `LedgerEvent` (`loyalty.ledger.v1`), `MemberEvent`
(`loyalty.member.v1`) — self-describing, keyed by `memberId`, `Instant` as ISO-8601, byte-compatible
with the bridge's Jackson-2 serialization.

## 7. Error handling, idempotency, tracing

- **Idempotency** — primary key is `(sourceRef, entryType)`; reservation reserve is idempotent on
  `Idempotency-Key`; commit/release/confirm are idempotent on the entity's terminal state.
- **Errors** — domain failures throw `CoreException(status, code, detail)` rendered as RFC-7807
  Problem (`code` ∈ `BALANCE_INSUFFICIENT`, `RESERVATION_NOT_HELD`, `MEMBER_NOT_FOUND`, …).
- **Negative balance** — explicitly allowed; the reserve gate is the only balance guard.

## 8. Configuration reference (`application.yml`)

| Key | Default | Meaning |
|---|---|---|
| `spring.datasource.url` | `jdbc:postgresql://localhost:5432/loyalty_core` | core RDS |
| `spring.kafka.bootstrap-servers` | `localhost:9092` | Shared MSK |
| `core.topics.member-lifecycle` | `loyalty.member.lifecycle.v1` | consumed (from bridge) |
| `core.topics.ledger-events` | `loyalty.ledger.v1` | produced |
| `core.topics.member-events` | `loyalty.member.v1` | produced |
| `core.reservation.default-ttl-seconds` | `900` | hold TTL (15 min) |
| `core.expiry.cron` | `0 30 2 * * *` | nightly expiry sweep |
| `core.outbox.relay-batch-size` | `100` | rows per relay tick |

## 9. Build & run

See [`README.md`](../../docs/services/loyalty-core.md). `./gradlew test` runs the end-to-end IT against Testcontainers Postgres
+ Kafka (Docker required; skipped otherwise). Requires a JDK 25 toolchain.

## 10. Operating it

- **Multi-pod scheduling** — Expiry and TTL Sweeper are ShedLock-guarded via the `shedlock` table; one
  pod runs each tick. Expiry additionally takes a per-Program advisory lock.
- **Outbox** — relayed every 1s; `SENT` rows accumulate (a TTL purge job is out of scope for v1).
- **Audit** — `core_audit_log` is hash-chained and DB-immutable; nightly WORM sealing to S3 Object
  Lock is the documented next step (not in this scaffold).

## 11. FAQ — the day-one questions

- **Why doesn't reserve decrement the balance?** The Ledger records completed movements.
  Effective balance subtracts active holds and any unreserved points due for expiry.
- **Where does program configuration come from?** Core owns the registry, tiers, terms,
  calendar and expiry. Profiles validate the registry. Changes need a migration.
- **Can balance go negative?** Yes — a clawback can drive it below zero; the Member can't redeem until
  it recovers, but the invariant `balance = Σ deltas` always holds.

## 12. Cross-references

- Component view: [C4 L3 `loyalty-core`](../../docs/c4/level-3-loyalty-core.md)
- Container view: [C4 L2](../../docs/c4/level-2-containers.md)
- Internal API: [`docs/openapi/internal/loyalty-core.yaml`](../../docs/openapi/internal/loyalty-core.yaml)
- Glossary & invariants: [`CONTEXT.md`](../../docs/domain-context.md)
- Upstream producer of `loyalty.member.lifecycle.v1`: [`loyalty-integration-bridge`](../../docs/services/loyalty-integration-bridge.md)
