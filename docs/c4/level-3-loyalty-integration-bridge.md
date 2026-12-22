# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-integration-bridge`

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference design and lab implementation |
| Last updated | 2026-12-20 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.3 |
| Preceding view | [`level-2-containers.md`](level-2-containers.md) |
| Sibling views | [`level-3-loyalty-core.md`](level-3-loyalty-core.md), [`level-3-loyalty-earning.md`](level-3-loyalty-earning.md), [`level-3-loyalty-redemption.md`](level-3-loyalty-redemption.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

> **Ingress boundary.** Each bank maps native activity to the [versioned Loyalty contract](../asyncapi/INGRESS-CONTRACT.md). Bridge validates those inputs and emits canonical events.

## 1. Purpose & Scope

> **Implemented lab behavior.** The bank adapter publishes a supported version of the ingress contract. Preserve source, transaction time, currency, customer identity and original event IDs through translation. Bridge does no enrollment lookup. Earning resolves targets through Core. Refunds reference the original transaction and Core reconciles them against recorded grants. The simulator exercises Kafka, HTTP, SOAP and SFTP at the adapter boundary. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 3 — Component** view for the `loyalty-integration-bridge` service. Its single job is to answer:

> **How does the Bridge validate the Loyalty-authored inbound contract, stamp the canonical `source`, and run the cross-cutting consumers (velocity anomaly, voucher webhook) that don't belong to any one bounded context?**

The [Bridge container](level-2-containers.md#31-static-topology) validates the bank adapter's input and publishes canonical events. Bank-specific mappings live in the adapter. Bridge maps canonical `paymentType` values to earn sources, resolves v2 identity through Core and keeps an in-memory velocity window.

**In scope:**

- The per-`loyalty.ingress.*`-channel consumers and their validate → stamp → produce logic.
- The **JSON Schemas** loaded at startup (`src/main/resources/schema/loyalty.ingress.*.json`) the ingress is validated against, plus the bank-uniform `paymentType → earn_source` map — see [`loyalty-ingress.yaml`](../asyncapi/loyalty-ingress.yaml) for the contract.
- The Velocity Anomaly Consumer that watches the translated EarnEvent stream.
- The Reversal Ingress consumer (→ `loyalty.payment.reversed.v1`; the clawback itself is core-driven).
- The HTTPS webhook endpoint that 3rd-Party Voucher partners post to, and its translation to `loyalty.fulfillment.resume.v1`.

**Out of scope (deliberately):**

- The **bank-side adapter** and the bank's native schemas (Payment Hub, Core Banking, Customer Service) — those live in the deployment's adapter repo; the Bridge owns the contract, not bank-native translation.
- How `loyalty-earning` evaluates the translated events — see [`level-3-loyalty-earning.md`](level-3-loyalty-earning.md).
- Fraud operations use Admin to query the per-program alert projection in Core.

---

## 2. Reading the Diagrams

The Bridge has two execution modes: **Kafka consume-validate-stamp-produce** (the vast majority of work) and **HTTPS webhook ingress** (3rd-party voucher). Both feed back into MSK on `loyalty.*` topics. We use **two sub-views** — the Bridge is simple enough not to need a third:

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All ingress consumers + the validate/stamp path + the velocity anomaly path + the webhook endpoint | *What lives inside the Bridge and which `loyalty.ingress.*` channel feeds what?* |
| **§3.2 The Consume → Validate → Stamp → Produce Loop** | Generic shape of one ingress consumer | *How does a `loyalty.ingress.card_spend.v1` event become a `loyalty.earn.translated.v1` event?* |

**Common legend** is identical to [`level-3-loyalty-core.md` §2](level-3-loyalty-core.md#2-reading-the-diagrams). One new convention:

- The **Canonical Source Stamper** is a pure function `(ingressEvent) → canonicalEvent` that sets the canonical `earn_source_code` (constant per channel, or via a bank-uniform `paymentType → earn_source` map). No I/O; independently unit-testable.

---

## 3. The Diagrams

The static view shows the reference topology. See the [service guide](../services/loyalty-integration-bridge.md) and the component inventory in §4 for the current implementation.


### 3.1 Static Topology

```mermaid
flowchart TB
    n_adapter["Bank adapter"]
    n_voucher["Voucher provider"]
    n_inbound["Kafka ingress"]
    n_core["loyalty-core"]
    n_outbound["Kafka · canonical events"]
    n_quarantine["Kafka · input DLQs"]
    subgraph section1["loyalty-integration-bridge"]
        n_v1["Five v1 consumers<br/>Card, payment, deposit,<br/>reversal and lifecycle"]
        n_v2["ExternalCustomerConsumer<br/>v2 envelope"]
        n_normal["ExternalEventTranslator<br/>Money and channel validation"]
        n_cfg["V1 JSON schemas"]
        n_val["Channel validators"]
        n_stamp["Canonical translators<br/>and source mapping"]
        n_velocity["Velocity consumer<br/>In-memory window"]
        n_wh["Webhook endpoint<br/>Signature and timestamp"]
        n_prod["Kafka producer"]
        n_dlq["DLQ routing"]
    end
    n_adapter --> n_inbound
    n_inbound -->|"numeric customer"| n_v1
    n_inbound -->|"external identity"| n_v2
    n_v2 -->|"identity lookup"| n_core
    n_v2 --> n_normal
    n_normal --> n_val
    n_v1 --> n_val
    n_cfg -.-> n_val
    n_val --> n_stamp
    n_stamp --> n_prod
    n_v2 -->|"rejected envelope<br/>or lookup"| n_dlq
    n_val -->|"invalid input"| n_dlq
    n_normal --> n_dlq
    n_dlq -->|"original record and reason"| n_quarantine
    n_voucher -->|"signed callback"| n_wh
    n_wh -->|"resume"| n_prod
    n_outbound -->|"translated earn"| n_velocity
    n_velocity -->|"fraud alert"| n_prod
    n_prod --> n_outbound
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_adapter,n_voucher,n_inbound,n_core,n_outbound,n_quarantine external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_v1,n_v2,n_normal,n_val,n_velocity,n_wh,n_prod,n_dlq service
```

V1 uses the numeric customer ID on the incoming event. V2 validates the envelope before calling Core. A failed lookup can place the message on the v2 DLQ. Confirm identity mapping and Core availability before replay.

A reversal carries `originalEventId` and `reversalEventId`. Core uses the grant receipts for the original activity to recover the correct amounts in each program.

### 3.2 The Consume → Validate → Stamp → Produce Loop

The standard shape of every ingress consumer. The Canonical Source Stamper is the only domain-aware component; everything around it is plumbing. Read the diagram for one consumer (card spend); the same shape applies to every other.

```mermaid
sequenceDiagram
    participant msk_in as loyalty.ingress.card_spend.v1
    participant consumer as Card-Spend Ingress<br/>Consumer
    participant val as Ingress Schema Validator
    participant stamp as Canonical Source Stamper
    participant prod as Kafka Producer<br/>(idempotent)
    participant msk_out as loyalty.earn.translated.v1
    participant dlq as loyalty.ingress.card_spend.v1.dlq
    msk_in->>consumer: CardSpend (ingress)<br/>{eventId, customerId,<br/>amount, currency, mcc,<br/>occurredAt}
    Note over msk_in,consumer: Validation (JSON Schema)
    consumer->>val: validate(json)
    alt schema-invalid
        val-->>consumer: errors
        consumer->>dlq: publish (with dlq-reason)
        Note right of dlq: Schema breakage surfaces loudly and locally —<br/>it does NOT poison the canonical stream.
    else valid
        val-->>consumer: ok
        Note over msk_in,consumer: Stamp canonical source (pure)
        consumer->>stamp: stamp(CardSpend)
        stamp->>stamp: source = CARD_SPEND<br/>(constant — card_spend has no discriminator,<br/>payment channel maps paymentType → earn_source)<br/>customerId passthrough (no member/program resolve)<br/>payload = {amount, currency, mcc, merchantId}
        stamp-->>consumer: EarnEvent (customer-scoped)
        Note over msk_in,consumer: Produce (idempotent)
        consumer->>prod: send(<br/>key=customerId,<br/>value=EarnEvent,<br/>headers={traceparent, source})
        prod->>msk_out: produce<br/>(idempotent producer,<br/>dedup downstream by eventId)
    end
    Note over msk_in,msk_out: Commit offset
    consumer->>msk_in: commit offset
```

**Why these design choices:**

- **Stamper is pure** — `(ingressEvent) → canonicalEvent` with no I/O. For `card_spend` the source is the constant `CARD_SPEND`; for the `payment` channel it is an O(1) lookup in a startup-loaded, **bank-uniform** `paymentType → earn_source` map (Loyalty-owned, not per-bank). Independently unit-testable; a regression is a code-or-config-only fix; preserves the no-RDS / horizontally-scalable Bridge property.
- **Validate first, DLQ on failure** — the Bridge validates the Loyalty-authored ingress contract. A bank-adapter breaking change (non-conforming event) surfaces here, loudly, in the per-channel DLQ — not silently corrupt downstream.
- **Invalid payment types** go to the DLQ. The valid `OTHER` value uses the `PAYMENT_COMPLETED` fallback label, which has no seeded earning rule source.
- **Kafka delivery.** Broker retries use producer idempotence. A crash after publishing and before committing the input offset can still cause redelivery. Consumers reconcile source facts and business keys.
- **No outbox table.** Bridge has no local business write to pair with publication.
- **Tracing.** Supply the originating trace context on ingress. Correlate downstream work by the source event ID and the affected program even when headers are absent.

---

## 4. Component Inventory

Five v1 consumers handle numeric customer identifiers. V2 resolves the external pair through Core and reuses the channel translations after validating money and channel fields.

| # | Component | Role | Writes | Reads | Triggered by |
|---|---|---|---|---|---|
| 1 | **Card-Spend Ingress Consumer** | Ingress consumer (validate → stamp → produce) | (Kafka offsets) | — | MSK `loyalty.ingress.card_spend.v1` |
| 2 | **Payment Ingress Consumer** | Ingress consumer; stamps `earn_source` via the `paymentType` map | (Kafka offsets) | — | MSK `loyalty.ingress.payment.v1` |
| 3 | **Reversal Ingress Consumer** | Ingress consumer → `loyalty.payment.reversed.v1`; clawback executed by `loyalty-core` | (Kafka offsets) | — | MSK `loyalty.ingress.reversal.v1` |
| 4 | **Customer-Lifecycle Ingress Consumer** | Ingress consumer → `loyalty.member.lifecycle.v1` | (Kafka offsets) | — | MSK `loyalty.ingress.customer_lifecycle.v1` |
| 5 | **Velocity Anomaly Consumer** | Cross-cutting fraud detector (per `customerId`) | (Kafka offsets, in-mem state) | — | MSK `loyalty.earn.translated.v1` (tail) |
| 6 | **Voucher Webhook Endpoint** | HTTPS ingress for 3rd-party voucher partners | — | — | HTTPS POST from partner (HMAC-signed) |
| 7 | **Ingress Schema Validator** | Validates each ingress event against its bundled JSON Schema; invalid → per-channel DLQ | — | `loyalty.ingress.*.json` (classpath, startup-loaded) | Every ingress consumer |
| 8 | **Canonical Source Stamper** | Pure function: sets canonical `earn_source_code` (constant per channel, or via the bank-uniform `paymentType → earn_source` map) | — | — | Every ingress consumer |
| 9 | **Sliding-Window Counter Store** | In-memory store of per-`customerId` earn rates over a 30-day window | (in-mem only; rebuildable from topic) | — | Velocity Anomaly Consumer |
| 10 | **Kafka Producer (idempotent)** | Shared idempotent producer | — | — | All consumers / webhook endpoint |
| 11 | **JSON Schemas** | Channel constraints loaded at startup | — | Five v1 schemas | Startup |
| 12 | **TermDepositConsumer** | Map opened deposit to `TERM_DEPOSIT_OPENED` | Kafka offset | — | `loyalty.ingress.term_deposit.v1` |
| 13 | **ExternalCustomerConsumer** | Check envelope, look up identity and publish result or DLQ | Kafka offset | Core customer key | `loyalty.ingress.v2` |
| 14 | **ExternalEventTranslator** | Normalize minor units and validate the nested event | — | Currency allowlist | ExternalCustomerConsumer |

**Notes:**

- **One ingress consumer per `loyalty.ingress.*` channel, all the same shape** (validate → stamp → produce). The shape is uniform; what differs is the canonical `source` each stamps. `card_spend` stamps the constant `CARD_SPEND`; `payment` resolves `source` from the canonical `paymentType` via the Loyalty-owned, bank-uniform map. Adding a payment subtype is a map row + a contract enum value — no new consumer.
- **Portability comes from the contract, not from a per-bank mapping file.** Every Host Bank produces the same `loyalty.ingress.*` events; per-bank variation lives in the **bank-side adapter** (outside this repo), which maps the bank's native vocabulary onto the contract. The Bridge holds no per-bank YAML.
- **Velocity monitoring** consumes the translated earn topic in a separate consumer group. Core stores the alerts for each affected member. Admin reads the scoped projection.
- **Clawback.** Bridge carries the original source event ID and refund ID. Core matches receipts and compensates each posted grant, including later supplements.

---

## 5. Storage

`loyalty-integration-bridge` deliberately has **no RDS**. The Bridge's state is:

- **Kafka consumer offsets** — owned by MSK, one consumer group per consumer.
- **Velocity counters** use an in-memory window of 30 days by default. Retain at least that window on the translated earn topic. The velocity consumer replays committed records to restore counts without emitting past alerts or moving committed offsets backwards. Check retention warnings for gaps.
- **Immutable startup-loaded config** — the `loyalty.ingress.*` JSON Schemas (`src/main/resources/schema/`) and the bank-uniform `paymentType → earn_source` map, read once at Spring Boot startup, then frozen. Not runtime state in the mutable sense; changing them requires a Pod restart — the deliberate trade-off for not running a config-watcher.
- **DLQ topics** for messages that fail schema validation, one per ingress channel. Operationally owned, not domain state.

"One service, one DB" doesn't apply when there is no DB.

---

## 6. External Edges Re-exposed from L2

All inbound `loyalty.ingress.*` channels are the **Loyalty-authored contract** ([`loyalty-ingress.yaml`](../asyncapi/loyalty-ingress.yaml)), produced by each Host Bank's own adapter.

| Direction | Counterparty / Topic | Mechanism | Triggers which component |
|---|---|---|---|
| Async inbound | `loyalty.ingress.v2` | Kafka consumer | ExternalCustomerConsumer |
| Sync outbound | Core | `POST /v2/customer-identities/lookup` | ExternalCustomerConsumer |
| Async inbound | `loyalty.ingress.term_deposit.v1` | Kafka consumer | TermDepositConsumer |
| Async inbound | MSK `loyalty.ingress.card_spend.v1` | Kafka consumer | Card-Spend Ingress Consumer |
| Async inbound | MSK `loyalty.ingress.payment.v1` | Kafka consumer | Payment Ingress Consumer |
| Async inbound | MSK `loyalty.ingress.reversal.v1` | Kafka consumer | Reversal Ingress Consumer |
| Async inbound | MSK `loyalty.ingress.customer_lifecycle.v1` | Kafka consumer | Customer-Lifecycle Ingress Consumer |
| Async inbound | MSK `loyalty.earn.translated.v1` (own output, re-consumed) | Kafka consumer | Velocity Anomaly Consumer |
| HTTPS inbound | 3rd-Party Voucher Provider webhook (T-11) | HTTPS POST, HMAC-signed | Voucher Webhook Endpoint |
| Async outbound | MSK `loyalty.earn.translated.v1` | Kafka producer | Card spend, payment and term deposit via v1 or v2 |
| Async outbound | MSK `loyalty.member.lifecycle.v1` | Kafka producer | Customer-Lifecycle Ingress Consumer |
| Async outbound | MSK `loyalty.fraud.alert.v1` | Kafka producer | Velocity Anomaly Consumer |
| Async outbound | MSK `loyalty.payment.reversed.v1` | Kafka producer | Reversal Ingress Consumer |
| Async outbound | MSK `loyalty.fulfillment.resume.v1` | Kafka producer | Voucher Webhook Endpoint |

---

## 7. Invariants & Cross-References

- **Adapter boundary.** The bank owns the native mapping. This repository provides reference examples and SDK fixtures.
- **The canonical vocabulary is Loyalty-owned and bank-uniform.** The only producer-vs-canonical mapping the Bridge holds is the `paymentType → earn_source` map (Loyalty-owned config, identical across banks). Bank-native enum values appear only in the adapter. Porting to a different bank changes the adapter, not Loyalty.
- **Partition movement.** The new owner rebuilds the assigned partition from retained events. Keep customer keys on a stable partition.
- **Per-ingress-channel DLQ topics** — a non-conforming ingress event surfaces loudly, locally, and doesn't poison the canonical event stream.
- **Replay.** Preserve the same source event ID through retries. The consumer decides whether delivery is a duplicate or a conflict.
- **The Bridge never writes to the Ledger and owns no clawback logic** — it publishes `loyalty.payment.reversed.v1` and lets `loyalty-core` write the compensating entries against its own `point_ledger`. Preserves the single-writer invariant on `point_ledger`.
- **Velocity detection.** A cold window can delay an alert. It does not block the award path.

Next L3 view: [`level-3-loyalty-mobile-bff.md`](level-3-loyalty-mobile-bff.md) — the customer edge: identity resolution + aggregation. See [`docs/enterprise-architect.md` §10.3](../enterprise-architect.md#103-c4-level-3-component-diagrams-delivered) for the full index.

---

*End of document.*
