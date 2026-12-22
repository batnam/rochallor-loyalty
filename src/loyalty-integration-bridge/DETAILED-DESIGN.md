# `loyalty-integration-bridge` — Detailed Design & User Guide

| Field | Value |
|---|---|
| Audience | New engineers / integrators. **Read this and you should not need to read the code** to understand every concept, the context, and the technical detail. |
| Scope | The `loyalty-integration-bridge` service only. |
| Status | Five v1 channels and the shared v2 envelope |
| Companion docs | [`README.md`](../../docs/services/loyalty-integration-bridge.md) (TL;DR) · [C4 L3 component view](../../docs/c4/level-3-loyalty-integration-bridge.md) · [Ingress contract](../../docs/asyncapi/INGRESS-CONTRACT.md) · [Glossary `CONTEXT.md`](../../docs/domain-context.md) |
| Diagrams | The Mermaid blocks render directly in Markdown and on the documentation site. |

---

## 0. How to read this document

If you are brand new, read top to bottom: §1–§3 give you the *mental model* and vocabulary, §4 the *runtime shape*, §5 walks every *flow* with a sequence diagram, §6–§8 are the *reference* (data, code map, config), and §9–§12 are the *operator/developer guide* (security, build, run, operate). The FAQ in §13 answers the questions people actually ask on day one.

You do **not** need Kafka or Spring expertise to follow §1–§5; the terms are defined as they appear.

---

## 1. What this service is, in one paragraph

Bridge accepts the Loyalty ingress contract and signed voucher callbacks. It validates
channel fields, translates activity to customer-scoped Kafka events and monitors
earn velocity in memory. It has no application database. Core resolves external
identities and projects alerts for the Admin BFF.

---

## External identity contract

The v1 examples below use a numeric customer key. A profile can also accept the
`loyalty.ingress.v2` envelope for card spend, payments, reversals, term deposits and
customer lifecycle. The adapter sends a text external ID and source. Resolve them in
Core, normalize validated minor units, retain the transaction instant and publish the
same internal event family. Invalid envelopes go to the v2 DLQ. Avoid logging identifiers
or raw payloads. A lookup failure does not imply a customer joined a program.

`ExternalCustomerConsumer` calls Core's `POST /v2/customer-identities/lookup`
before handing the nested event to `ExternalEventTranslator`. V2 uses a positive
integer `amountMinor` and an allowed currency on every monetary channel. Lifecycle
events carry neither. Reject caller-supplied internal customer IDs. On
`loyalty.ingress.v2.dlq` inspect `dlq-reason` for `INVALID_JSON`,
`INVALID_ENVELOPE`, `IDENTITY_UNRESOLVED` or `INVALID_BUSINESS_FIELDS`.
After resolving the cause, replay using the original identifiers.

Durable adapter checkpoints and bank statements are separate from Bridge. See the
[ingress obligations](../../docs/asyncapi/INGRESS-CONTRACT.md) and [lab setup](../../docs/deployments/README.md).

## 2. Why it exists — the context

### 2.1 The problem it solves

The Loyalty platform must run on top of *different* Host Banks (the v1 reference deployment is HBP, on Temenos T24 + a Payment Hub). Each bank speaks its own native event language: different topic names, different field names, different transaction-type codes. If every Loyalty service had to understand every bank's dialect, the platform could never be a reusable product.

### 2.2 The decision that shaped it

Rather than have Loyalty *translate each bank's native events* (the old "anti-corruption translator" idea), the platform **publishes its own inbound contract** — the `loyalty.ingress.*` events — and **requires each bank to produce to it**. This inverts the integration seam:

> **The bank conforms to Loyalty, not the other way around.**

This is what lets Loyalty be an independent, multi-bank platform. The native-to-contract mapping (e.g. "HBP's `transactionType=TFR` means `paymentType=FUND_TRANSFER`") is done by a **bank-side adapter** that the bank's integration team builds and runs **outside this repo**. The Bridge never sees a native bank schema.

### 2.3 The two layers

There are two layers of message, and keeping them straight is essential:

```mermaid
flowchart TD
    A["Bank adapter"] --> I["Layer 1 · loyalty.ingress.*"]
    I --> B["Bridge · validate and translate"]
    B --> E["loyalty.earn.translated.v1"]
    B --> R["loyalty.payment.reversed.v1"]
    B --> L["loyalty.member.lifecycle.v1"]
    E --> Earn["Earning"]
    R --> Core["Core"]
    L --> Core
```

