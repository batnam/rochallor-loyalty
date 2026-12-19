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

Three adapters are synchronous (sub-second, in one request thread); the 3rd-Party Voucher adapter is
**asynchronous** — it returns `PENDING`, the Saga parks at `FULFILLING`, and the partner webhook resumes
it later. Outcomes are published via the transactional outbox.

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

```
RESERVED ──▶ RECONCILING ──▶ COMMITTED or FAILED (protected cashback)
   ├───────▶ FULFILLING ──▶ COMMITTED   (reserve → fulfil → commit)
   │             │      └──▶ RELEASED    (TTL expiry during async wait)
   │             └─────────▶ FAILED      (adapter / partner failure → release)
   ├──▶ RELEASED                         (released before fulfilment)
   └──▶ FAILED
```

`COMMITTED`, `RELEASED`, `FAILED` are **terminal** — they reject every further transition. The
Orchestrator is the only writer; `SagaStatus.canTransitionTo` enforces legality, so an out-of-order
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
- **Sync** adapters (Cashback → Payment Hub, Bill-Payment → synthetic voucher, Sweepstakes → campaign)
  return `SUCCESS`/`FAILURE` and never implement `resume`.
- **Async** adapter (3rd-Party Voucher → partner) returns `PENDING(externalRef)` and implements
  `resume` — turning the partner's verdict into SUCCESS (commit, keying off the issued voucher code) or
  FAILURE (release).

Adding a fifth Reward Type: implement the interface, register the bean, add the enum value. No Saga code
changes.

---

## 4. Cashback submission and recovery

An eligible request captures the selected reward revision, point cost, payout in minor
units, account tag, program, member and stable UUID. With IAM enabled, verify the
customer's authority over the account and the one-use step-up proof before creating
the saga. A replay must match the original request. Never log the proof or raw account.

<p align="center">
  <img src="images/redemption-dd-seq-sync.svg" alt="Sync redemption Saga sequence (Cashback)">
</p>

```plantuml
@startuml redemption-dd-seq-sync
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
title Cashback with a recoverable bank order
participant Mobile
participant Redemption
participant Core
participant "Bank adapter" as Bank
Mobile -> Redemption : Program, reward, account, key and proof
Redemption -> Bank : Verify ownership and step-up in protected mode
Redemption -> Redemption : Save order ID, terms and inventory claim
Redemption -> Core : Reserve points for the same order
Core --> Redemption : Protected hold
Redemption -> Redemption : Persist dispatch claim
Redemption -> Bank : Submit order once
alt Unknown or pending outcome
  Redemption --> Mobile : 202 pending
  loop Until a decision or manual review
    Redemption -> Bank : Look up the original order
  end
end
alt Confirmed paid
  Redemption -> Core : Commit the matching reservation
  Core --> Redemption : Ledger entry
  Redemption -> Redemption : Complete and enqueue terminal event
else Confirmed decline
  Redemption -> Core : Release the matching reservation
  Redemption -> Redemption : Return inventory and record failure
else Unresolved
  Redemption -> Redemption : Keep the hold and expose a review case
end
@enduml
```

A dispatch claim is durable before the outbound request. A crash before dispatch can
be resolved through the hold lookup and cancellation. After dispatch use status lookup
only. A pending result, timeout or unreadable receipt keeps the hold. The worker stores
a terminal decision before retrying settlement in Core. Only a confirmed decline or a
safe pre-dispatch cancellation permits release. Manual review uses
`GET /reconciliation/cashback`. Do not resubmit a payment to clear the queue.

Partner vouchers have a different lifecycle. A late delivery after release is recorded
for operations and does not reopen a terminal saga. List cases with
`GET /reconciliation/vouchers`. Use the per-case lookup only with a provider that
supports it. V4–V7 cover order recovery, late evidence, amount units and activation receipts.

## 5. The async path — 3rd-Party Voucher

<p align="center">
  <img src="images/redemption-dd-seq-async.svg" alt="3rd-Party Voucher async resume sequence">
</p>

