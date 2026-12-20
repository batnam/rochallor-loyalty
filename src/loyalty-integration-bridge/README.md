# loyalty-integration-bridge

The **ingress gateway** for the Loyalty platform.

A Host Bank's adapter produces **ingress events** that conform to the Loyalty-authored contract
([`docs/asyncapi/loyalty-ingress.yaml`](../../docs/asyncapi/loyalty-ingress.yaml)). This service:

1. Consumes five v1 topics or the shared v2 envelope.
2. Resolves external identity through Core for v2, normalizes money and checks the channel fields.
3. Routes purchases to `loyalty.earn.translated.v1`, reversals to `loyalty.payment.reversed.v1` and closures to `loyalty.member.lifecycle.v1`. Earning selects eligible programs.
4. Routes invalid messages to the input topic's `.dlq`. For v2 inspect `dlq-reason`, including `IDENTITY_UNRESOLVED`, before replaying the original ID.

Bridge has no database. The velocity detector keeps a per-customer window in memory.

> **New here?** Read [`DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-integration-bridge/DETAILED-DESIGN.md) — a self-contained design + user guide
> (concepts, context, per-flow sequence diagrams, data/config reference, run & operate). You should not
> need to read the code to understand the service.

## External identity and money

The v2 envelope carries `source`, `externalId`, `channel` and the nested `event` on
`loyalty.ingress.v2`. Resolve the pair through Core before routing the canonical event.
Keep `occurredAt`, the stable source event ID and the original reference on a reversal.
Profile currency scales are VND 0, USD 2 and THB 2. Reject invalid precision and unsupported
currencies. V1 keeps major-unit amounts for compatible CIF deployments. See the
[ingress obligations](../../docs/asyncapi/INGRESS-CONTRACT.md).

## Slice status

| Channel | Status |
|---|---|
| `loyalty.ingress.card_spend.v1` → `loyalty.earn.translated.v1` | Implemented (constant `source=CARD_SPEND`) |
| `loyalty.ingress.payment.v1` → `loyalty.earn.translated.v1` | Implemented (canonical `paymentType` → `earn_source`, bank-uniform map; `paymentType` preserved for DSL) |
| `loyalty.ingress.reversal.v1` → `loyalty.payment.reversed.v1` | Implemented (clawback core-driven) |
| `loyalty.ingress.customer_lifecycle.v1` → `loyalty.member.lifecycle.v1` | Implemented |
| `loyalty.ingress.term_deposit.v1` | Implemented for term deposits |
| `loyalty.ingress.v2` | All five channels with source-scoped external identity |
| Velocity Anomaly consumer → `loyalty.fraud.alert.v1` | Implemented (sliding window per customerId, hysteresis; degraded-availability) |
| Voucher webhook (HTTPS + HMAC) → `loyalty.fulfillment.resume.v1` | Implemented (`POST /webhooks/voucher`, HMAC-SHA256 + timestamp window, DD-2) |

## Build & run

Stack: **Java 25** · **Spring Boot 4.x** · **Spring Kafka** · **Gradle (Kotlin DSL)**.

```bash
./gradlew test          # translator, schema, velocity and webhook tests
./gradlew bootRun       # set KAFKA_BOOTSTRAP_SERVERS and CORE_BASE_URL for v2
```

> Requires a **JDK 25** toolchain. The Gradle build pins `languageVersion = 25`; install JDK 25
> (or configure Gradle toolchain auto-provisioning) — a lower local JDK will not satisfy it.