- **Layer 1 — Ingress events** (`loyalty.ingress.*`): the contract the bank's adapter produces. Customer-scoped, PII-free, canonical vocabulary. Owned by Loyalty, defined in [`loyalty-ingress.yaml`](../../docs/asyncapi/loyalty-ingress.yaml).
- **Layer 2 — Canonical events** (`loyalty.*`): the internal events the Bridge emits after validating Layer 1. Consumed by `loyalty-earning`, `loyalty-core`, etc.

The Bridge is the **only** thing that sits between these two layers.

### 2.4 Where it sits

```mermaid
flowchart TB
    n_adapter["Host Bank — bank-side Adapter<br/>(outside this repo, maps native →<br/>contract)"]
    n_voucher["3rd-Party Voucher Partner"]
    n_ingress["loyalty.ingress.* (4 channels)<br/>card_spend / payment /<br/>reversal / customer_lifecycle"]
    n_bridge["loyalty-integration-bridge<br/>(ingress gateway, no business<br/>database)"]
    n_dlq["loyalty.ingress.*.dlq"]
    n_earn["loyalty.earn.translated.v1"]
    n_rev["loyalty.payment.reversed.v1"]
    n_life["loyalty.member.lifecycle.v1"]
    n_fraud["loyalty.fraud.alert.v1"]
    n_ful["loyalty.fulfillment.resume.v1"]
    n_earning["loyalty-earning"]
    n_core["loyalty-core"]
    n_redemption["loyalty-redemption"]
    n_bff["loyalty-admin-bff"]
    n_adapter -->|"produce (conforms to contract)"| n_ingress
    n_ingress -->|"consume + validate"| n_bridge
    n_voucher -->|"HTTPS POST (HMAC-signed)"| n_bridge
    n_bridge -->|"schema-invalid / unparseable"| n_dlq
    n_bridge --> n_earn
    n_bridge --> n_rev
    n_bridge --> n_life
    n_bridge --> n_fraud
    n_bridge --> n_ful
    n_earn -->|"resolve customerId → Member(s),<br/>evaluate rules"| n_earning
    n_earn -->|"Velocity Anomaly tails own<br/>output"| n_bridge
    n_rev -->|"reverse ledger by source_ref"| n_core
    n_life --> n_core
    n_fraud -->|"persist member alerts"| n_core
    n_bff -->|"GET /fraud/alerts"| n_core
    n_bridge -->|"v2 identity lookup"| n_core
    n_ful -->|"provider outcome by jobHandle"| n_redemption
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_adapter,n_voucher external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_bridge service
```

---

## 3. Vocabulary you need first

| Term | Meaning in this service |
|---|---|
| **Ingress event** | A Layer-1 message the bank's adapter produces on a `loyalty.ingress.*` topic. The Bridge's *input*. |
| **Canonical event** | A Layer-2 `loyalty.*` message the Bridge *outputs*. The platform's internal language. |
| **`customerId`** | The bank's customer identifier (CIF). **Every ingress event is "customer-scoped" — it carries `customerId` and nothing about Loyalty Members or Programs.** |
| **Customer-scoped** | An event that identifies *who* (`customerId`) but not *which Loyalty Member / Program*. The Bridge deliberately does **no** member/program resolution — that is `loyalty-earning`'s job. |
| **`source` / `earn_source_code`** | A canonical code telling `loyalty-earning` what *kind* of activity earned points — e.g. `CARD_SPEND`, `FUND_TRANSFER`, `BILL_PAYMENT`. "Stamping the source" is the one domain-aware thing the Bridge does. |
| **`eventId`** | A globally-unique, bank-stable idempotency key. Carried through unchanged so downstream consumers can dedupe. |
| **Stamp** | To set the canonical `source` on an event. A pure function — no I/O. |
| **DLQ** | Dead-Letter Queue. A per-channel topic where messages that fail validation are parked so they don't poison the canonical stream. |
| **Tolerant reader** | A consumer that ignores unknown fields (JSON Schema `additionalProperties: true`), so adding fields to the contract is backward-compatible. |
| **Idempotent producer** | A Kafka producer configured so a retried publish does not create a broker-side duplicate. Combined with downstream `eventId` dedupe, this gives "effectively exactly-once". |

> If a term here conflicts with your mental model, the authoritative glossary is the repo-root [`CONTEXT.md`](../../docs/domain-context.md).

---

## 4. The runtime shape

### 4.1 The one loop, repeated

The five v1 consumers follow the same pattern. V2 adds identity lookup and normalization before the channel checks.

```mermaid
flowchart TD
    A["Consume Kafka record"] --> B{"Valid for the channel?"}
    B -->|No| C["Per-channel dead letter topic"]
    B -->|Yes| D["Translate to canonical form and stamp the source"]
    D --> E["Publish with a stable key and wait for acknowledgement"]
```

