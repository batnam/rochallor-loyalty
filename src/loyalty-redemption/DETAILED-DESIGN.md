# loyalty-redemption — Detailed Design & User Guide

A self-contained companion to [C4 L3 `loyalty-redemption`](../../docs/c4/level-3-loyalty-redemption.md),
the internal API ([`loyalty-redemption.yaml`](../../docs/openapi/internal/loyalty-redemption.yaml)) and
the domain events ([`asyncapi/loyalty-redemption.yaml`](../../docs/asyncapi/loyalty-redemption.yaml)).

---

> **[Policy controls](../../docs/dsl/business-policies.md).** EligibilityEngine checks optional `minTenureDays` against the membership supplied by Core. Missing tenure cannot satisfy a minimum. In-flight reservations count toward per-member limits until released.

## 0. What this service is

The two-phase **redemption Saga**. A Member taps "Redeem" in the app → Mobile BFF calls
`POST /redemptions` → the Saga:

1. **Eligibility** — gate cheaply (tier / segment / currency / tenure / per-Member cap / balance).
2. **Reserve** (Phase 1) — hold points in `loyalty-core` (`POST /reservations`, status `HELD`).
3. **Fulfil** — dispatch the `FulfillmentAdapter` for the Reward Type.
4. **Commit** (Phase 2) on adapter SUCCESS (`POST /reservations/{id}/commit` → immutable `Redeemed`
   entry), or **Release** on FAILURE (balance restored, no Ledger entry).

Cashback uses a protected `POST /reservations/cashback` hold and can enter
`RECONCILING`. A partner voucher waits in `FULFILLING`. A Core release event on
`loyalty.ledger.v1` lets Redemption restore stock after a normal hold expires.
A late voucher goes to reconciliation. Terminal outcomes use the outbox.

---

## 1. Bounded context & neighbours

- **Inbound:** `loyalty-mobile-bff` (submit / poll), `loyalty-admin-bff` (Reward CRUD), and
  `loyalty.fulfillment.resume.v1` (partner webhook, via the bridge).
- **Outbound:** `loyalty-core` (Reservation API + Member projection), **Payment Hub** (Cashback),
  **3rd-Party Voucher provider** (voucher provisioning), **`loyalty-campaign`** (Sweepstakes entry —
  the T-13 surface, now wired to campaign's shipped `POST /drawings/{id}/entries` contract),
  **S3** (voucher PDFs — deferred).
- **Owns:** `loyalty-redemption RDS` (Reward catalogue + Saga state) and the `loyalty.redemption.*`
  topics.

It is a **client** of core's Ledger — it never touches `point_ledger`. Two bounded contexts (Reward,
Fulfillment) are co-deployed so adapter dispatch is an in-process call.

---

## 2. The Saga state machine (the heart of the service)

```mermaid
stateDiagram-v2
    RESERVED --> RECONCILING : Protected cashback
    RECONCILING --> COMMITTED : Paid
    RECONCILING --> FAILED : Confirmed failure
    RESERVED --> FULFILLING : Ordinary fulfillment
    FULFILLING --> COMMITTED : Delivered
    FULFILLING --> RELEASED : Expired or cancelled
    FULFILLING --> FAILED : Adapter or partner failure
    RESERVED --> RELEASED : Cancelled before fulfillment
    RESERVED --> FAILED : Preparation failed
```

`COMMITTED`, `RELEASED`, `FAILED` are **terminal** — they reject every further transition. The
orchestrator and cashback processor persist transitions. `SagaStatus.canTransitionTo` enforces legality, so an out-of-order
move (e.g. committing a released saga) throws rather than corrupting the machine. This is also what
makes a **duplicate resume** on an already-finished saga a safe no-op (L3 §3.3 webhook idempotency).

---

## 3. The Fulfillment SPI

```java
interface FulfillmentAdapter {
  RewardType supportedType();
  FulfilmentResult fulfil(SagaContext ctx);                              // SUCCESS | FAILURE | PENDING
  Optional<FulfilmentResult> resume(String externalRef, PartnerOutcome); // async only; default empty
}
```

- `AdapterRegistry` resolves exactly one adapter per `RewardType` at wiring time; a duplicate
  registration fails fast, an unknown type is a hard error (never a silent skip).