```plantuml
@startuml redemption-dd-seq-async
title loyalty-redemption — 3rd-Party Voucher async resume

participant mbff    as "loyalty-mobile-bff"
participant orch    as "RedemptionOrchestrator"
participant adp     as "ThirdPartyVoucherAdapter"
participant partner as "3rd-Party Voucher Provider"
participant bridge  as "loyalty-integration-bridge"
queue       resume  as "loyalty.fulfillment.resume.v1"
participant rc      as "ResumeConsumer"
participant cat     as "RewardCatalogue"
participant ledger  as "LedgerClient"
participant core    as "loyalty-core"
participant relay   as "OutboxRelay"
database    db      as "redemption RDS"

== Submit (sync; eligibility + reserve as in sync path, then parks) ==
mbff -> orch : submit(voucherRewardId)
orch -> adp : fulfil(SagaContext)
adp -> partner : POST /provision {sku, customerRef=sagaId}
partner --> adp : 202 Accepted, externalRef
adp --> orch : FulfilmentResult.PENDING(externalRef)
orch -> db : UPDATE saga = FULFILLING, external_ref = externalRef
orch --> mbff : 202 Accepted {status=FULFILLING}
note right of mbff
  App shows "voucher provisioning…"
  and polls GET /redemptions/{id}.
  Reservation stays HELD in core.
end note

== Minutes / hours later — partner completes ==
partner -> bridge : POST /webhook/voucher {externalRef, status, voucherCode}
bridge -> bridge : verify HMAC; dedupe by externalRef;\n map to canonical event
bridge -> resume : publish {externalRef, outcome, payload}

== Resume Consumer drains ==
resume -> rc : resume event
rc -> orch : resume(externalRef, PartnerOutcome)
activate orch
orch -> db : find saga by external_ref
alt unknown ref OR terminal saga
  orch --> rc : no-op (duplicate webhook is safe)
end
orch -> adp : resume(externalRef, outcome)
adp --> orch : SUCCESS(voucherCode) | FAILURE

alt outcome = SUCCESS
  orch -> ledger : commit(reservationId, voucherCode)
  ledger -> core : POST /reservations/{id}/commit
  core --> ledger : ledgerEntryId
  orch -> db : UPDATE saga = COMMITTED, external_ref = voucherCode
  orch -> relay : enqueue RedemptionCompleted
else outcome = FAILURE
  orch -> ledger : release(reservationId)
  ledger -> core : POST /reservations/{id}/release
  orch -> cat : restoreInventory(rewardId)
  orch -> db : UPDATE saga = FAILED
  orch -> relay : enqueue RedemptionFailed
end
deactivate orch

note over partner, core
  If no webhook lands within the reservation TTL,
  core's Reservation TTL Sweeper auto-releases the hold;
  the saga is then marked FAILED on the next resume attempt.
end note
@enduml
```

```
submit() → ThirdPartyVoucherAdapter.fulfil → partner /provision (202) → PENDING(externalRef)
         → saga FULFILLING, external_ref = correlation ref → 202 {status: FULFILLING}    (client polls)

(minutes later) partner webhook → bridge → loyalty.fulfillment.resume.v1 {externalRef, outcome, payload}
         → ResumeConsumer → Orchestrator.resume(externalRef, outcome)
            ├─ find saga by external_ref; terminal → no-op
            ├─ adapter.resume → SUCCESS(voucherCode) | FAILURE
            ├─ SUCCESS: core commit → COMMITTED (external_ref ← voucherCode) ; outbox RedemptionCompleted
            └─ FAILURE: core release + restore inventory → FAILED ; outbox RedemptionFailed
```

If no webhook lands within the reservation TTL, core's Reservation TTL Sweeper auto-releases; the
saga is then `RELEASED`/`FAILED` on the next attempt.

---

## 6. Authoring & the approval gate

<p align="center">
  <img src="images/redemption-dd-seq-authoring.svg" alt="Reward authoring, approval gate & audit chain sequence">
</p>