### 4.2 Statelessness — the defining property

The Bridge has **no RDS / no database**. Its only "state" is:

1. **Kafka consumer offsets** — owned by the broker (MSK), not by the service.
2. **Velocity counters** are local to the process. After restart or rebalance each assigned partition rebuilds its counts from retained translated earns.
3. **Startup-loaded immutable config** — the JSON Schemas and the `paymentType → earn_source` map, read once at boot and frozen.

Because there is no mutable shared state, you can run as many Bridge Pods as you like and scale horizontally without coordination.

### 4.3 What runs inside

| Area | Components |
|---|---|
| **Ingress consumers** (one per channel) | `CardSpendConsumer`, `PaymentConsumer`, `ReversalConsumer`, `LifecycleConsumer`, `TermDepositConsumer`, `ExternalCustomerConsumer` |
| **Validation** | `IngressSchemaValidator` (five bundled schemas) and v2 envelope checks |
| **Translators** | `CardSpendTranslator`, `PaymentTranslator`, `ReversalTranslator`, `LifecycleTranslator`, `TermDepositTranslator`, `ExternalEventTranslator`, `VoucherWebhookTranslator` |
| **Cross-cutting** | `VelocityAnomalyConsumer` + `SlidingWindowCounterStore`; `VoucherWebhookController` + `HmacVerifier` |
| **Wiring / config** | `KafkaConfig`, `JacksonConfig`, `BridgeTopics`, `PaymentMapping`, `VelocityProperties`, `VoucherWebhookProperties` |

---

## 5. The flows (each with a sequence diagram)

The following diagrams cover four v1 inputs, velocity and callbacks. Term deposits use the same validation loop as card spend, with `source=TERM_DEPOSIT_OPENED`. V2 reuses all five translations after lookup.

### 5.1 Card spend → `loyalty.earn.translated.v1`

The simplest flow. A settled card purchase. Because card spend has no sub-type, the source is the **constant `CARD_SPEND`**.

```mermaid
sequenceDiagram
    participant in as loyalty.ingress.card_spend.v1
    participant c as CardSpendConsumer
    participant om as ObjectMapper<br/>(Jackson 2)
    participant v as IngressSchemaValidator
    participant t as CardSpendTranslator<br/>(pure)
    participant k as KafkaTemplate
    participant out as loyalty.earn.translated.v1
    participant dlq as loyalty.ingress.card_spend.v1.dlq
    in->>c: ConsumerRecord(value = JSON)
    c->>om: readTree(value)
    alt unparseable JSON
        om-->>c: exception
        c->>dlq: send(value, header dlq-reason)
    else parsed to JsonNode
        c->>v: validateCardSpend(node)
        alt schema errors (missing amount/currency, bad currency, ...)
            v-->>c: validation messages
            c->>dlq: send(value, header dlq-reason)
            Note right of dlq: invalid never reaches<br/>the canonical stream
        else valid (empty set)
            v-->>c: {}
            c->>om: treeToValue(CardSpendIngress)
            c->>t: translate(ingress)
            t-->>c: EarnEvent(source = CARD_SPEND,<br/>customerId, payload{amount,currency,mcc,merchantId})
            c->>k: send(topic = earn.translated,<br/>key = customerId,<br/>headers: traceparent, source)
            k->>out: produce (idempotent)
        end
    end
    c->>in: commit offset (ack-mode RECORD)
```

**Step-by-step:**
1. `CardSpendConsumer` receives a Kafka record (raw JSON string).
2. It parses the JSON with the Jackson-2 `ObjectMapper`. Unparseable → DLQ, done.
3. `IngressSchemaValidator.validateCardSpend(node)` checks it against `loyalty.ingress.card_spend.v1.json`. Any error → DLQ, done.
4. The valid JSON is bound to a `CardSpendIngress` record, then `CardSpendTranslator.translate` produces an `EarnEvent` with `source = "CARD_SPEND"` and `payload = {amount, currency, mcc?, merchantId?}`. `eventId`, `customerId`, `occurredAt` carry through.
5. The `EarnEvent` is published to `loyalty.earn.translated.v1`, **keyed by `customerId`**, with the `traceparent` and `source` headers propagated.
6. The offset is committed (ack-mode `RECORD` → after each record).

### 5.2 Payment → `loyalty.earn.translated.v1`

All non-card payments share **one channel**, discriminated by a canonical `paymentType`. The source is resolved from `paymentType` via the bank-uniform `PaymentMapping`, and **`paymentType` is preserved on the payload** so DSL earning rules can discriminate further (e.g. exclude self-transfers).

