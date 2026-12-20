# Rochallor Loyalty Platform — Event Catalogue

The [Engine integration](../guides/workflow-engine.md) leaves Kafka contracts unchanged. Bridge publishes the verified voucher result. Redemption records it before signalling `loyalty-voucher` over HTTP. The worker polls for `loyalty.voucher.commit` and `loyalty.voucher.release` jobs. These job names are private to Engine. Core's reservation release still reaches Redemption through Kafka.

> **Artifact §10.4** of [`enterprise-architect.md`](../enterprise-architect.md#104-supporting-artifacts).
> The Event Backbone in [§4.2.4](../enterprise-architect.md#424-event-backbone-async) is the *topology*; this catalogue is the **per-channel contract**: topic, message, producer, consumers, key, and schema. Machine-readable AsyncAPI 2.6.0 specs are under [`docs/asyncapi/`](https://github.com/batnam/rochallor-loyalty/tree/main/docs/asyncapi).

---

## 1. Scope

The bank maps source events to the [ingress contract](../asyncapi/INGRESS-CONTRACT.md). Bridge consumes those channels and emits canonical events. The upstream descriptions are mapping examples. They are outside the Loyalty consumer ACL. The [bank profiles](../deployments/README.md) define which identity, currency, calendar and transports to use.

| AsyncAPI spec | Application | Role |
|---|---|---|
| [`asyncapi/loyalty-core.yaml`](../asyncapi/loyalty-core.yaml) | `loyalty-core` | Publishes member + ledger events |
| [`asyncapi/loyalty-earning.yaml`](../asyncapi/loyalty-earning.yaml) | `loyalty-earning` | Publishes PointsEarned (clawback is core-driven) |
| [`asyncapi/loyalty-redemption.yaml`](../asyncapi/loyalty-redemption.yaml) | `loyalty-redemption` | Publishes redemption events |
| [`asyncapi/loyalty-campaign.yaml`](../asyncapi/loyalty-campaign.yaml) | `loyalty-campaign` | Publishes campaign/drawing events |
| [`asyncapi/loyalty-integration-bridge.yaml`](../asyncapi/loyalty-integration-bridge.yaml) | `loyalty-integration-bridge` | Publishes canonical translations + cross-cutting events |
| [Loyalty ingress](../asyncapi/loyalty-ingress.yaml) | Adapter and Bridge | Five v1 channels and one v2 envelope |
| [Upstream reference](../asyncapi/external-consumed.yaml) | Host bank | Examples for a bank-owned mapper |

In the AsyncAPI 2.x files, `subscribe` describes an application emitting a message and `publish` describes an application receiving one. For example, Core emits `CapReleased` and Earning receives it. See the [channel inventory](#3-channel-inventory) for routing.

---

## 2. Conventions

> Naming, envelope, partition key, and idempotency are normative; serialization & schema-evolution follow the JSON-Schema-on-MSK convention. `.v<n>` is the compatibility boundary (breaking → new topic); the envelope `schemaVersion` is the self-describing in-payload revision.

| Concern | Decision |
|---|---|
| **Topic naming** | Use the configured topic and version suffix. Core multiplexes several event types on each of `loyalty.ledger.v1` and `loyalty.member.v1`. |
| **Envelope** | V1 carries numeric CIF. V2 carries a source and an exact external ID. Keep the original `occurredAt`, stable event ID and original payment reference across delivery attempts. |
| **Partition key** | Preserve customer ordering through Bridge. After resolution use the key defined for each event. A reversal can precede its earn even with ordered delivery within each topic. |
| **Idempotency** | Compare source facts, freeze targets and deliver once per eligible program. A scoped grant uses `eventId:programId.memberId.ruleId`. Old `eventId:ruleId` references remain readable. |
| **Tracing** | Propagate ingress headers where available. Outbox publications can omit `traceparent` and `source`. Correlate by business reference, program and member. |
| **Delivery** | Business services stage outbox records with their local writes. Bridge has no business database. Consumers must tolerate redelivery after a broker acknowledgment is lost. |
| **Schema format** | JSON and versioned schemas. Check the SDK baseline and the service’s producer configuration before enabling a topic. |
| **Bad input** | Bridge sends rejected Kafka input to the original topic plus `.dlq`. Check `dlq-reason`. A failed v2 Core lookup can also produce `IDENTITY_UNRESOLVED`. |

### Sensitivity

Customer identifiers, ledger activity, bank references and reward details are sensitive. Use synthetic data for contract testing and restrict replay access.

---

## 3. Channel inventory

### 3.1 Loyalty-owned (published)

These are the default service topics. An external consumer needs a separate deployment. The repository includes no notification service.

| Topic | Message | Producer | Consumers | Key |
|---|---|---|---|---|
| `loyalty.earn.translated.v1` | EarnEvent | integration-bridge | Earning and Bridge velocity detection | Customer key |
| `loyalty.earning.points_earned.v1` | PointsEarned | loyalty-earning | External | memberId |
| `loyalty.ledger.v1` | LedgerEvent | loyalty-core | Redemption handles `ReservationReleased` | memberId |
| `loyalty.member.v1` | MemberEvent | loyalty-core | External | memberId |
| `loyalty.ledger.cap_released.v1` | CapReleased | loyalty-core | loyalty-earning | memberId |
| `loyalty.ledger.points_clawed_back.v1` | PointsClawedBack | loyalty-core | External | memberId |
| `loyalty.payment.reversed.v1` | ReversalEvent | integration-bridge | loyalty-core (Reversal Consumer) | customerId |
| `loyalty.member.lifecycle.v1` | MemberLifecycle | integration-bridge | loyalty-core | customerId |
| `loyalty.redemption.completed.v1` | RedemptionCompleted | loyalty-redemption | External | memberId |
| `loyalty.redemption.failed.v1` | RedemptionFailed | loyalty-redemption | External | memberId |
| `loyalty.campaign.drawing_completed.v1` | DrawingCompleted | loyalty-campaign | External | drawingId |
| `loyalty.campaign.winner_selected.v1` | WinnerSelected | loyalty-campaign | External | memberId |
| `loyalty.campaign.drawing_void.v1` | DrawingVoid | loyalty-campaign | External | drawingId |
| `loyalty.fraud.alert.v1` | FraudAlert | integration-bridge | Core persists a per-member projection for Admin | Customer key |
| `loyalty.fulfillment.resume.v1` | FulfillmentResume | integration-bridge | loyalty-redemption (Resume Consumer) | jobHandle |

Core's ledger stream describes individual movements. The Earning summary covers the final receipt for a target. Count the posted entries once. On `ReservationReleased` the `entryId` identifies a reservation, so it can overlap a ledger ID. On the member stream an event type can recur for the same member. A global deduplication rule based on `eventId` alone can discard valid changes.

**Planned notification channels**

Core's [AsyncAPI](../asyncapi/loyalty-core.yaml) marks these proposed contracts with `x-implementation: planned`. Verify a publisher and notification delivery before subscribing.

| Topic | Message | Proposed producer | Intended consumer | Key |
|---|---|---|---|---|
| `loyalty.member.opted_in.v1` | MemberOptedIn | loyalty-core | notification-service | memberId |
| `loyalty.member.tier_changed.v1` | TierChanged | loyalty-core | notification-service | memberId |
| `loyalty.member.tier_at_risk.v1` | TierAtRisk | loyalty-core | notification-service | memberId |
| `loyalty.ledger.points_expiring_soon.v1` | PointsExpiringSoon | loyalty-core | notification-service | memberId |
| `loyalty.ledger.manual_adjustment_applied.v1` | ManualAdjustmentApplied | loyalty-core | notification-service (configurable) | memberId |

### 3.2 Inbound to the Bridge — the Loyalty-authored ingress contract

A bank adapter publishes the Loyalty contract. The [SDK and reference implementation](https://github.com/batnam/rochallor-loyalty/tree/main/sdk) illustrate the mapping.

| Ingress channel (Bridge consumes) | Produced by | Bridge re-emits | Key |
|---|---|---|---|
| `loyalty.ingress.v2` | bank adapter | Canonical result for the selected v2 channel | External key within its source |
| `loyalty.ingress.term_deposit.v1` | bank adapter | `loyalty.earn.translated.v1` (source `TERM_DEPOSIT_OPENED`) | customerId |
| `loyalty.ingress.card_spend.v1` | bank adapter | `loyalty.earn.translated.v1` (source `CARD_SPEND`) | customerId |
| `loyalty.ingress.payment.v1` | bank-side adapter | `loyalty.earn.translated.v1` (source from canonical `paymentType`) | customerId |
| `loyalty.ingress.reversal.v1` | bank-side adapter | `loyalty.payment.reversed.v1` | customerId |
| `loyalty.ingress.customer_lifecycle.v1` | bank-side adapter | `loyalty.member.lifecycle.v1` | customerId |

`loyalty.ingress.payment.v1` carries a canonical `paymentType` (`BILL_PAYMENT` / `FUND_TRANSFER` / `P2P_TRANSFER` / `QR_PAYMENT` / `TOPUP` / `OTHER`). The Bridge routes it to an Earn Source via a Loyalty-owned, **bank-uniform** `paymentType → earn_source` map (Bridge service config, not a per-bank file) and preserves `paymentType` on the payload so DSL rules under `FUND_TRANSFER` can discriminate `P2P_TRANSFER` (typically excluded) from `QR_PAYMENT`. Contract + producer obligations: [`INGRESS-CONTRACT.md`](../asyncapi/INGRESS-CONTRACT.md).

Use integer `amountMinor` for v2 money. VND has scale 0, USD and THB have scale 2. The SDK’s card capability covers a subset of the full ingress vocabulary.

---

## 4. Event lineage (the five critical flows)

1. **Earn.** Earning selects memberships at the purchase time in bank profiles. For each target it submits a final grant set, optionally preceded by additive partial receipts, using `POST /ledger/earn-events`. Only posted grants lead to `loyalty.earning.points_earned.v1`, with one stable ID per program and `sourceEventId` linking the original. An empty target set produces a receipt and no award.
2. **Redeem.** A confirmed payment commits the protected hold. A lost response causes lookup by original order. A pending result has no terminal event. The signed voucher callback supplies `jobHandle` and `status`. Bridge publishes `externalRef` and `outcome` on `loyalty.fulfillment.resume.v1`. Redemption reconciles a hold release separately and flags late delivery for review.
3. **Refund.** Bridge translates the original payment reference to `loyalty.payment.reversed.v1`. Core applies each incremental reversal to posted grants and carries cumulative refunds into any later supplements. If the original grant opted in, Core emits a cap release for the amount actually recovered. Earning deduplicates by release ID and original grant. A pre-enrollment purchase with no targets resolves as `NO_POINTS`.
4. **Drawing.** Redemption records an entry with Campaign. Campaign emits the draw result and one event per winner, or `DrawingVoid` for an empty draw. Selection ends without creating prize orders.
5. **Approval.** Core posts a confirmed adjustment locally. Activation of a reward or rule checks the owning service’s receipt and expected draft version.

---

## 5. Topic ACLs

Grant the bank producer only the selected ingress channels. Keep internal and dead-letter topics separate. Grant each service the consumer groups and producer topics it needs. The local broker and synthetic bank transport do not certify production ACLs.

---

## 6. Open items & reconciliation notes

- Rehearse schema upgrades and legacy replay before switching a bank’s adapter.
- Verify bank topic permissions, retention, dead-letter ownership and notification delivery in the target environment.
- An external delivery acknowledgment does not prove points were posted. Reconcile the source ID, each target receipt and posted ledger entries.

---

## 7. Validation

Check local references in all seven AsyncAPI files, the schema fixtures and the [contract tests](https://github.com/batnam/rochallor-loyalty/tree/main/sdk/contract-test-kit). The [test strategy](test-strategy.md) distinguishes executed journeys from proposed rollout checks.
