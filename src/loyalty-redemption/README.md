# loyalty-redemption

The **two-phase redemption Saga** — turns a Member's "Redeem" tap into committed points + a fulfilled
reward ([C4 L3 `loyalty-redemption`](../../docs/c4/level-3-loyalty-redemption.md)).

The Mobile BFF submits a redemption with a stable key. Cashback uses a durable bank order,
a protected Core hold and status lookup after an uncertain response. A successful response
can be synchronous. Pending bank or Core settlement returns HTTP 202. The third-party
voucher path waits for a signed partner webhook through Bridge. Late delivery enters a
separate operations queue. Terminal events are published through the transactional outbox.

> **New here?** Read [`DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/DETAILED-DESIGN.md) — a self-contained design + user guide
> (the Saga state machine, the SPI, the sync/async flows, authoring + approval gate, data/config
> reference, run & operate).

## Invariants it upholds

- **Two-phase, with a separate Reservation.** The Saga state in `redemption_saga` mirrors but does not
  replace the Reservation row in `loyalty-core`. reserve → fulfil → commit / release.
- **Eligibility before reserve** — cheap rejects (tier / segment / currency / tenure / per-Member cap /
  balance) return `409` before any balance is held. The Engine is a **pure function**.
- **Compensation by `release()`, never by deleting** — a failed fulfilment releases the reservation;
  it never mutates Ledger rows (P5). Inventory is restored on the same path.
- **Saga transitions.** The orchestrator and cashback processor record adapter outcomes in `redemption_saga`. They apply
  an explicit state machine. Terminal states reject further moves, so a
  duplicate partner webhook on a COMMITTED saga is a silent no-op.
- **Adapters are an SPI, not a kitchen-sink** — adding a Reward Type is bounded: implement
  `FulfillmentAdapter`, register the bean, add one `RewardType`. The Saga does not change.
- **Inventory as a conditional UPDATE** — `reward_inventory` is decremented by a single
  `UPDATE … WHERE remaining >= 1` (no SELECT-then-UPDATE race); "0 rows affected" = exhausted.
- **Idempotent submit** — `redemption_idempotency` maps the `Idempotency-Key` to its saga, so a replay
  returns the original outcome instead of running the Saga twice.
- **Transactional outbox** — `loyalty.redemption.{completed,failed}.v1` is staged in the Saga's
  transaction and relayed to MSK separately (at-least-once; dedup downstream by `eventId`).

## Bank controls

Eligibility can require `minTenureDays`. Missing tenure fails that check. Per-member limits
include in-flight reservations so a second request cannot reuse a pending slot.

An external payout uses the original source and identifier resolved through Core. The
provider must verify the selected account. With bank IAM enabled, verify step-up against
the customer, account, program, reward ID, revision, point cost, amount and currency
before creating an order. The configured adapter receives minor units. Only Bank A's base
profile enables payout. Callback and batch adapters for B and C require the simulator overlay.
The reward owner records the activation request ID with the effective revision.

A customer confirms `rewardRevision` at submission. Omitting it selects revision 1. A changed
price returns `409 QUOTE_CHANGED` before inventory or points are held. An original key replays
the accepted order. V8 keeps earlier activation receipts across subsequent approvals. To pause,
submit `status=DRAFT` with the current `expectedVersion` and optional new `pointCost`. Obtain a
new `REWARD_CHANGE` approval before resuming.

## Recovering cashback

Deploy Core across all pods before enabling Redemption V4. Drain old writers first. Set a stable
deployment secret in `REDEMPTION_CASHBACK_ACCOUNT_KEY`. The Compose defaults are for local tests.
A keyed account tag links replays without persisting the raw account. Keep the key while replays
are supported. Pre-V4 keys still return the old saga and cannot verify a changed account.

1. Persist inventory, the request key, reward revision, point cost and payout inputs in one transaction.
   Core then reserves points under the same bank order ID. Its `RECONCILING` hold survives TTL.
2. Claim dispatch and send `POST /disbursements` once with a UUID in `orderId` and `Idempotency-Key`.
   A legacy synchronous receipt may contain only `externalRef`. Otherwise the bank returns the matching
   order ID and `PAID` with a reference, `DECLINED` without one, or `PENDING`.
3. After a lost response, Mobile receives 202. Recovery uses only `GET /disbursements/{orderId}`
   for a dispatched order. A missing or unreadable response keeps the hold. Once a terminal decision
   is durable, recovery repeats only Core settlement. A stranded pre-dispatch reservation can be
   cancelled because the claim transaction excludes any later bank call.
4. Payments Operations monitors the internal `GET /reconciliation/cashback?after=0` queue.
   Filter for `manualReview` after ten unsuccessful checks (30 seconds apart by default).
   Correlate logs by saga ID, compare the bank statement by order ID and preserve the hold while
   evidence is inconclusive. Escalate conflicting results to the bank and Core owners. There is no
   operator override for issuing money or writing ledger balances.

**Upgrade Core first.** Deploy Core V28 everywhere and drain older Core instances and pending
reserve requests before installing Redemption V12. V12 gives exhausted `RESERVED` cashback
orders with no hold ID, dispatch evidence or decision another bounded recovery cycle. It
resets their check count and leaves `RECONCILING` and terminal orders unchanged.

For an undispatched order, recovery asks Core to block any late hold for that order ID.
A matching `FENCED` receipt allows a still-unclaimed order to fail with
`CANCELLED_BEFORE_PAYOUT` and return inventory exactly once. If Core returns an existing
protected hold, recovery must win the dispatch claim before recording cancellation and
releasing it. A timeout, 404 or mismatched receipt keeps the order pending. Verify the
original redemption ID and its inventory, Core reservation and bank statement after recovery.

On rollback, stop submissions and retain the recovery-capable version until all protected holds
have settled. Old Core versions omit protected holds from available balance. Never delete the order
mapping or replay a payment POST to resolve a timeout.

## Voucher workflow

Compose sets `REDEMPTION_WORKFLOW_URL=http://rochallor-engine:8080`. Redemption V9
stores the order reference before provisioning. [Rochallor Engine](../../docs/guides/workflow-engine.md)
waits for evidence and selects a commit or release job. The Java SDK worker checks
local evidence before calling Core. Expiry can return stock during an Engine outage.
Orders opened before V9 finish on their original path. Keep the worker available
for outstanding jobs. Cashback still uses its own protected settlement process.

V10 stores the intent, inventory hold and key before contacting Core. Only an unexpired
matching HELD reservation allows provisioning. The inbox retains early callbacks until the
partner reference is known. Investigate old unmatched rows in `voucher_inbox` with the
provider if no reference came back. Keep the original request key during reconciliation.

## Sweepstakes

V11 keeps the original drawing parameters on the saga until settlement is acknowledged.
A timeout leaves the operation pending. Recovery reuses the Core reservation key and
Campaign entry key. A confirmed debit supplies the ledger entry ID. A released hold
cancels the entry. Roll out with Campaign V5 and reconcile earlier open drawings.

## Late vouchers

Voucher Operations checks `GET /reconciliation/vouchers?after=0` for the first confirmed delivery
after a reservation was released. Continue with the last redemption ID as the cursor. Compare the
partner's job history against the saga and Core release. Request partner cancellation or escalate
to the operations approver. Duplicate callbacks preserve the first observation, the returned stock
and the released points. Keep vouchers out of case logs. The original failure remains terminal.

## Slice status

| Slice | Status |
|---|---|
| Saga states include FULFILLING for vouchers and RECONCILING for cashback | Implemented |
| Eligibility Engine (pure: tier / segment / currency / tenure / per-Member cap / balance) | Implemented |
| Fulfillment SPI + Adapter Registry (dispatch by Reward Type) | Implemented |
| Reward Catalogue (pause for repricing, fresh approval, revision receipts, atomic inventory) | Implemented |
| Ledger Client (reserve / commit / release / projection → core) | Implemented |
| Redemption Orchestrator (eligibility → reserve → dispatch → commit/release; resume) | Implemented |
| Cashback, bill-payment voucher, third-party voucher, sweepstakes and tier boost | Tier boost grants qualifying points inside Core's debit transaction |
| Material goods and charity donations | Provider unavailable. The saga releases points and inventory. |
| Resume Consumer (`loyalty.fulfillment.resume.v1`) + Outbox Relay + Completed/Failed events | Implemented |
| REST API (submit/poll, reward-types, reward CRUD + eligible + PATCH gate), hash-chained audit | Implemented |

Core publishes reservation releases. Redemption uses them to fail timed-out voucher orders
and restore inventory once, including when the partner sends a late webhook. Eligibility checks
use the available balance after holds, the current tier ordinal and active membership.

External dependencies still include real bill-payment PDF storage, logistics and donation
providers, a bank-operated step-up provider and mTLS. Segment, currency and tenure restrictions
fail closed when the member projection lacks those attributes.

## Build & run

Stack: **Java 25** · **Spring Boot 4.x** · **Spring Data JPA + PostgreSQL** · **Flyway**
· **Spring Kafka** · **Gradle (Kotlin DSL)** — synced with `loyalty-core` / `loyalty-earning`.

```bash
./gradlew test     # fast unit suite (saga/eligibility/SPI/orchestrator) + Testcontainers IT (Postgres + Kafka + WireMock)
./gradlew bootRun  # needs Postgres ($DB_URL), Kafka ($KAFKA_BOOTSTRAP_SERVERS), and core ($CORE_BASE_URL)
```

> Requires a **JDK 25** toolchain. Flyway owns the schema; Hibernate runs `ddl-auto: validate`. The IT
> stubs core's Reservation API + Payment Hub + the voucher partner with WireMock, so no sibling service
> is needed to run it.