```mermaid
sequenceDiagram
    participant in as loyalty.ingress.payment.v1
    participant c as PaymentConsumer
    participant v as IngressSchemaValidator
    participant m as PaymentMapping<br/>(bank-uniform config)
    participant t as PaymentTranslator<br/>(pure)
    participant k as KafkaTemplate
    participant out as loyalty.earn.translated.v1
    participant dlq as loyalty.ingress.payment.v1.dlq
    in->>c: ConsumerRecord(JSON)
    c->>v: validatePayment(node)
    alt schema-invalid (paymentType outside the enum, ...)
        v-->>c: errors
        c->>dlq: send(dlq-reason)
    else valid
        v-->>c: {}
        c->>c: treeToValue(PaymentIngress)
        c->>m: isMapped(paymentType)?
        alt unmapped but contract-valid (e.g. OTHER)
            m-->>c: false
            Note right of c: WARN + EMIT_FALLBACK_AND_ALERT<br/>→ earn_source = PAYMENT_COMPLETED (inactive)
        else mapped
            m-->>c: true
        end
        c->>t: translate(ingress, mapping)
        t->>m: earnSourceFor(paymentType)
        m-->>t: earn_source
        t-->>c: EarnEvent(source = earn_source,<br/>payload{amount,currency,paymentType,...})
        Note left of t: paymentType PRESERVED on payload<br/>so DSL rules can discriminate<br/>(e.g. exclude P2P under FUND_TRANSFER)
        c->>k: send(key = customerId, headers)
        k->>out: produce
    end
    c->>in: commit offset
```

**The mapping** (`bridge.payment.payment-type-to-earn-source` in `application.yml`):

| Canonical `paymentType` (contract enum) | → `earn_source` | Note |
|---|---|---|
| `BILL_PAYMENT` | `BILL_PAYMENT` | |
| `FUND_TRANSFER` | `FUND_TRANSFER` | |
| `P2P_TRANSFER` | `FUND_TRANSFER` | routed to the same source; DSL excludes via the preserved `paymentType` |
| `QR_PAYMENT` | `FUND_TRANSFER` | |
| `TOPUP` | `TOPUP` | |
| `OTHER` | `PAYMENT_COMPLETED` *(fallback)* | not in the map → **EMIT_FALLBACK_AND_ALERT** |
| *(any value outside the enum)* | — | **schema-invalid → DLQ** |

> **Two distinct failure modes, handled differently:**
> - A `paymentType` *outside the contract enum* is a **schema violation → DLQ** (the stream is blocked for that message).
> - A `paymentType` *inside the enum but absent from the map* (today only `OTHER`) is **not** an error: emit the inactive `PAYMENT_COMPLETED` fallback, log a WARN, and continue (the `EMIT_FALLBACK_AND_ALERT` policy). Drift doesn't block the stream; breakage does.

### 5.3 Reversal → `loyalty.payment.reversed.v1`

A refund/reversal. The Bridge does **not** touch the ledger — it only re-emits the reversal carrying the **`originalEventId`**, and `loyalty-core` reverses its own ledger entries matched on `source_ref`. This keeps the single-writer invariant on the ledger.

```mermaid
sequenceDiagram
    participant in as loyalty.ingress.reversal.v1
    participant c as ReversalConsumer
    participant v as IngressSchemaValidator
    participant t as ReversalTranslator<br/>(pure)
    participant k as KafkaTemplate
    participant out as loyalty.payment.reversed.v1
    participant core as loyalty-core<br/>(separate service)
    in->>c: ConsumerRecord(JSON)
    c->>v: validateReversal(node)
    v-->>c: ok (errors → reversal DLQ)
    c->>t: translate(ingress)
    t-->>c: ReversalEvent(originalEventId,<br/>reversalEventId, amount, currency)
    c->>k: send(key = customerId)
    k->>out: produce
    out->>core: consume
    Note right of core: reverses every point_ledger entry<br/>where source_ref == originalEventId.<br/>The Bridge writes NO ledger.
```

### 5.4 Customer lifecycle → `loyalty.member.lifecycle.v1`

A customer-lifecycle change (v1: customer closed). `lifecycleType` is already canonical, so it passes straight through. Customer-scoped because a Member may not even exist yet; `loyalty-core` consumes it.