```plantuml
@startuml redemption-dd-seq-authoring
title loyalty-redemption — Reward authoring, approval gate & audit chain

participant abff  as "loyalty-admin-bff"
participant api   as "RewardController"
participant cat   as "RewardCatalogue"
participant elig  as "EligibilityEngine"
participant audit as "AuditLogWriter"
database    db    as "redemption RDS (1 txn)"

== Create (always DRAFT) ==
abff -> api : POST /programs/{id}/rewards\n{rewardTypeCode, name, pointCost, eligibility, inventoryTotal}  (X-Actor)
api -> cat : createReward(actor, ...)
activate cat
cat -> db : reward_type exists?  (else 400 UNKNOWN_REWARD_TYPE)
cat -> db : INSERT reward (status=DRAFT)
cat -> db : INSERT reward_eligibility / reward_inventory (if supplied)
cat -> audit : record(actor, CREATE, Reward, id, before=null, after)
audit -> db : prevHash = last row hash;\n rowHash = SHA-256(prev ‖ actor ‖ action ‖ ... ‖ after);\n INSERT redemption_audit_log
deactivate cat
api --> abff : 201 Created {status=DRAFT}

== Draft activation ==
participant "Core approvals" as approvals
abff -> approvals : Request activation of draft
approvals -> api : Read draft program and revision
approvals --> abff : Pending request for independent checker
abff -> approvals : Confirm with checker and bank evidence
approvals -> approvals : Validate decision and persist APPLYING
approvals -> api : GET /rewards/{rewardId} and check activation receipt
opt No receipt, expected version unchanged
  approvals -> api : PATCH /rewards/{rewardId} with approved reference, request ID and version
  api -> db : Persist ACTIVE and activation request ID
  api -> audit : Record activation
  api --> approvals : Activated revision
end
approvals --> abff : APPLIED or REVIEW

== Eligible read (read-only projection) ==
abff -> api : GET /programs/{id}/rewards/eligible?memberId=
api -> cat : listActive(programId)
loop each active reward
  api -> elig : isEligible(rules, member projection, priorRedemptions)
end
api --> abff : 200 OK [rewards the member can redeem]
@enduml
```

- `POST /programs/{id}/rewards` creates a Reward as **DRAFT**.
- **Activation.** An Admin PATCH to `ACTIVE` opens a pending approval. After independent confirmation Core supplies the public reference, `approvalRequestId` and `expectedVersion`. The owner returns `activationRequestId` on reads so Core can distinguish a lost response from a conflicting change. Archiving applies directly.
- The Admin route accepts status only. The internal update contract also describes price and inventory operations.
- `GET /programs/{id}/rewards/eligible?memberId=` runs the active catalogue through the Eligibility
  Engine for one member (read-only).
- Every admin write is recorded in `redemption_audit_log` — SHA-256 hash-chained + DB-immutable
  (insert-only trigger).

---

## 7. Data & config reference

**Tables** (`loyalty-redemption RDS`): `reward_type` (seeded), `reward`, `reward_inventory`,
`reward_eligibility`, `redemption_saga`, `redemption_idempotency`, `redemption_audit_log`, `outbox`,
`shedlock`. Flyway `V1__baseline.sql` + `V2__seed_reward_types.sql`.

**Config** (`redemption.*`): `topics.{fulfillment-resume,redemption-completed,redemption-failed}`,
`core.base-url`, `payment-hub.base-url`, `voucher-partner.base-url`, `campaign.base-url`,
`reservation-ttl-seconds`, `outbox.relay-batch-size`, `default-program-id`.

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
./gradlew test          # 41 unit + 7 Testcontainers IT (Postgres + Kafka + WireMock-stubbed externals)
./gradlew bootRun       # needs Postgres, Kafka, and loyalty-core
```

Requires a **JDK 25** toolchain. Flyway owns the schema (`ddl-auto: validate`). The Outbox Relay drains
on a 1s ShedLock-guarded tick. The IT stubs core + Payment Hub + the voucher partner with one WireMock
server, so the suite runs with no sibling service.
