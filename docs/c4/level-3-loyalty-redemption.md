# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-redemption`

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference design and lab implementation |
| Last updated | 2026-12-20 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.3 |
| Preceding view | [`level-2-containers.md`](level-2-containers.md) |
| Sibling views | [`level-3-loyalty-core.md`](level-3-loyalty-core.md), [`level-3-loyalty-earning.md`](level-3-loyalty-earning.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **[Policy controls](../dsl/business-policies.md).** Eligibility includes an optional minimum tenure. The per-member cap accounts for active reservations before fulfillment.

> **Implemented lab behavior.** Cashback may settle during the request or later. A bank order with an unknown result retains its protected Core hold. Status queries, callbacks and reconciliation use the same bank order ID. A timed-out voucher follows a separate release and late-delivery review process. A bank report is evidence for investigation and does not itself move points. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 3 — Component** view for the `loyalty-redemption` service. Its single job is to answer:

> **What components live inside `loyalty-redemption`, how does the two-phase redemption Saga coordinate Reservation + Fulfillment + Commit, and what is the contract every Fulfillment Adapter must satisfy?**

It zooms inside the single `loyalty-redemption` rectangle drawn at [L2 §3.1](level-2-containers.md#31-static-topology). `loyalty-redemption` co-locates two bounded contexts — **Reward** and **Fulfillment** — in one deployable so that the Redemption Saga can call Adapters **in-process** for the sub-second paths (Cashback, Internal Voucher, Sweepstakes) and *only* hand off async for the partner-dependent path (3rd-Party Voucher).

**In scope:**

- The application-level components inside `loyalty-redemption`.
- Supported flows for cashback, bill-payment vouchers, partner vouchers, sweepstakes entries and tier boosts.
- The adapter SPI. Material goods and charity return provider unavailable.
- Ordinary orders move from `RESERVED` into `FULFILLING`. Cashback can enter `RECONCILING`. Final states include `COMMITTED`, `RELEASED` and `FAILED`.
- The 3rd-Party Voucher async completion path (partner webhook → Bridge → Redemption → Engine → SDK worker).

**Out of scope (deliberately):**

- Ledger semantics inside `reserve()` / `commit()` / `release()` — those are L3 of `loyalty-core`.
- The Bridge's translation of the partner webhook into the canonical resume event — that is L3 of `loyalty-integration-bridge`.
- Wire-format detail of partner / Payment Hub APIs.

---

## 2. Reading the Diagrams

The orchestrator accepts orders from Mobile BFF. The resume consumer handles partner outcomes and Core hold releases. The cashback recovery job looks up unresolved bank orders and retries settlement. Core owns the [ordinary reservation sweeper](level-3-loyalty-core.md#33-scheduled-async-paths).

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All components + tables + structural relationships + the fulfillment adapters | *What lives inside `loyalty-redemption` and how is the Adapter framework wired?* |
| **§3.2 Cashback** | Reserve, submit, look up and settle | *How is a missing bank response recovered?* |
| **§3.3 3rd-Party Voucher Async Path** | Partner evidence, Engine wait and worker settlement | *How does the Saga survive a slow / unreliable partner?* |

**Common legend** is identical to [`level-3-loyalty-core.md` §2](level-3-loyalty-core.md#2-reading-the-diagrams). Conventions specific to this service:

- A **Fulfillment Adapter** is a pluggable component implementing the `FulfillmentAdapter` SPI. The Saga Orchestrator dispatches to one by Reward Type.
- Third-party vouchers can wait for a signed callback. Cashback uses a dedicated processor with durable bank-order recovery.

---

## 3. The Diagrams

The static view shows the reference topology. See the [service guide](../services/loyalty-redemption.md) and the component inventory in §4 for the current implementation.


### 3.1 Static Topology

```mermaid
flowchart TB
    n_mbff["loyalty-mobile-bff"]
    n_abff["loyalty-admin-bff"]
    n_core["loyalty-core"]
    n_camp["loyalty-campaign"]
    n_bridge["loyalty-integration-bridge"]
    n_payhub["Payment Hub"]
    n_voucher["3rd-Party Voucher<br/>Provider"]
    n_msk["Shared MSK Kafka"]
    n_engine["Rochallor Engine"]
    subgraph section1["loyalty-redemption"]
        subgraph section2["Inbound"]
            n_api["REST API Layer"]
            n_resume_c["Resume Consumer"]
        end
        subgraph section3["Reward Context"]
            n_catalog["Reward Catalogue"]
            n_elig["Eligibility Engine"]
        end
        subgraph section4["Fulfillment Context"]
            n_saga["Redemption Orchestrator<br/>(Saga)"]
            n_spi["Adapter Framework / SPI"]
            n_a_cash["CashbackProcessor<br/>+ CashbackRecovery"]
            n_a_tier["TierBoostAdapter"]
            n_a_bill["BillPaymentVoucherAdapter"]
            n_a_3p["ThirdPartyVoucherAdapter"]
            n_worker["RochallorVoucherAdapter<br/>Relay and SDK worker"]
            n_a_swp["SweepstakesAdapter"]
        end
        subgraph section5["Cross-cutting"]
            n_ledger["Ledger Client"]
            n_audit["Audit Log Writer"]
            n_relay["Outbox Relay"]
        end
        subgraph section6["Data Tier (loyalty-redemption RDS)"]
            n_t_reward[("reward")]
            n_t_inv[("reward_inventory")]
            n_t_elig[("reward_eligibility")]
            n_t_saga[("redemption_saga")]
            n_t_workflow[("voucher_workflow")]
            n_t_audit[("redemption_audit_log")]
            n_t_outbox[("outbox")]
        end
    end
    n_mbff -->|"browse / submit"| n_api
    n_abff -->|"Reward CRUD"| n_api
    n_bridge -->|"voucher outcome via Kafka"| n_resume_c
    n_core -->|"ReservationReleased via Kafka"| n_resume_c
    n_api --> n_catalog
    n_api -->|"submitRedemption()"| n_saga
    n_api --> n_audit
    n_resume_c -->|"resumeSaga(externalRef, outcome)"| n_saga
    n_saga -->|"check(member, reward)"| n_elig
    n_saga -->|"reserve / commit / release"| n_ledger
    n_saga -->|"dispatch(rewardType)"| n_spi
    n_saga --> n_a_cash
    n_spi --> n_a_tier
    n_spi --> n_a_bill
    n_spi --> n_a_3p
    n_spi --> n_a_swp
    n_saga --> n_relay
    n_a_cash -->|"dispatch once / lookup by order<br/>ID"| n_payhub
    n_a_bill -.- info7["Synthetic voucher reference"]
    n_a_3p -->|"provision(SKU)"| n_voucher
    n_saga -->|"Save reference and evidence"| n_t_workflow
    n_worker --> n_t_workflow
    n_worker -->|"Start, signal and poll"| n_engine
    n_worker -->|"Verified settlement"| n_saga
    class n_engine external
    class n_t_workflow storage
    class n_worker service
    n_a_swp -->|"Drawing.recordEntry"| n_camp
    n_catalog --> n_t_reward
    n_catalog --> n_t_inv
    n_elig --> n_t_elig
    n_saga --> n_t_saga
    n_audit --> n_t_audit
    n_relay --> n_t_outbox
    n_ledger -->|"POST /reservations, /commit,<br/>/release"| n_core
    n_relay -->|"loyalty.redemption.*"| n_msk
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_mbff,n_abff,n_core,n_camp,n_bridge,n_payhub,n_voucher,n_msk external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_api,n_resume_c,n_catalog,n_elig,n_saga,n_spi,n_a_cash,n_ledger,n_audit,n_relay service
    classDef storage fill:#26084720,stroke:#9271C6,stroke-width:2px
    class n_t_reward,n_t_inv,n_t_elig,n_t_saga,n_t_audit,n_t_outbox storage
```

### 3.2 Cashback and bank settlement

A customer supplies a stable idempotency key. The protected flow verifies account ownership and the step-up proof against the quoted terms. The worker can recover after the initial HTTP response.

```mermaid
sequenceDiagram
    participant Mobile as Mobile
    participant Redemption as Redemption
    participant Core as Core
    participant Bank as Bank adapter
    Mobile->>Redemption: Program, reward, account, key and proof
    Redemption->>Bank: Verify ownership and step-up in protected mode
    Redemption->>Redemption: Save order ID, terms and inventory claim
    Redemption->>Core: Reserve points for the same order
    Core-->>Redemption: Protected hold
    Redemption->>Redemption: Persist dispatch claim
    Redemption->>Bank: Submit order once
    alt Unknown or pending outcome
        Redemption-->>Mobile: 202 pending
        loop Until a decision or manual review
            Redemption->>Bank: Look up the original order
        end
    end
    alt Confirmed paid
        Redemption->>Core: Commit the matching reservation
        Core-->>Redemption: Ledger entry
        Redemption->>Redemption: Complete and enqueue terminal event
    else Confirmed decline
        Redemption->>Core: Release the matching reservation
        Redemption->>Redemption: Return inventory and record failure
    else Unresolved
        Redemption->>Redemption: Keep the hold and expose a review case
    end
```

**Why this design:**

- **Eligibility before reserve** — cheap rejects (wrong tier, segment, validity, per-Member cap) shouldn't tie up balance. Eligibility is read-only against `reward_eligibility` and the Member's projection in `loyalty-core`.
- **Saga state in `redemption_saga`** — explicit state machine, not implicit. Lets us audit "where did this redemption stop?" and lets the Resume Consumer (§3.3) pick up async outcomes by `externalRef`.
- **Adapter contract.** Each implementation declares `supportedType()`, implements `fulfil(SagaContext)` and can override `resume(String, PartnerOutcome)`. Register the bean and reward type together. The protected cashback processor owns dispatch and recovery for bank orders.
- **Sweepstakes uses the same Saga** — the only difference is that the SweepstakesAdapter calls `loyalty-campaign`'s `Drawing.recordEntry` instead of Payment Hub. Same `reserve` → fulfil → `commit` shape. (T-13 internal touchpoint.)

### 3.3 3rd-Party Voucher Async Path

A third-party voucher can take minutes to provision. Mobile receives `202 FULFILLING` and polls the same order. The hold stays in Core. Bridge publishes the signed result to `loyalty.fulfillment.resume.v1`. The consumer saves the evidence. Rochallor Engine selects the task for the Redemption worker.

```mermaid
sequenceDiagram
    participant mbff as loyalty-mobile-bff
    participant saga as Redemption Orchestrator
    participant engine as Rochallor Engine
    participant worker as SDK worker
    participant adp as ThirdPartyVoucherAdapter
    participant partner as 3rd-Party Voucher<br/>Provider
    participant bridge as loyalty-integration-bridge
    participant msk_resume as loyalty.fulfillment.resume.v1
    participant resume_c as Resume Consumer
    participant ledger_cli as Ledger Client
    participant core as loyalty-core
    Note over mbff,core: Submit (sync, returns FULFILLING)
    mbff->>saga: submit(voucherRewardId)
    saga->>saga: Persist intent and workflow reference
    saga->>adp: fulfil(saga)
    adp->>partner: POST /provision<br/>{sku, customerRef=sagaId}
    partner-->>adp: 202 Accepted, externalRef
    adp-->>saga: PENDING(externalRef)
    saga->>saga: UPDATE status=FULFILLING,<br/>external_ref=externalRef
    saga-->>mbff: 202 Accepted<br/>{status=FULFILLING}
    Note right of mbff: Mobile App shows 'Voucher provisioning…' and<br/>polls.
    Note over mbff,mbff: Hours / minutes later — partner completes
    partner->>bridge: POST /webhooks/voucher<br/>{jobHandle, status, voucherCode}
    bridge->>bridge: Translate to canonical event,<br/>verify HMAC signature
    bridge->>msk_resume: publish loyalty.fulfillment.resume.v1<br/>{externalRef, outcome, payload}
    Note over mbff,msk_resume: Resume Consumer drains
    msk_resume->>resume_c: resume event
    resume_c->>saga: resumeSaga(externalRef, outcome)
    saga->>saga: Save provider evidence locally
    saga->>engine: Relay finds or starts loyalty-voucher v1
    saga->>engine: Signal outcome after linking
    worker->>engine: Poll for service tasks
    engine-->>worker: Commit or release
    worker->>saga: Match instance, reference and outcome
    alt outcome=SUCCESS
        saga->>ledger_cli: commit(reservationId, externalRef)
        ledger_cli->>core: POST /reservations/{reservationId}/commit
        saga->>saga: UPDATE status=COMMITTED
    else outcome=FAILURE
        saga->>ledger_cli: release(reservationId)
        ledger_cli->>core: POST /reservations/{reservationId}/release
        saga->>saga: Restore inventory and mark FAILED
    end
```

The relay runs independently of provisioning. Either callback or instance link can
arrive first. The [Engine guide](../guides/workflow-engine.md) covers the wait, job
replay, expiry and recovery paths.

**Notes on resume:**

- **Saga survives Pod restarts** — state is in `redemption_saga`, keyed by `externalRef` and `sagaId`. Resume Consumer is a stateless Kafka consumer; partition assignment is the only thing that ties a resume to a specific pod.
- **Webhook replay.** A valid duplicate callback can reach Redemption. The saga checks its terminal state. Delivery after release records one late-voucher observation.
- **Ordinary hold timeout.** The default reservation TTL is 900 seconds. Core publishes a release, and Redemption restores inventory once. Protected cashback holds survive the sweeper.

---

## 4. Component Inventory

| # | Component | Bounded context | Writes | Reads | Triggered by |
|---|---|---|---|---|---|
| 1 | **REST API Layer** | (Cross-cutting) | — | — | HTTPS / mTLS from `loyalty-mobile-bff`, `loyalty-admin-bff` |
| 2 | **Resume Consumer** | Fulfillment | — | — | MSK topic `loyalty.fulfillment.resume.v1` |
| 3 | **Reward Catalogue** | Reward | `reward`, `reward_inventory` | `reward`, `reward_inventory` | API: catalogue browse + admin CRUD |
| 4 | **Eligibility Engine** | Reward | — | `reward_eligibility`, Member projection (via Ledger Client) | Saga (before reserve) |
| 5 | **Redemption Orchestrator (Saga)** | Fulfillment | `redemption_saga` | `redemption_saga` | API: `submit()`; Resume Consumer: `resume()` |
| 6 | **Adapter Framework / SPI** | Fulfillment | — | — | Saga: `dispatch(rewardType)` |
| 7 | **CashbackProcessor and CashbackRecovery** | Fulfillment | Bank order and saga | Original terms and receipt | Submit, status lookup or scheduled recovery |
| 8 | **BillPaymentVoucherAdapter** | Fulfillment | — | — | SPI |
| 9 | **ThirdPartyVoucherAdapter** | Fulfillment | — | — | SPI |
| 10 | **SweepstakesAdapter** | Fulfillment | — | — | SPI |
| 11 | **Ledger Client** | (Anti-corruption) | — | — | Saga (`reserve`/`commit`/`release`) |
| 12 | **Audit Log Writer** | (Cross-cutting) | `redemption_audit_log` | — | Every admin write via API (interceptor) |
| 13 | **Outbox Relay** | Publication | `outbox` | Staged terminal events | Scheduler |
| 14 | **TierBoostAdapter** | Fulfillment | — | Positive `qualifyingDelta` | Core applies the grant with the debit |
| 15 | **ResumeConsumer** | Fulfillment | Via orchestrator | Partner outcome or Core release | Kafka |
| 16 | **VoucherWorkflows** | Fulfillment | `voucher_workflow` | Local outcome and instance link | Order, provider evidence and expiry |
| 17 | **RochallorVoucherAdapter** | Fulfillment | Relay lease, link and signal timestamp | Workflow definition version, reference and outcome | Scheduler and SDK worker |

**Notes on the Adapter framework:**

```text
interface FulfillmentAdapter {
  RewardType supportedType();
  FulfilmentResult fulfil(SagaContext ctx);
  Optional<FulfilmentResult> resume(String externalRef, PartnerOutcome o);
}
```

- Cashback records bank dispatch and supports pending outcomes. Look up the existing order after a lost response. Bill-payment and sweepstakes use the ordinary adapter path.
- Asynchronous adapters (3rd-Party Voucher) return `PENDING(externalRef)` from `fulfil()` and implement `resume()`.
- The Saga is **the only consumer of the SPI** — adapters are not directly callable from the API layer.

---

## 5. Loyalty-Owned Tables in `loyalty-redemption RDS`

| Table | Purpose | Notes |
|---|---|---|
| **`reward_type`** | Catalogue of fulfillment types. | Resolve the adapter by type. |
| **`reward`** | Program terms, point cost, revision and earlier activation receipts. | A pause creates a new draft revision. Reapproval changes future orders. |
| **`reward_inventory`** | Optional per-Reward inventory caps (e.g. limited-edition voucher run). | Atomic decrement on reserve; restored on release. |
| **`reward_eligibility`** | Per-Reward gates: Tier, segment, tenure, currency, per-Member cap. | Read-only on the hot path; authored in BEP. |
| **`redemption_saga`** | Order terms, hold, bank outcome and terminal state. | Redemption serializes settlement by locking the saga. |
| **`redemption_idempotency`** | Maps the request key to the original saga. | Retain through retries and upgrades. |
| **`voucher_workflow`** | V9 link, pinned definition version, outcome and relay lease. | Store the voucher code locally. The SDK worker checks the instance and evidence before settlement. |
| **`redemption_audit_log`** | Per-service audit trail for every BEP-originated Reward write. | PostgreSQL enforces insert-only audit rows with hash links. Independent WORM archival and retention require deployment controls. |
| **`shedlock`** | Legacy scheduler table retained for upgrades. | Outbox workers lock pending rows. Cashback workers claim each order under its saga lock and persist the next check. |
| **`outbox`** | Transactional-outbox staging for `loyalty.redemption.*`. | Drained by Outbox Relay. |

V8 retains earlier activation receipts. For an accepted order, keep the original point
cost and revision. For a new order, reject a stale quote with `409 QUOTE_CHANGED`
before holding points or inventory. See the [service recovery guide](../services/loyalty-redemption.md).

---

## 6. External Edges Re-exposed from L2

| Direction | Counterparty | Mechanism | Triggers which component |
|---|---|---|---|
| Sync inbound | `loyalty-mobile-bff` | REST/JSON via mTLS | REST API Layer → Reward Catalogue, Saga |
| Sync inbound | `loyalty-admin-bff` | REST/JSON via mTLS | REST API Layer → Reward Catalogue (admin) |
| Sync outbound | `loyalty-core` | REST/JSON via mTLS | Ledger Client (`reserve`/`commit`/`release`) |
| Sync outbound | `loyalty-campaign` | REST/JSON via mTLS | SweepstakesAdapter (`Drawing.recordEntry`) |
| Sync outbound | Payment Hub | HTTP | Dispatch and status lookup under one bank order ID |
| Sync outbound | 3rd-Party Voucher Provider | REST/JSON | ThirdPartyVoucherAdapter (provision) |
| Outbound to private Engine | Rochallor Engine | Instance REST API and Java worker SDK | Relay looks up, starts and signals cases. Worker polls and completes settlement jobs. |
| Async inbound | `loyalty.ledger.v1` | Kafka | Resume Consumer processes `ReservationReleased` |
| Async inbound | Shared MSK Kafka — `loyalty.fulfillment.resume.v1` (from Bridge) | Kafka consumer | Resume Consumer → Saga |
| Async outbound | Shared MSK Kafka — `loyalty.redemption.*` | Kafka producer (Outbox Relay) | Outbox Relay |
| JDBC | `loyalty-redemption RDS` | JDBC (HikariCP) | All components owning a table |

---

## 7. Invariants & Cross-References

- **Two-phase redemption with a separate Reservation table.** The Saga state in `redemption_saga` mirrors but does not replace the Reservation row in `loyalty-core`.
- **Durable settlement.** Keep an unresolved payout in `RECONCILING` and expose `PENDING` to the customer. Operations can inspect late vouchers and uncertain cashback separately.
- **Adapters are an SPI, not a kitchen-sink interface** — adding an adapter is bounded: implement one Java interface, register one bean, add one `RewardType` enum value, add one row of test coverage. Saga code does not change.
- **Saga ownership.** The orchestrator and cashback processor persist state. Provider results alone cannot settle the Core hold.
- **Compensation by `release()`, not by deleting** — failed fulfilments release the Reservation; they never UPDATE or DELETE Ledger rows (P5).
- **Bill-payment vouchers** use synthetic references. Real PDF storage remains a deployment integration.

Next L3 view: [`level-3-loyalty-campaign.md`](level-3-loyalty-campaign.md) — Campaign Aggregate, Drawing Scheduler, Winner Selection.

---

*End of document.*