```mermaid
sequenceDiagram
    participant in as loyalty.ingress.customer_lifecycle.v1
    participant c as LifecycleConsumer
    participant v as IngressSchemaValidator
    participant t as LifecycleTranslator<br/>(pure)
    participant k as KafkaTemplate
    participant out as loyalty.member.lifecycle.v1
    in->>c: ConsumerRecord(JSON)
    c->>v: validateLifecycle(node)
    v-->>c: ok (errors → lifecycle DLQ)
    c->>t: translate(ingress)
    t-->>c: MemberLifecycle(customerId,<br/>lifecycleType passthrough)
    c->>k: send(key = customerId)
    k->>out: produce
    Note right of out: customer-scoped — a Member<br/>may not yet exist. loyalty-core consumes.
```

### 5.5 Velocity anomaly → `loyalty.fraud.alert.v1`

The `-velocity` consumer group counts distinct event IDs per customer in the interval from `now - windowDays` through `now`. It evicts events in occurrence order. Crossing the threshold raises one `EARN_VELOCITY_SPIKE` alert. A new crossing can occur once the count drops back to the threshold or below.

Keep the translated topic keyed by customer and retain at least one full window. On assignment, the listener seeks back to the window start if the group has already processed it. Earlier committed records restore counts without alerts or offset commits. A retention warning means the broker may have removed part of the window. Check for missing history before relying on the count. Live records advance offsets after Kafka acknowledges any alert. Retries use the same customer and triggering event ID so Core can deduplicate.

```mermaid
sequenceDiagram
    participant in as loyalty.earn.translated.v1
    participant c as VelocityAnomalyConsumer<br/>(group: application-velocity)
    participant s as SlidingWindowCounterStore<br/>(in-memory, per<br/>customerId)
    participant k as KafkaTemplate
    participant out as loyalty.fraud.alert.v1
    in->>c: EarnEvent
    alt velocity disabled OR customerId == null
        c->>c: return (skip)
    else
        c->>s: Record a distinct event within the window
        s-->>c: New count or no change
        alt live record crosses threshold
            c->>k: send FraudAlert
            k->>out: produce (key = customerId)
            out-->>k: broker acknowledgement
            k-->>c: send completed
        end
        opt live record
            c->>in: commit offset
        end
    end
```

> Velocity monitoring consumes Bridge output independently of Earning. It measures translated activity before membership selection or award confirmation.

### 5.6 Voucher webhook → `loyalty.fulfillment.resume.v1`

Bridge authenticates the provider and publishes the result. Redemption stores
the evidence and signals the linked [Rochallor Engine workflow](../../docs/guides/workflow-engine.md).
Only the Redemption worker settles the linked order against Core. Bridge and the
partner need no Engine credentials.

The only **synchronous HTTPS** entry point. A 3rd-party voucher partner POSTs a callback when a voucher job is `READY`/`FAILED`. The request is HMAC-authenticated (threat **DD-2**); a valid one becomes a `loyalty.fulfillment.resume.v1` event, **keyed by `jobHandle`**, that `loyalty-redemption` uses to resume its saga. The `eventId` is deterministic (`voucher-resume:<jobHandle>:<status>`), so a partner retry is idempotent.

```mermaid
sequenceDiagram
    actor p as 3rd-Party Voucher<br/>Partner
    participant ctl as VoucherWebhookController<br/>POST /webhooks/voucher
    participant h as HmacVerifier
    participant t as VoucherWebhookTranslator<br/>(pure)
    participant k as KafkaTemplate
    participant out as loyalty.fulfillment.resume.v1
    p->>ctl: POST headers: X-Signature, X-Timestamp<br/>body {jobHandle, status, voucherCode, partnerRef}
    ctl->>h: verify(sig, ts, rawBody, now)
    Note right of h: HMAC-SHA256(secret, 'timestamp.rawBody')<br/>reject if ∣now - ts∣ exceeds tolerance<br/>constant-time compare
    alt invalid signature / stale timestamp
        h-->>ctl: false
        ctl-->>p: 401 Unauthorized
    else valid
        h-->>ctl: true
        ctl->>ctl: parse body
        alt jobHandle blank OR status not in {READY, FAILED}
            ctl-->>p: 400 Bad Request
        else accepted
            ctl->>t: translate(req, now)
            t-->>ctl: FulfillmentResume<br/>(eventId = voucher-resume:{jobHandle}:{status})
            ctl->>k: send(key = jobHandle)
            k->>out: produce
            ctl-->>p: 202 Accepted
        end
    end
    Note right of out: job-scoped (key = jobHandle).<br/>Deterministic eventId → partner retry is<br/>idempotent.
```

The partner-facing HTTP contract is specified in [`docs/openapi/loyalty-integration-bridge-webhooks.yaml`](../../docs/openapi/loyalty-integration-bridge-webhooks.yaml).

