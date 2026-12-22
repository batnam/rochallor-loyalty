# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-core`

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference design and lab implementation |
| Last updated | 2026-12-20 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.3 |
| Preceding view | [`level-2-containers.md`](level-2-containers.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **[Policy controls](../dsl/business-policies.md).** A partial receipt can gain grants while a refund is pending. Core applies previous refunds to those grants immediately. Only the ledger service can change balances.

> **Implemented lab behavior.** Core owns program terms, calendars, tiers, identity mapping and membership intervals. Each customer has a separate member per program. Bank profiles resolve active memberships at transaction time. A no-target receipt prevents late enrollment from turning a retry into an award. Each eligible program has a separate earn receipt, including for zero points. Refunds can wait for the original receipt and preserve the original program allocation. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 3 — Component** view for the `loyalty-core` service. Its single job is to answer:

> **What components live inside `loyalty-core`, what does each one own, and how do they collaborate to uphold the Point-Ledger invariants?**

It zooms inside the single `loyalty-core` rectangle drawn at [L2 §3.1](level-2-containers.md#31-static-topology), decomposes the deployable into its internal building blocks, and shows the in-process collaboration that L2 deliberately omitted. `loyalty-core` is the **hot critical path** of the platform — it co-locates the **Membership** and **Ledger** bounded contexts so that Tier evaluation, Reservation atomicity, and balance projection updates can run in a single Postgres transaction.

**In scope:**

- The application-level components inside `loyalty-core` (Java 25 + Spring Boot 4 modules / packages).
- The tables in `loyalty-core RDS` that each component owns or projects.
- Internal sync collaboration on the request-response write path (e.g. `reserve()` → balance check → reservation row insert).
- Background jobs that run inside the same deployable (Expiry Job, Reservation TTL Sweeper).
- The transactional-outbox pattern used to publish `loyalty.member.*` and `loyalty.ledger.*` events.

**Out of scope (deliberately):**

- Inter-service mechanism — REST URIs, payload shapes, Kafka topic schemas. Those live in the OpenAPI / AsyncAPI catalogues per [Enterprise architecture](../enterprise-architect.md) §10.4 and are summarised on the L2 edges.
- Other services' internals — `loyalty-earning`'s Rule Engine, `loyalty-redemption`'s Saga Orchestrator, etc. Each has its own L3 file.
- For table definitions, keys, indexes and migration order, see the [data catalogue](../supporting-artifacts/data-catalogue.md).
- Deployment topology — node groups, replica counts, HPA policies. See [Enterprise architecture](../enterprise-architect.md) §6.2.
- The `loyalty-core RDS` Multi-AZ standby and cross-region replica — drawn as one logical box; HA detail belongs to deployment view.

---

## 2. Reading the Diagrams

`loyalty-core` has dense internal coupling (Membership ↔ Ledger Shared Kernel) and two distinct execution modes: **request-driven** (called by BFFs / sibling services) and **scheduled** (Expiry / TTL Sweeper). One frame would cross too many edges, so we use **three sub-views** mirroring the L2 pattern:

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All components + tables + structural relationships only | *What lives inside `loyalty-core` and which table each component writes?* |
| **§3.2 Request-Driven Write Path** | The synchronous flow that a `commit()` from `loyalty-redemption` traverses end-to-end | *How do the Ledger and Reservation components collaborate to keep balances consistent?* |
| **§3.3 Scheduled & Async Paths** | Expiry Job, Reservation TTL Sweeper, Outbox Relay, Member-Lifecycle Consumer | *What runs without a caller, and how do events leave the service?* |

**Common legend (applies to all three diagrams):**

| Shape | Meaning |
|---|---|
| Blue outline | **Application component** — a Spring Boot module/package inside the `loyalty-core` deployable. Not independently deployable. |
| Purple outline | **Database table** in `loyalty-core RDS` (Postgres). Owned by exactly one writer component (P5). |
| Grey outline | **External actor** (sibling Loyalty service or shared infra) — drawn for boundary clarity; detail is at L2. |
| Named boundary (`loyalty-core`) | The service boundary. |

**Conventions:**

- A solid arrow `A → B` means *A calls B in-process* (Spring bean call) or *A writes B* (component → table).
- Topic labels identify Kafka publications and subscriptions. A dashed line shows an indirect dependency.
- Components inside the named `loyalty-core` boundary share a **single JVM, single connection pool, and single transactional context**. Cross-component calls do not cross a network — they are method calls.
- Every Ledger write happens **inside the same DB transaction** as the projection update it implies (single-writer invariant, [§7.4 of Arch doc](../enterprise-architect.md#74-fraud-audit)).

---

## 3. The Diagrams

The static view shows the reference topology. See the [service guide](../services/loyalty-core.md) and the component inventory in §4 for the current implementation.


### 3.1 Static Topology

Inventory only — what components exist, which tables each one owns, and which sibling services they expose APIs to. No verbs on the edges yet (those are in §3.2 / §3.3).

```mermaid
flowchart TB
    n_mbff["loyalty-mobile-bff"]
    n_abff["loyalty-admin-bff"]
    n_earn["loyalty-earning"]
    n_redm["loyalty-redemption"]
    n_msk["Shared MSK Kafka"]
    n_iam["Bank IAM"]
    n_provider["Rochallor Engine<br/>or bank BPM gateway"]
    subgraph section1["loyalty-core"]
        subgraph section2["Inbound API"]
            n_api["REST API Layer"]
        end
        subgraph section3["Application Components"]
            n_memb["Membership Aggregate"]
            n_tier["Tier Projection"]
            n_lwrite["Ledger Service (Write)"]
            n_bproj["Balance Projection"]
            n_resv["Reservation Manager"]
            n_cohort["Cohort Projection"]
            n_adj["Approval Requests"]
            n_workflow["Rule Workflows<br/>and relay"]
            n_audit["Audit Log Writer"]
        end
        subgraph section4["Background Jobs"]
            n_expj["Expiry Job"]
            n_sweep["Reservation TTL Sweeper"]
        end
        subgraph section5["Outbound"]
            n_relay["Outbox Relay"]
            n_lifecycle["Lifecycle, refund and<br/>fraud consumers"]
        end
        subgraph section6["Data Tier (loyalty-core RDS)"]
            n_t_member[("member")]
            n_t_ledger[("point_ledger")]
            n_t_resv[("point_reservation")]
            n_t_cohort[("point_cohort")]
            n_t_adj[("approval_request")]
            n_t_workflow[("rule_workflow<br/>rule_workflow_route")]
            n_t_audit[("core_audit_log")]
            n_t_outbox[("outbox")]
        end
    end
    n_mbff --> n_api
    n_abff --> n_api
    n_earn --> n_api
    n_redm --> n_api
    n_api --> n_memb
    n_api --> n_lwrite
    n_api --> n_resv
    n_api --> n_adj
    n_memb --> n_t_member
    n_tier --> n_t_member
    n_lwrite --> n_t_ledger
    n_bproj --> n_t_member
    n_resv --> n_t_resv
    n_cohort --> n_t_cohort
    n_adj --> n_t_adj
    n_adj -->|"verify proof"| n_iam
    n_adj -->|"rule proposals"| n_workflow
    n_workflow --> n_t_workflow
    n_workflow -->|"WorkflowEngine port"| n_adapter["RochallorEngineAdapter"]
    n_adapter -->|"REST · inspect and signal"| n_provider
    class n_adapter service
    n_audit --> n_t_audit
    n_relay --> n_t_outbox
    n_relay --> n_msk
    n_msk --> n_lifecycle
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_mbff,n_abff,n_earn,n_redm,n_msk,n_iam,n_provider external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_api,n_memb,n_tier,n_lwrite,n_bproj,n_resv,n_cohort,n_adj,n_workflow,n_audit,n_expj,n_sweep,n_relay,n_lifecycle service
    classDef storage fill:#26084720,stroke:#9271C6,stroke-width:2px
    class n_t_member,n_t_ledger,n_t_resv,n_t_cohort,n_t_adj,n_t_workflow,n_t_audit,n_t_outbox storage
```

### 3.2 Request-Driven Write Path

The hottest path in the platform: `loyalty-redemption` calling `loyalty-core` to **reserve** then **commit** a redemption. Reservation and commit run in separate local transactions. The outbox relay runs after commit. This view is layered top-down: caller → API → orchestrating component → ledger write → projection updates → outbox.

```mermaid
sequenceDiagram
    participant redm as loyalty-redemption
    participant api as REST API Layer
    participant resv as Reservation Manager
    participant lwrite as Ledger Service (Write)
    participant bproj as Balance Projection
    participant cohort as Cohort Projection
    participant relay as Outbox Relay
    participant db as loyalty-core RDS<br/>(single txn)
    participant msk as loyalty.ledger.*
    Note over redm,msk: Phase 1 — reserve() (already happened earlier)
    Note over redm,resv: Reservation row already exists in HELD state<br/>with idempotency key from the redemption<br/>Saga.
    Note over redm,msk: Phase 2 — commit(reservationId, externalRef)
    redm->>api: POST /reservations/{id}/commit<br/>{externalRef, idempotencyKey}
    api->>resv: commit(reservationId, externalRef, idempKey)
    resv->>db: BEGIN TX
    resv->>resv: Load reservation row<br/>(SELECT … FOR UPDATE)
    resv->>db: Lock Member and validate hold or protected order
    resv->>lwrite: appendRedeemedEntry(<br/>memberId, programId,<br/>redeemable_delta = −N,<br/>qualifying_delta = 0,<br/>sourceRef = reservationId,<br/>entryType = Redeemed)
    lwrite->>lwrite: Check (sourceRef, entryType)<br/>uniqueness — silent no-op on replay
    lwrite->>db: INSERT point_ledger
    lwrite->>bproj: applyDelta(memberId, redeemable=−N, qualifying=0)
    bproj->>db: UPDATE member<br/>SET redeemable_balance =<br/>redeemable_balance − N
    lwrite->>cohort: Consume the reservation allocation
    cohort->>db: UPDATE point_cohort<br/>SET consumed_amount += k<br/>for the original FIFO allocation
    lwrite-->>resv: ledgerEntryId
    resv->>db: UPDATE point_reservation<br/>SET status = COMMITTED,<br/>external_ref = externalRef
    resv->>relay: enqueueEvent(<br/>RedemptionCommitted,<br/>payload)
    relay->>db: INSERT outbox<br/>(eventType, payload, status=PENDING)
    resv->>db: COMMIT TX
    api-->>redm: 200 OK {ledgerEntryId}
    Note over redm,redm: Async — Outbox Relay drains
    relay->>db: SELECT … FROM outbox<br/>WHERE status=PENDING
    relay->>msk: publish loyalty.ledger.v1
    relay->>db: UPDATE outbox SET status=SENT
```

**Why this matters:** the entire write — Ledger insert, Balance update, Cohort consumption, Reservation transition, and Outbox enqueue — is **one Postgres transaction**. If any step fails, all roll back, which is why Membership and Ledger had to be co-deployed. The Outbox Relay then publishes to MSK in a separate, retryable transaction — this is the standard transactional-outbox pattern that gives us "at-least-once delivery with same-transaction durability."

### 3.3 Scheduled & Async Paths

This view follows cohort expiry, ordinary reservation expiry and member closure. Core also consumes payment reversals and fraud alerts, schedules tier and terms checks, relays outbox records and coordinates optional workflow requests. The [event catalogue](../supporting-artifacts/event-catalogue.md) lists the active topics.

```mermaid
flowchart TB
    n_cron1["Spring @Scheduled<br/>(in-pod, ShedLock-guarded)<br/>Expiry — nightly per Program"]
    n_cron2["Spring @Scheduled<br/>(in-pod, ShedLock-guarded)<br/>TTL Sweeper — every 60s"]
    n_msk["Shared MSK Kafka"]
    n_expj["Expiry Job"]
    n_sweep["Reservation TTL Sweeper"]
    n_cohort["Cohort Projection"]
    n_resv["Reservation Manager"]
    n_lwrite["Ledger Service (Write)"]
    n_relay["Outbox Relay"]
    n_lifecycle["Member-Lifecycle Consumer"]
    n_memb["Membership Aggregate"]
    n_t_cohort[("point_cohort")]
    n_t_ledger[("point_ledger")]
    n_t_resv[("point_reservation")]
    n_t_member[("member")]
    n_t_outbox[("outbox")]
    n_cron1 -->|"trigger nightly"| n_expj
    n_expj -->|"findExpiringCohorts(now)"| n_cohort
    n_cohort -->|"Read due, unprotected points<br/>under the Member lock"| n_t_cohort
    n_expj -->|"appendExpiredEntry(<br/>memberId, −unprotected,<br/>entryType=Expired)"| n_lwrite
    n_lwrite --> n_t_ledger
    n_lwrite -->|"enqueueEvent(PointsExpired)"| n_relay
    n_relay --> n_t_outbox
    n_relay -->|"loyalty.ledger.v1"| n_msk
    n_cron2 -->|"trigger every 60s"| n_sweep
    n_sweep -->|"sweepExpiredHolds()"| n_resv
    n_resv -->|"UPDATE status = RELEASED<br/>WHERE status=HELD AND held_until<br/>at or before now"| n_t_resv
    n_resv -->|"enqueueEvent(ReservationReleased)"| n_relay
    n_msk -->|"loyalty.member.lifecycle.v1"| n_lifecycle
    n_lifecycle -->|"closeMember(customerId, reason)"| n_memb
    n_memb -->|"UPDATE status = CLOSED"| n_t_member
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_msk external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_expj,n_sweep,n_cohort,n_resv,n_lwrite,n_relay,n_lifecycle,n_memb service
    classDef storage fill:#26084720,stroke:#9271C6,stroke-width:2px
    class n_t_cohort,n_t_ledger,n_t_resv,n_t_member,n_t_outbox storage
```

**Notes on scheduled execution:**

- Both jobs run as **in-process Spring `@Scheduled` methods inside `loyalty-core` Pods**, not as k8s CronJobs: one less deployable lifecycle, one less retry semantic, and the job code lives next to the domain it operates on (Cohort/Ledger/Reservation).
- Because `loyalty-core` runs **multi-Pod**, every `@Scheduled` method is wrapped in **[ShedLock](https://github.com/lukas-krecan/ShedLock)** with the **`JdbcTemplateLockProvider`** against `loyalty-core RDS`. At each tick exactly one Pod acquires the lock and runs; the rest skip silently. The lock row carries `lock_until` so a crashed Pod releases the lock by timeout without operator intervention.
- For the Expiry Job, an additional **Postgres advisory lock keyed by `programId`** (`pg_try_advisory_xact_lock(:programId)`) is taken **inside the per-Program transaction**. This is belt-and-braces with ShedLock: ShedLock guarantees one Pod per tick; the advisory lock guarantees no two transactions on the same Program even if a future refactor parallelises programs across Pods.
- **Graceful shutdown.** Spring Boot's `SIGTERM → terminationGracePeriodSeconds` is configured to exceed the longest job's expected duration plus a safety margin (v1: 5 min). The job listens to `ContextClosedEvent` and finishes the in-flight per-Program transaction before the Pod exits, so k8s never SIGKILLs a half-committed Expiry run.
- The TTL Sweeper batches releases (default `LIMIT 500`) to keep transaction sizes bounded; it runs again 60s later if more work remains.
- Job success / failure surfaces to the standard observability stack (per [§7.2 Observability](../enterprise-architect.md#72-observability)) as: (a) **OTel metrics** — `scheduled_job.duration_seconds`, `scheduled_job.failures_total{job}`; (b) **Structured log line** with `job_name`, `lock_acquired`, `started_at`, `finished_at`, `outcome`. PagerDuty alerts fire off `failures_total > 0` over a 5-minute window. No k8s `Job` resource to watch, but the SLO contract is identical.

---

## 4. Component Inventory

The 13 components inside `loyalty-core`. Each is a Spring Boot `@Component` / `@Service` (or a Spring `@Configuration`-managed bean group), single-purpose, and tested independently. The "Writes" column names the **single** table each component is allowed to mutate — Loyalty's single-writer invariant (P5).

| # | Component | Bounded context | Writes (single-writer) | Reads | Triggered by |
|---|---|---|---|---|---|
| 1 | **REST API Layer** | (Cross-cutting) | — | — (delegates) | HTTPS / mTLS from BFFs and sibling services |
| 2 | **Membership Aggregate** | Membership | `member` (lifecycle columns) | `member` | API: opt-in, opt-out, close. Member-Lifecycle Consumer. |
| 3 | **Tier Projection** | Membership | `member` (tier columns only) | `point_ledger` (qualifying balance window), Program config | Same transaction as any `qualifying_delta ≠ 0` Ledger insert |
| 4 | **Ledger Service (Write)** | Ledger | `point_ledger` | `point_ledger` (idempotency check) | API: `earn()`, `commit()`, `release()`, `adjust()`; Expiry Job |
| 5 | **Balance Projection** | Ledger | `member` (`redeemable_balance`, `qualifying_balance`) | — | Ledger Service (every successful insert, same txn) |
| 6 | **Reservation Manager** | Ledger | `point_reservation` | `point_reservation`, `member.redeemable_balance` | API: `reserve()`, `commit()`, `release()`; TTL Sweeper |
| 7 | **Cohort Projection** | Ledger | `point_cohort` | `point_cohort` (FIFO scan) | Ledger Service on `Earned` and `Redeemed`/`Expired` entries; Expiry Job |
| 8 | **Approval Request Store** | Membership / Ledger | `approval_request` | `approval_request` | API from `loyalty-admin-bff`: `create approval-request` + `confirm` (4-eyes delegated to BEP) |
| 9 | **Audit Log Writer** | (Cross-cutting) | `core_audit_log` | — | Every admin write via API (interceptor) |
| 10 | **Expiry Job** | Ledger | — (calls Ledger Service) | `point_cohort`, Program config | Spring `@Scheduled` in-pod, ShedLock-guarded, per-Program nightly |
| 11 | **Reservation TTL Sweeper** | Ledger | — (calls Reservation Manager) | `point_reservation` | Spring `@Scheduled` in-pod, ShedLock-guarded, every 60s |
| 12 | **Outbox Relay** | (Cross-cutting) | `outbox` (status transitions) | `outbox` | Internal scheduler (1s tick); publishes to MSK |
| 13 | **Member-Lifecycle Consumer** | Membership | — (calls Membership Aggregate) | — | MSK topic `loyalty.member.lifecycle.*` (from `loyalty-integration-bridge`) |
| 14 | **RuleWorkflows** | Approval coordination | `rule_workflow_route` and `rule_workflow` | Program route, approval | Admin route change or keyed rule proposal |
| 15 | **WorkflowRelay** | Provider reconciliation | Workflow link and state | Frozen definition and Core decision | Scheduled polling and coordinated checker gate |
| 16 | **ExpiryConversions** | Cohort expiry | `expiry_conversion` and eligible cohort dates | Cohort, approval, notice | Proposal, checker, notifier and expiry processing |

**Notes on the inventory:**

- Core combines **Membership** and **Ledger** in one service so they can share a local transaction. Tier Projection is the bridge bean: it reads Ledger sums and writes Membership columns.
- There is deliberately **no** `Tier Service` — Tier is a *projection*, not an aggregate. It has no independent state machine; it is recomputed any time Qualifying Balance moves. (Glossary entry "Tier" in [`CONTEXT.md`](../domain-context.md).)
- **Why an Outbox Relay and not direct MSK publish?** The transactional-outbox pattern is the cheapest way to give "ledger insert and event publish must succeed together" without a distributed transaction across Postgres and Kafka. It's the operational complement to the single-writer invariant.
- **Approval requests live in Core.** A checker must differ from the maker. When IAM is enabled Core verifies the decision against bank evidence. Adjustments and the linked ledger entry commit locally. Activation crosses a service boundary and may need recovery.

---

## 5. Loyalty-Owned Tables in `loyalty-core RDS`

The [data catalogue](../supporting-artifacts/data-catalogue.md#3-loyalty-core) covers
the full schema through V27. V23–V25 add bank-scoped submission keys, frozen rule
requirements and a transactional workflow outbox. Each case keeps its provider,
business key, definition version, instance and WAIT execution across route changes.
`MATCHED` records reconciliation. Core remains the authority for the decision.


These are the tables `loyalty-core` exclusively owns. No other service has direct JDBC access.

| Table | Purpose | Notes |
|---|---|---|
| **`member`** | Master Member record per `(programId, customerId)`. Carries `redeemable_balance`, `qualifying_balance`, `current_tier`, lifecycle status. | PII-free (CustomerId only, per [`CONTEXT.md`](../domain-context.md) "PII Boundary"). Single-writer columns split between Membership Aggregate (lifecycle), Balance Projection (balances), Tier Projection (tier). |
| **`point_ledger`** | Append-only immutable record of every Point movement. | **Source of truth**. `(sourceRef, entryType)` is unique. No UPDATE or DELETE ever. |
| **`reservation_cohort`** | FIFO allocations by reservation and cohort. | Holds protect only their recorded allocations from expiry. |
| **`member_closure_receipt`** | Closure event ID, customer and event time. | Prevents a replay from closing a verified returning member. |
| **`point_reservation`** | Ordinary `HELD` and protected `RECONCILING` holds, then `COMMITTED` or `RELEASED`. | Expiry sweeps only ordinary holds. Uncertain bank transfers require an explicit settlement decision. |
| **`point_cohort`** | Per-`Earned`-entry consumption tracker for FIFO expiry. | Rebuildable projection. Loss does not destroy the Ledger. |
| **`approval_request`** | Maker, checker, target, decision evidence and lifecycle. | `PENDING`, `APPLYING`, `APPLIED`, `REJECTED` or `REVIEW`. Public references use `approval-<id>`. The raw bank proof is never a response field. |
| **`core_audit_log`** | Per-service audit trail for every BEP-originated write. | `{actor_keycloak_id, action, entity_type, entity_id, before_json, after_json, occurred_at, prev_hash, row_hash}`. PostgreSQL enforces insert-only audit rows with hash links. Independent WORM archival and retention require deployment controls. |
| **`outbox`** | Transactional-outbox staging for `loyalty.member.*` and `loyalty.ledger.*` events. | Core stages each event with the business write. The relay marks it sent after broker acknowledgement. |
| **`shedlock`** | ShedLock distributed-lock table: one row per `@Scheduled` method name with `lock_until`, `locked_at`, `locked_by` columns. | Owned by the ShedLock library; not domain data. Required because `loyalty-core` runs multi-Pod and must serialise scheduled-job execution. |

---

## 6. External Edges Re-exposed from L2

These are the edges `loyalty-core` exposes at the L2 boundary. They are reproduced here only to anchor §3 — full mechanism (REST URI / topic name) is in OpenAPI / AsyncAPI catalogues.

| Direction | Counterparty | Mechanism | Triggers which component |
|---|---|---|---|
| Sync inbound | `loyalty-mobile-bff` | REST/JSON via mTLS | REST API Layer → Membership Aggregate / Tier Projection (read) |
| Sync inbound | `loyalty-admin-bff` | REST/JSON via mTLS | REST API Layer → Approval Request Store, Membership Aggregate, Audit Log Writer |
| Sync inbound | Bridge | `POST /v2/customer-identities/lookup` | Resolve customer before v2 translation |
| Sync outbound | Earning and Redemption | REST | Check approved target and match activation receipt |
| Sync outbound | Bank IAM and assigned workflow provider | REST | Verify proof and reconcile linked cases |
| Async inbound | Bridge reversals and fraud alerts | Kafka | Grant recovery and scoped fraud projection |
| Sync inbound | `loyalty-earning` | REST/JSON via mTLS | REST API Layer → Ledger Service (`earn()` writes) |
| Sync inbound | `loyalty-redemption` | REST/JSON via mTLS | REST API Layer → Reservation Manager (`reserve`/`commit`/`release`) |
| Async outbound | Shared MSK Kafka — `loyalty.member.*`, `loyalty.ledger.*` | Kafka producer (Outbox Relay) | Outbox Relay |
| Async inbound | Shared MSK Kafka — `loyalty.member.lifecycle.*` (from `loyalty-integration-bridge`) | Kafka consumer | Member-Lifecycle Consumer → Membership Aggregate |
| JDBC | `loyalty-core RDS` | JDBC (HikariCP) | All components owning a table |

---

## 7. Invariants & Cross-References

The reasons `loyalty-core` exists as one deployable and not several:

- **Same-transaction guarantee for Membership + Ledger.** Tier evaluation, balance projection updates, and Ledger inserts must commit-or-roll-back together. Splitting them into separate services would force a 2PC or a saga over what is conceptually one decision.
- **Single-writer-per-table** — Principle P5 ([Arch §3](../enterprise-architect.md#2-architectural-principles)). The Component Inventory table's "Writes" column is the enforcement contract.
- **Append-only Ledger.** The Ledger Service is the **only** component that may `INSERT` into `point_ledger`, and that component never `UPDATE`s or `DELETE`s rows. Corrections are new compensating entries.
- **Idempotency on every Ledger write** — `(sourceRef, entryType)` uniqueness. Replays of an `EarnEvent`, a `commit()`, or an `Expired` cohort are silent no-ops.
- **Two-phase redemption with separate Reservation table.** Reservation state changes are mutable; Ledger state is not. Mixing them would break the immutability invariant.
- **FIFO consumption from earn date.** Cohort Projection enforces FIFO and is the only legal way to mark Earned points as consumed.
- **Workflow routing.** [Base Compose](../guides/workflow-engine.md) observes rule proposals for Program 1 through `loyalty-rule` v1. Bank profiles require explicit routes. New rule proposals follow `OFF`, `OBSERVE`, `COORDINATE` or `PAUSED`. Only coordination gates the first decision on a verified live WAIT. Ambiguous instances or conflicting history require [operator review](../supporting-artifacts/extension-lab.md).
- **Approval recovery.** Confirm with the original checker and proof after a lost response. Core checks the owning service’s activation receipt and expected revision before another attempt. A conflicting outcome goes to review.
- **Transactional outbox for outbound events** — keeps "ledger insert" and "event publish" in the same Postgres transaction without a distributed transaction across Postgres and Kafka.

Next L3 view: [`level-3-loyalty-earning.md`](level-3-loyalty-earning.md) — Rule Engine, DSL Interpreter, Cap Counter, Earn Source Registry.

---

*End of document.*