- **Cashback** uses the durable bank-order path (§4). An uncertain payment requires lookup.
- **Bill payment** creates a synthetic voucher. **Sweepstakes** records an entry in Campaign.
- **Tier boost** requires a positive `qualifyingDelta`. Core applies it with the points debit.
- **Partner vouchers** can wait for the signed callback or verified provider lookup (§5).
- **Material goods and charity** return failure because their providers are unavailable.

---

## 4. Cashback submission and recovery

An eligible request captures the selected reward revision, point cost, payout in minor
units, account tag, program, member and stable UUID. With IAM enabled, verify the
customer's authority over the account and the one-use step-up proof before creating
the saga. A replay must match the original request. Never log the proof or raw account.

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

A dispatch claim is durable before the outbound request. A crash before dispatch can
be resolved through the hold lookup and cancellation. After dispatch use status lookup
only. Each recovery worker reads due orders and locks one saga at a time. It rechecks
the deadline and persists the next check before making a status or settlement call.
After a worker crash, other orders can continue immediately. The claimed order
becomes eligible again at its own deadline. Recovery never issues a bank payment.

A pending result, timeout or unreadable receipt keeps the hold. The worker stores
a terminal decision before retrying settlement in Core. Only a confirmed decline or a
safe pre-dispatch cancellation permits release. Manual review uses
`GET /reconciliation/cashback`. Do not resubmit a payment to clear the queue.

Partner vouchers have a different lifecycle. A late delivery after release is recorded
for operations and does not reopen a terminal saga. List cases with
`GET /reconciliation/vouchers`. Use the per-case lookup only with a provider that
supports it. V4–V8 cover order recovery, late evidence, amount units and activation receipts.

## 5. The async path — third-party vouchers

In Compose, `RochallorVoucherAdapter` starts or recovers `loyalty-voucher` v1 and
signals a verified outcome. It runs the SDK worker inside Redemption. See the
[Engine runbook](../../docs/guides/workflow-engine.md) for deployment, recovery and route settings.

```mermaid
sequenceDiagram
    participant M as Mobile BFF
    participant R as Redemption
    participant C as Core
    participant P as Voucher partner
    participant B as Bridge and Kafka
    participant E as Rochallor Engine
    participant W as Redemption SDK worker
    M->>R: Submit with idempotency key
    R->>C: Reserve points
    R->>R: Allocate stock and commit order, key and workflow reference
    par Provision once
        R->>P: Request voucher
        P-->>R: Pending handle
        R-->>M: 202 FULFILLING
    and Establish wait
        R->>E: Find or start by reference and pinned version
        E-->>R: Instance waiting at outcome
    end
    alt Provider reports a result
        P->>B: Signed webhook
        B->>R: loyalty.fulfillment.resume.v1
        R->>R: Persist evidence under the saga lock
        R->>E: Signal ISSUED or DECLINED
        W->>E: Poll for work
        E-->>W: Commit or release job
        W->>R: Verify reference, instance and outcome
        alt Issued
            R->>C: Commit held points
        else Declined
            R->>C: Release points
            R->>R: Restore inventory
        end
        R->>R: Save terminal order and outbox
        W->>E: Complete job
    else Core hold expires first
        C-->>R: ReservationReleased via Kafka
        R->>R: Mark RELEASED and restore inventory once
        R->>E: Signal EXPIRED when connected
    end
```

An early callback can arrive before the instance is linked. The relay picks up the saved
outcome when the link is ready. A verified provider lookup can supply the same evidence.
The worker never provisions a voucher. A terminal order is safe to replay. A delivery
after release enters the late-voucher queue. Orders opened without a workflow row,
including pre-V9 orders, keep their original local settlement path.

---

## 6. Authoring & the approval gate