---

## 6. Data reference

### 6.1 Ingress (Layer 1) — what the bank's adapter sends

The v1 inputs below carry `customerId`. V2 supplies `source` and `externalId` instead. Protect identifiers and DLQ contents as sensitive. See the [bundled JSON Schemas](https://github.com/batnam/rochallor-loyalty/tree/main/src/loyalty-integration-bridge/src/main/resources/schema) and [ingress specification](../../docs/asyncapi/loyalty-ingress.yaml).

**`loyalty.ingress.card_spend.v1`** — required: `eventId, customerId, occurredAt, amount, currency, schemaVersion`

| Field | Type | Notes |
|---|---|---|
| `eventId` | string (≥1) | idempotency key |
| `customerId` | integer | bank CIF |
| `occurredAt` | string (date-time) | settlement time |
| `amount` | number (> 0) | debited perspective, in `currency` |
| `currency` | USD or VND, subject to the bank allowlist | |
| `mcc` | string \| null | merchant category code |
| `merchantId` | string \| null | |
| `schemaVersion` | integer `const 1` | |

**`loyalty.ingress.payment.v1`** — required: above (minus `mcc`) **plus** `paymentType`

| Extra field | Type | Notes |
|---|---|---|
| `paymentType` | enum `BILL_PAYMENT, FUND_TRANSFER, P2P_TRANSFER, QR_PAYMENT, TOPUP, OTHER` | discriminator; **outside enum → DLQ** |
| `billerCategory` | string \| null | for `BILL_PAYMENT` |
| `recipientRelationship` | enum `OWN_ACCOUNT, OWN_CUSTOMER, OTHER_CUSTOMER, EXTERNAL_BANK` \| null | for anti-self-transfer DSL |
| `topupTarget` | enum `MOBILE_AIRTIME, E_WALLET, PREPAID_CARD` \| null | for `TOPUP` |
| `merchantId` | string \| null | |

**`loyalty.ingress.term_deposit.v1`** — a newly opened deposit maps to `TERM_DEPOSIT_OPENED`.

**`loyalty.ingress.reversal.v1`** — carries `originalEventId` (the earn being reversed), `reversalEventId`, `amount`, `currency`.

**`loyalty.ingress.customer_lifecycle.v1`** — carries `lifecycleType`, `reason`.

### 6.2 Canonical (Layer 2) — what the Bridge emits

| Output topic | Java type | Key | Scope | Consumed by |
|---|---|---|---|---|
| `loyalty.earn.translated.v1` | `EarnEvent` | `customerId` | customer-scoped (no `programId`) | `loyalty-earning`, `VelocityAnomalyConsumer` |
| `loyalty.payment.reversed.v1` | `ReversalEvent` | `customerId` | customer-scoped | `loyalty-core` |
| `loyalty.member.lifecycle.v1` | `MemberLifecycle` | `customerId` | customer-scoped | `loyalty-core` |
| `loyalty.fraud.alert.v1` | `FraudAlert` | `customerId` | customer-scoped | `loyalty-core` (Admin reads over HTTP) |
| `loyalty.fulfillment.resume.v1` | `FulfillmentResume` | `jobHandle` | job-scoped | `loyalty-redemption` |

`EarnEvent` shape: `{eventId, eventType, occurredAt, schemaVersion, customerId, source, payload}`. The full AsyncAPI is [`docs/asyncapi/loyalty-integration-bridge.yaml`](../../docs/asyncapi/loyalty-integration-bridge.yaml).

### 6.3 Partition key — why `customerId`

Bridge keys canonical customer events by the resolved `customerId`. Kafka ordering applies within one topic partition. A reversal can arrive before the earn on another topic. Core retains the refund until it can match the original grant receipts.

---

## 7. Code map — concept → package → class

Package root: `io.github.batnam.loyalty.bridge`.

| Package | What lives there | Key classes |
|---|---|---|
| *(root)* | Spring Boot entry point | `IntegrationBridgeApplication` |
| `ingress` | Layer-1 input records (one per channel) | `CardSpendIngress`, `PaymentIngress`, `ReversalIngress`, `CustomerLifecycleIngress`, `TermDepositIngress` |
| `canonical` | Layer-2 output records | `EarnEvent`, `ReversalEvent`, `MemberLifecycle`, `FraudAlert`, `FulfillmentResume` |
| `validate` | JSON-Schema validation | `IngressSchemaValidator` |
| `translate` | Channel mapping and v2 normalization | `CardSpendTranslator`, `PaymentTranslator`, `ReversalTranslator`, `LifecycleTranslator`, `TermDepositTranslator`, `ExternalEventTranslator`, `VoucherWebhookTranslator` |
| `consume` | Ingress listeners | `CardSpendConsumer`, `PaymentConsumer`, `ReversalConsumer`, `LifecycleConsumer`, `TermDepositConsumer`, `ExternalCustomerConsumer` |
| `velocity` | Fraud detector + window store | `VelocityAnomalyConsumer`, `SlidingWindowCounterStore` |
| `webhook` | HTTPS voucher endpoint + HMAC | `VoucherWebhookController`, `HmacVerifier`, `VoucherWebhookRequest` |
| `config` | Spring wiring + typed config | `KafkaConfig`, `JacksonConfig`, `BridgeTopics`, `PaymentMapping`, `VelocityProperties`, `VoucherWebhookProperties` |

Consumers perform the I/O. V1 translators map typed business fields. `ExternalEventTranslator` builds validators from the bundled v1 schemas, adapts identity and currency constraints and runs the relevant translator.

---

## 8. Configuration reference (`application.yml`)

Everything is overridable per deployment via env vars / config.

| Key | Default | Meaning |
|---|---|---|
| `spring.kafka.bootstrap-servers` | `${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}` | broker address |
| `bridge.topics.*` | the canonical names | every input/output/DLQ topic name (overridable) |
| `bridge.payment.payment-type-to-earn-source` | the §5.2 map | bank-uniform `paymentType → earn_source` routing |
| `bridge.payment.fallback-earn-source` | `PAYMENT_COMPLETED` | inactive source for unmapped-but-valid `paymentType` |
| `bridge.velocity.enabled` | `true` | master switch for the fraud detector |
| `bridge.velocity.window-days` | `30` | sliding-window size |
| `bridge.velocity.max-earns-per-window` | `500` | earns above this in the window → `EARN_VELOCITY_SPIKE` |
| `bridge.voucher.hmac-secret` | `${VOUCHER_WEBHOOK_HMAC_SECRET:change-me-in-deployment}` | **inject from the secret store — never commit** |
| `bridge.voucher.timestamp-tolerance-seconds` | `300` | webhook replay window |

**Kafka semantics set in code/`KafkaConfig`:** producer `acks=all` + `enable.idempotence=true`; consumer `enable.auto.commit=false`, `auto.offset.reset=earliest`; listener ack-mode `RECORD` (commit after each record). String key/value throughout — the Bridge serialises canonical events to JSON itself.

**A note on Jackson (a real gotcha):** Spring Boot 4 defaults to **Jackson 3** (`tools.jackson`), but the networknt validator and the Bridge code use **Jackson 2** (`com.fasterxml`). `JacksonConfig` therefore provides an explicit Jackson-2 `ObjectMapper` (with `JavaTimeModule`, ISO-8601 instants). If you inject `ObjectMapper`, you get this Jackson-2 bean.

---

## 9. Error handling, idempotency, tracing

- **Validation failures and unparseable JSON → per-channel DLQ**, with a `dlq-reason` header, and are **never** forwarded downstream. One bad message from a bank adapter surfaces loudly and locally without corrupting the canonical stream.
- **Idempotency:** the producer is idempotent (no broker-side dup on retry); the `eventId` is carried through unchanged so downstream consumers (e.g. `loyalty-earning`) dedupe. Together → "effectively exactly-once" without 2PC. There is **no outbox table** — there is no business DB write to keep transactional with the publish.
- **Tracing:** every consumer copies the `traceparent` (and `source`) header from the inbound record onto the outbound one, so a single distributed trace spans *bank adapter → Bridge → earning → core*. This is the first thing to check when debugging "why didn't this customer earn?".
- **Availability.** A cold counter window can delay alerts. Award processing continues independently.

---

## 10. Security — the voucher webhook (DD-2)

The webhook is the only inbound HTTP surface, so it is authenticated:

- The partner sends `X-Signature` = `hex(HMAC-SHA256(secret, "<X-Timestamp>.<rawBody>"))` and `X-Timestamp` (epoch seconds).
- `HmacVerifier` recomputes the HMAC over the **raw body** (no re-serialisation), rejects a timestamp outside `timestamp-tolerance-seconds` (replay window), and compares signatures in **constant time** (`MessageDigest.isEqual`).
- Invalid signature or stale timestamp → **401**; malformed body or bad `status` → **400**; accepted → **202**.
- **Nonce-level dedupe is deliberately deferred** — it needs state, which the Bridge avoids. The timestamp window + the deterministic `eventId` are the stateless defences.

---

## 11. Build & run (developer guide)

**Stack:** Java 25 · Spring Boot 4.0.0 · Spring Kafka · networknt json-schema-validator 1.5.6 · Gradle (Kotlin DSL).

```bash
# Requires a JDK 25 toolchain (the build pins languageVersion = 25).
./gradlew test            # unit + integration tests
./gradlew bootRun         # needs a Kafka broker at $KAFKA_BOOTSTRAP_SERVERS (default localhost:9092)
```

**Tests:**
- **Unit** — the pure translators and the window store / HMAC verifier (`*TranslatorTest`, `SlidingWindowCounterStoreTest`, `HmacVerifierTest`). Fast, no broker.
- **Integration** — `BridgeIntegrationTest` spins up a **real Kafka broker via Testcontainers** (`confluentinc/cp-kafka:7.6.1`), produces a `loyalty.ingress.*` event, and asserts the canonical output (or the DLQ for an invalid one). It is **skipped automatically when Docker is absent** (`assumeTrue(...isDockerAvailable())`).

> These IT caught three real fail-to-boot bugs that unit tests missed (invalid schema `$id`, missing Jackson-2 bean, missing typed `KafkaTemplate`). Keep them green.

From the host, try one message against the Compose broker:
```bash
kafka-console-producer --topic loyalty.ingress.card_spend.v1 --bootstrap-server localhost:29092 <<'EOF'
{"eventId":"demo:1","customerId":100990001,"occurredAt":"2026-05-29T10:30:00Z","amount":42.50,"currency":"USD","mcc":"5411","schemaVersion":1}
EOF
kafka-console-consumer --topic loyalty.earn.translated.v1 --bootstrap-server localhost:29092 --from-beginning
# → an EarnEvent with "source":"CARD_SPEND", keyed by customerId
```

---

## 12. Operating it

- **Scaling.** Customer keys preserve partition ordering. Rebalancing can move traffic away from the process holding its previous window.
- **DLQ triage:** consume a `loyalty.ingress.*.dlq` topic and read the `dlq-reason` header to see why a message failed. A spike usually means a **bank adapter shipped a non-conforming change** — fix the adapter, then replay the DLQ.
- **Restart.** Check lag, committed offsets and the fraud detection gap. The default offset reset policy applies only when Kafka lacks a valid committed offset.
- **Config changes** (schemas, mapping, thresholds) take effect on **Pod restart** — there is no live config-watcher, by deliberate choice.
- **Secrets:** `VOUCHER_WEBHOOK_HMAC_SECRET` must come from the deployment secret store; the default `change-me-in-deployment` is intentionally non-functional.

---

## 13. FAQ — the day-one questions

**Q: Why doesn't the Bridge figure out which Member/Program earned?**
Bridge resolves the external customer only. Earning asks Core which program memberships qualify and freezes the targets, rules and caps. This keeps the bank input independent of a customer’s program selection.

**Q: Where does the bank's native `transactionType → paymentType` mapping happen?**
In the **bank-side adapter**, outside this repo. The Bridge only knows the canonical `paymentType` enum and the Loyalty-owned `paymentType → earn_source` map.

**Q: A new `paymentType` appeared — do I write a new consumer?**
No. Add an enum value to the payment schema + a row to the `paymentType → earn_source` map. Same consumer.

**Q: Why no database?**
Everything the Bridge does is a pure function of *(ingress event + frozen config)*. The only state worth keeping is "which offset have I consumed?", which Kafka owns.

**Q: What's the difference between a DLQ'd message and a fallback-source message?**
The DLQ retains invalid messages and v2 identity failures. The valid payment type `OTHER` produces the fallback label `PAYMENT_COMPLETED` and a warning. The seeded registry contains no earning source for that label.

**Q: Why is the clawback not done here?**
The Bridge writes no ledger. It emits `loyalty.payment.reversed.v1` and `loyalty-core` reverses entries by `source_ref`, preserving the single-writer ledger invariant.

---

## 14. Cross-references

- [C4 Level 3 — component view](../../docs/c4/level-3-loyalty-integration-bridge.md)
- [Ingress contract — producer obligations](../../docs/asyncapi/INGRESS-CONTRACT.md) · [`loyalty-ingress.yaml`](../../docs/asyncapi/loyalty-ingress.yaml) · [bridge AsyncAPI](../../docs/asyncapi/loyalty-integration-bridge.yaml) · [webhook OpenAPI](../../docs/openapi/loyalty-integration-bridge-webhooks.yaml)
- [Glossary `CONTEXT.md`](../../docs/domain-context.md)

---

*End of document.*
