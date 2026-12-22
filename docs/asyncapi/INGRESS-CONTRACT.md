# Loyalty Integration Contract — Producer Obligations

> **What this is.** The **normative, bank-agnostic** set of obligations that **any Host Bank's bank-side adapter MUST satisfy** to integrate with the Rochallor Loyalty Platform. It is part of the **Loyalty Integration Contract** and is **owned by Loyalty**. Hand this page to a Host Bank's integration team together with the two machine-readable specs below.
>
> Each bank owns the mapping from its native events. The repository supplies a Java reference adapter, transport examples and a contract kit. These use synthetic data.

---

## The contract (what you implement against)

| Artifact | Surface | What it defines |
|---|---|---|
| [`loyalty-ingress.yaml`](loyalty-ingress.yaml) | Kafka (produce) | The `loyalty.ingress.*` channels + JSON Schemas your adapter produces to. |
| [`../openapi/loyalty-integration-bridge-webhooks.yaml`](../openapi/loyalty-integration-bridge-webhooks.yaml) | HTTPS (POST) | The voucher partner webhook (`POST /webhooks/voucher`). |

The platform's `loyalty-integration-bridge` validates every inbound event against the bundled JSON Schema; **a non-conforming event is routed to a per-channel DLQ, not processed**.

## Ownership boundary

| Loyalty owns (this contract) | The Host Bank owns (its adapter, out of repo) |
|---|---|
| The `loyalty.ingress.*` channel set, JSON Schemas, and canonical vocabularies (`paymentType`, `lifecycleType`, …). | Mapping the bank's **native** event vocabulary → this contract. |
| The common contract and test fixtures. | Resolve the account to an authorized customer reference in the bank adapter. |
| `paymentType → earn_source` routing (bank-uniform, internal to the Bridge). | De-duplicating native multi-step events down to one settled event. |

## Producer obligations (normative — every adapter MUST)

1. **One event per completed business activity.** If the native system emits a per-step lifecycle, the adapter emits **exactly once**, at the **settled/completed** outcome (e.g. `step=COMPLETED, status=SUCCESS`). Authorisations, intermediate steps, and pending states are **not** earnable (no pre-settle).
2. **Customer identity.** V1 uses numeric CIF. V2 supplies the exact external text and its registered source, including leading zeroes. Core resolves this pair to its own key. A program-specific member ID is separate.
3. **Deterministic, stable `eventId`.** The same business activity MUST always yield the **same** `eventId` (e.g. derived from the native transaction id). This is the platform's idempotency key — it makes step de-duplication and adapter retries safe (downstream dedups on it).
4. **Customer scope.** Partition v1 by `customerId` and v2 by the external customer key within the configured source. Do not send `memberId` or `programId`. Use the original transaction time with an offset. Bank profiles exclude purchases before enrollment by default, including on replay. A pre-enrollment exception requires bank permission and an approved policy applicable at purchase time.
5. **Canonical vocabulary only.** Discriminators such as `paymentType` MUST be a value from the contract's closed enum. A value outside the enum is a contract violation (→ DLQ); map anything you can't classify to **`OTHER`**.
6. **Propagate `traceparent`.** Set the W3C `traceparent` header from the originating banking transaction so one distributed trace spans bank → Bridge → earning → core. If none exists natively, synthesise one per activity.
7. **Reversal lineage.** Preserve the original event ID, identity and currency. Use a different stable reversal ID for each partial refund. Core applies the cumulative refunded fraction to each actual grant. A refund can wait for outstanding program receipts.
8. **Data minimization.** Include only the required identity. Exclude PAN, card digits, raw account numbers, names, phone numbers and national IDs.
9. **Money.** Use exact major units in v1 and integer `amountMinor` in v2 monetary events. The supported scales are VND 0, USD 2 and THB 2. Respect the deployment currency list. Loyalty performs no FX conversion.
10. **Validation.** Produce JSON matching the selected schema. The v2 envelope contains `schemaVersion`, `source`, `externalId`, `channel` and `event`. Validate before sending and check the channel DLQ for rejected input.

## Webhook-specific obligations (voucher partner)

- Sign `HMAC-SHA256(sharedSecret, "<X-Timestamp>.<raw-body>")`, hex-encoded in `X-Signature`; send the matching `X-Timestamp` (epoch seconds). Requests outside the replay window or with a bad signature are rejected `401` (threat DD-2).
- `jobHandle` MUST match the provider reference stored in `redemption_saga.external_ref`. The handle and optional voucher code each allow up to 256 characters. HTTP 202 confirms broker acknowledgement. On timeout or HTTP 503, retry with the same handle and outcome using a fresh timestamp and signature.
- The Bridge keys [the Kafka message](loyalty-integration-bridge.yaml) by the handle and sets `externalRef` to it. HTTP `status=READY` becomes `outcome=SUCCESS` and `FAILED` becomes `FAILURE`. Optional `voucherCode` and `partnerRef` move into `payload`.

## Channel quick-reference

| Produce to | When | Canonical result |
|---|---|---|
| `loyalty.ingress.v2` | One of the five channel discriminators and an external customer reference | Same canonical domain events after normalization |
| `loyalty.ingress.card_spend.v1` | A settled card purchase | Earn, `source=CARD_SPEND` |
| `loyalty.ingress.payment.v1` | A completed non-card payment (bill / transfer / P2P / QR / top-up) | Earn, `source` from `paymentType` |
| `loyalty.ingress.reversal.v1` | A reversal/refund of a prior earn | Core-driven clawback |
| `loyalty.ingress.customer_lifecycle.v1` | A customer-lifecycle change (v1: closed) | Member lifecycle |
| `loyalty.ingress.term_deposit.v1` | A term deposit opened | Earn, `source=TERM_DEPOSIT_OPENED` |
| `POST /webhooks/voucher` | 3rd-party voucher fulfilment outcome | Redemption saga resume |

## Versioning

V1 and v2 coexist. Keep event IDs stable during migration. Never use a new ID to retry a disputed grant or failed bank request. Run the [bank profiles](../deployments/README.md) and check the [payout contract](../openapi/bank-adapter.yaml) before promotion.