```mermaid
sequenceDiagram
    participant abff as loyalty-admin-bff
    participant api as RewardController
    participant cat as RewardCatalogue
    participant elig as EligibilityEngine
    participant audit as AuditLogWriter
    participant db as redemption RDS (1 txn)
    Note over abff,db: Create (always DRAFT)
    abff->>api: POST /programs/{id}/rewards<br/>{rewardTypeCode, name, pointCost, eligibility,<br/>inventoryTotal} (X-Actor)
    api->>cat: createReward(actor, ...)
    cat->>db: reward_type exists? (else 400 UNKNOWN_REWARD_TYPE)
    cat->>db: INSERT reward (status=DRAFT)
    cat->>db: INSERT reward_eligibility / reward_inventory (if<br/>supplied)
    cat->>audit: record(actor, CREATE, Reward, id, before=null,<br/>after)
    audit->>db: prevHash = last row hash,<br/>rowHash = SHA-256(prev ‖ actor ‖ action ‖ ... ‖<br/>after),<br/>INSERT redemption_audit_log
    api-->>abff: 201 Created {status=DRAFT}
    Note over abff,abff: Draft activation
    participant approvals as Core approvals
    abff->>approvals: Request activation of draft
    approvals->>api: Read draft program and revision
    approvals-->>abff: Pending request for independent checker
    abff->>approvals: Confirm with checker and bank evidence
    approvals->>approvals: Validate decision and persist APPLYING
    approvals->>api: GET /rewards/{rewardId} and check activation receipt
    opt No receipt, expected version unchanged
        approvals->>api: PATCH /rewards/{rewardId} with approved reference,<br/>request ID and version
        api->>db: Persist ACTIVE and activation request ID
        api->>audit: Record activation
        api-->>approvals: Activated revision
    end
    approvals-->>abff: APPLIED or REVIEW
    Note over abff,abff: Eligible read (read-only projection)
    abff->>api: GET /programs/{id}/rewards/eligible?memberId=
    api->>cat: listActive(programId)
    loop each active reward
        api->>elig: isEligible(rules, member projection,<br/>priorRedemptions)
    end
    api-->>abff: 200 OK [rewards the member can redeem]
```

- `POST /programs/{id}/rewards` creates a Reward as **DRAFT**.
- **Activation.** An Admin PATCH to `ACTIVE` opens a pending approval. After independent confirmation Core supplies the public reference, `approvalRequestId` and `expectedVersion`. The owner returns `activationRequestId` on reads so Core can distinguish a lost response from a conflicting change. Archiving applies directly.
- Pause an active offer with `status=DRAFT`, `expectedVersion` and optional `pointCost`. A fresh `REWARD_CHANGE` approval activates the next revision. V8 preserves earlier activation receipts. A new order with a stale `rewardRevision` returns `409 QUOTE_CHANGED` before stock or points are held. A replay of an accepted order uses the original terms.
- `GET /programs/{id}/rewards/eligible?memberId=` runs the active catalogue through the Eligibility
  Engine for one member (read-only).
- Every admin write is recorded in `redemption_audit_log` — SHA-256 hash-chained + DB-immutable
  (insert-only trigger).

---

## 7. Data & config reference

**Tables** (`loyalty-redemption RDS`): `reward_type` (seeded), `reward`, `reward_inventory`,
`reward_eligibility`, `redemption_saga`, `redemption_idempotency`, `redemption_audit_log`, `outbox`,
`shedlock`, `voucher_workflow`. Migrations V1–V3 define the catalogue. V4–V6 persist payout recovery,
late voucher and currency evidence. V7–V8 retain activation receipts. V9 adds the link, outcome and relay lease for new partner vouchers. See the
[data catalogue](../../docs/supporting-artifacts/data-catalogue.md#5-loyalty-redemption).

**Config** (`redemption.*`): `topics.{fulfillment-resume,redemption-completed,redemption-failed}`,
`core.base-url`, `payment-hub.base-url`, `voucher-partner.base-url`, `campaign.base-url`,
`reservation-ttl-seconds`, `workflow.url`, `outbox.relay-batch-size`, `default-program-id`.

---

## 8. Implementation notes

- **Jackson 2/3 split:** Spring Boot 4's web layer is Jackson 3; the platform pins Jackson 2. DTO fields
  carrying open JSON (`fulfillmentParams`, `eligibility`, `parameterSchema`) are typed `Object`
  (Map/List trees), not Jackson tree nodes — the same approach earning uses for its DSL.
- **RestClients pinned to HTTP/1.1** — the JDK client otherwise negotiates HTTP/2, flaky against some
  servers and the WireMock stubs.
- **Eligibility is pure** — it takes a `MemberSnapshot` + `EligibilityRules` value object, so it is
  fully unit-testable independent of what core's projection exposes.

---

## 9. Run & operate

```bash
./gradlew test          # unit and Testcontainers integration tests (Postgres + Kafka + WireMock-stubbed externals)
./gradlew bootRun       # needs Postgres, Kafka, and loyalty-core
```

Requires a **JDK 25** toolchain. Flyway owns the schema (`ddl-auto: validate`). The Outbox Relay drains
every second and locks pending rows in PostgreSQL. The IT stubs core + Payment Hub + the voucher partner with one WireMock
server, so the suite runs with no sibling service.
