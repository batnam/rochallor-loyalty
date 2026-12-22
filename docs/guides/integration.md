# Connect a bank to Loyalty

Start with one test Program, one synthetic customer and one settled purchase. Prove that the same customer can see the credit, that replay leaves it unchanged and that a refund removes the correct amount. Add payout only after the bank can look up an uncertain order and reconcile its statement.

## 1. Agree on the boundaries

| Bank team | Implement or supply | Verify against |
|---|---|---|
| Identity and channels | Employee scope, customer context, account ownership and approval proofs | [Admin BFF](../openapi/loyalty-admin-bff.yaml) and [Mobile BFF](../openapi/loyalty-mobile-bff.yaml) |
| Transaction processing | A mapper from settled native activity to Loyalty ingress, a durable publisher and replay checkpoints | [Producer obligations](../asyncapi/INGRESS-CONTRACT.md) and [event schemas](../asyncapi/loyalty-ingress.yaml) |
| Product and data | Source meanings, effective times, approved fields, units, evidence references and maximum ages | [Policy configuration](../dsl/business-policies.md) |
| Payments | Idempotent disbursement, status lookup, independent statement and an exception owner | [Adapter API](../openapi/bank-adapter.yaml) |
| Platform | Private service endpoints, identity provider connection, broker access, per-bank storage and secret delivery | [Deployment instructions](maintainer.md) |

Choose the identity namespace, external format, currency exponent and calendar **before** loading records. Keep these distinctions in the mapping document.

| Identifier | Example | Reuse rule |
|---|---|---|
| `source` + `externalId` | `CIF` and `"00123"` | Preserve source, case and leading zeros across Mobile, ingress and payout. |
| `customerId` | Internal numeric key | Core resolves this key. A mapped external identity can have a negative internal key. Legacy v1 CIFs must be non-negative. |
| `memberId` | A membership in Program 1 | Use the correct Program membership for the scoped ledger and adjustments. |
| `eventId` | `purchase-001` | One settled activity, one stable ID across retries and transports. |
| `reversalEventId` | `refund-001` | One unique refund ID linked to the original purchase. Retain it on replay. |
| Redemption key and Bank order ID | A client-generated request key and a provider-facing order ID | Preserve both. The bank adapter uses the Bank order ID as its own idempotency key. |
| Account number | `"000042"` | A verified payout destination. Keep it out of earning events. |

## 2. Wire identity before exposing either BFF

Set `bank.iam.base-url` and `bank.iam.service-key` on both BFFs, Core and Redemption in the protected environment. Inject the service credential through the deployment secret store. The service calls use `X-Service-Key`. Keep the credential out of browsers, apps, source files and reports. The reference provider is an integration example. A bank must connect its own authority and protect the service links.

| Caller | Provider operation | What the provider must establish |
|---|---|---|
| Admin BFF | `POST /context` with `kind=employee` and a token | Return authenticated `actor`, `roles` and numeric `programs`. Reject attempts to set the actor or roles in the client query. |
| Mobile BFF | `POST /context` with `kind=mobile` and a token | Return `source`, `externalId` and `programs`. The customer headers must match exactly and appear once each. |
| Core | `POST /approval` | Bind proof to the request, maker, checker, Program, outcome, payload and applicable revision. Return `authorized` only for a matching decision. |
| Redemption | `POST /step` | Verify the order key and proof against customer, account, Program, reward, revision, points, amount in minor units and currency. |

### Protected Mobile session

Use a non-production gateway and a test identity issued for Program 1. In a **separate shell**, set `MOBILE` to the gateway base including its configured prefix. Obtain `CUSTOMER_TOKEN`, `IDENTITY_SOURCE` and `EXTERNAL_ID` from the same verified session. Set `TCS_VERSION` to the accepted numeric terms version. The first command records consent. Run it only for the consenting test identity.

```bash
CUSTOMER_HEADERS=(-H "Authorization: Bearer $CUSTOMER_TOKEN"
  -H "X-Identity-Source: $IDENTITY_SOURCE"
  -H "X-External-Customer-Id: $EXTERNAL_ID")
jq -n --argjson terms "$TCS_VERSION" '{tcsVersion:$terms}' |
  curl -fsS "$MOBILE/v2/me/programs/1/opt-in" "${CUSTOMER_HEADERS[@]}" \
    -H 'Content-Type: application/json' --data-binary @-
curl -fsS "$MOBILE/v2/me/programs/1/balance" "${CUSTOMER_HEADERS[@]}"
curl -fsS "$MOBILE/v2/me/programs/1/rewards" "${CUSTOMER_HEADERS[@]}" |
  jq '.items[] | {rewardId,pointCost,rewardRevision}'
```

Check that omitting the bearer returns 401, and a conflicting identity header or unassigned Program returns 403. Mobile v2 accepts the identity in headers. Do not include a customer or member ID in the body. Protected Admin uses an employee bearer and rejects `userId` and `roles` overrides. The lab's employee query parameters are restricted to the unprotected fixture.

## 3. Map a bank purchase with the SDK

[Choose a bank SDK](bank-sdks.md) explains how the adapter and classifier work together. The example Java mapper omits `event.mcc`. If a policy uses the Bank Module SDK, preserve the original four-digit code as text in the Kafka event and [verify the classification](bank-module-rollout.md#check-an-actual-purchase).

From the repository root, use JDK 25, Python 3.12 and an isolated temporary directory. If you already have a verified SDK archive, extract it and start at the directory change into the extracted kit. The tests send synthetic payments to a local fixture. Never point them at a live endpoint.

```bash
python3.12 sdk/package.py
KIT=$(mktemp -d)
tar -xzf sdk/build/distributions/bank-integration-sdk-1.0.0.tar.gz -C "$KIT"
cd "$KIT/bank-integration-sdk-1.0.0"
python3.12 -m venv .venv
.venv/bin/python -m pip install -r sdk/contract-test-kit/requirements.txt
.venv/bin/python -m pytest -q sdk/contract-test-kit --junitxml=bank-a.xml
```

The reference kit starts its adapter and test hub. Check the test report for failures and capability skips. The default A profile exercises card and payout. For B and C, add `--profile docs/deployments/bank-b/profile.json --capabilities card` or the corresponding C path. Treat a skipped feature as unverified.

From the extracted folder, run the adapter in the foreground. The example uses only its card mapper. No payment request is needed.

```bash
adapters/java-reference/build/install/java-reference/bin/java-reference \
  docs/deployments/bank-a/profile.json http://127.0.0.1:19081 19080
```

In another terminal at the repository root, send the supplied synthetic fixture. Stop the adapter with Ctrl+C when finished.

```bash
curl -fsS http://127.0.0.1:19080/capabilities
curl -fsS -H 'Content-Type: application/json' --data-binary @adapters/samples/card.json \
  http://127.0.0.1:19080/map/card | jq .
```

Check `schemaVersion=2`, `source=CIF`, `externalId="00123"`, `channel=card_spend`, `event.eventId=purchase-001`, `event.currency=VND` and `event.amountMinor=50000`. This sample has a fixed historical timestamp. A newly enrolled customer normally earns nothing for an earlier purchase. Use the [first transaction](first-transaction.md) to generate a fresh event for the base lab.

A `200` here proves the mapping. Delivery still needs a broker acknowledgement. A non-settled card stage yields `204`. Inspect the rejected field on `400` before retrying. Keep authorization, initiation and cancellation messages out of the earning stream.

### Convert money once

| Incoming value | v2 `amountMinor` | Amount used in earning expressions |
|---|---:|---:|
| 50,000 VND | 50000 | 50000 |
| 300.15 USD | 30015 | 300.15 |
| 12.34 THB | 1234 | 12.34 |

VND has exponent 0. USD and THB have exponent 2. Use exact decimal conversion. Reject unsupported currencies, excess precision and amounts outside the permitted positive integer range. No FX conversion takes place. Legacy v1 uses decimal currency units in `amount`. V2 uses `amountMinor` inside `event`. Never send both.

## 4. Deliver, replay and reverse

For recovery after losing the delivery journal, configure the reference
[source archive](https://github.com/batnam/rochallor-loyalty/blob/main/sdk/README.md#recover-a-lost-card-delivery-journal)
on independently protected bank storage. Keep the checkpoint from the last reconciled
backup, pause intake and replay through the last archived event. Preserve source IDs
even after the original delivery was acknowledged. The card archive cannot reconstruct
other input channels, payout decisions or missing approvals.

Publish to `loyalty.ingress.v2` using a stable partition key for the external customer within its source. Propagate `source` and `traceparent` in the record headers. Preserve the original instant with an offset. Keep Program selection inside Loyalty. Bridge uses the channel to distinguish `card_spend`, `payment`, `term_deposit`, `reversal` and `customer_lifecycle`. Consult the [channel-specific fields](../asyncapi/loyalty-ingress.yaml) before adding a payment type or lifecycle action.

1. Stage the original activity and headers durably. The reference `adapters/ingress.py` uses a per-bank journal and a single delivery worker. For Kafka intake, disable automatic source commits.
2. Map one completed activity to one business event. Call the publisher and wait for broker acknowledgement before completing the delivery checkpoint. Preserve the journal across restarts.
3. On a timeout, restart from the recorded item. A crash after broker acknowledgement may duplicate delivery. Reuse the ID, content and timestamp. A changed payload under the same ID needs investigation.
4. Follow the purchase through `loyalty.earn.translated.v1`, the Program decision, Core receipt and ledger. Consumers of `loyalty.earning.points_earned.v1` deduplicate by the published event ID. One original purchase can yield several Program summaries.
5. For invalid envelopes or unresolved identities inspect `loyalty.ingress.v2.dlq` with restricted access. Correct the mapping or identity registration and check for an existing posting before replay.

### Practice a partial refund

Return to the original **base Compose** Bash session from [the first transaction](first-transaction.md). Use a fresh customer with the 50-point credit and no other activity. The purchase had `proportional=true`. Refund 20,000 of the original 50,000 VND. Run the construction block once so the refund keeps its timestamp.

```bash
REFUND=$(jq -cn --arg customer "$CUSTOMER" --arg original "$EVENT" \
  --arg refund "refund-$RUN" --arg at "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
  '{schemaVersion:2,source:"RETAIL",externalId:$customer,channel:"reversal",
    event:{eventId:$refund,reversalEventId:$refund,originalEventId:$original,
      occurredAt:$at,amountMinor:20000,currency:"VND"}}')
guide_publish "$REFUND"
```

Poll until both balances are **30** and verify one compensating entry of −20 per balance. Run `guide_publish "$REFUND"` again with the unchanged JSON and repeat the reads. No additional debit should appear. Original grants remain in the ledger.

```bash
for attempt in $(seq 1 30); do
  BALANCE=$(guide_balance)
  if echo "$BALANCE" | jq -e '.redeemableBalance==30 and .qualifyingBalance==30' >/dev/null; then
    break
  fi
  sleep 2
done
echo "$BALANCE"
guide_transactions
```

For real returns, use a distinct ID per actual refund. Core computes the cumulative clawback against posted grants, including partial awards. It applies prior refunds to later additions. Cap usage remains spent by default. Monitor recovery shortfalls if floors are configured.

## 5. Connect redemption and settlement

**In a protected test environment**, read the current offer. The customer must accept its cost and revision. Verify account ownership and obtain transaction-specific proof for cashback. The following is an HTTP template for an authorized synthetic order. Replace each placeholder with its actual test value.

```http
POST /v2/redemptions HTTP/1.1
Authorization: Bearer <customer-token>
X-Identity-Source: <verified-source>
X-External-Customer-Id: <verified-external-id>
X-Step-Up-Token: <proof-for-this-quote-and-account>
Idempotency-Key: <stable-client-order-key>
Content-Type: application/json

{"programId":1,"rewardId":88,"rewardRevision":2,"accountNumber":"000042"}
```

Read status through `GET /v2/me/programs/1/redemptions/{id}`. For `409 QUOTE_CHANGED`, refresh the offer, ask for consent to the revised price and obtain fresh proof. A lost response to an accepted order calls for the original request key and contents. A missing or mismatched step-up proof requires the correct authorization.

| Provider outcome | Required handling |
|---|---|
| Initial cashback dispatch | Redemption supplies the Bank order ID to `POST /v2/disbursements`. The adapter's `Idempotency-Key` must equal `orderId`. Persist the order and validate the separate account and money fields. |
| Matching `PAID` | Require an external reference. Confirm completion, one reservation commit and one matching statement entry. |
| Matching `DECLINED` | Expect no payment reference. Verify terminal failure and the corresponding release. |
| Timeout, incomplete result or `202 PENDING` | Keep the hold. Query `GET /disbursements/{orderId}`. Reconcile the statement before any manual resolution. Never issue a second payment to resolve uncertainty. |
| Same ID, different contents | Stop and investigate the conflict. Retain both references and sanitized evidence. |
| Delayed voucher | Correlate the original provider reference. Use authorized `GET /provision/{ref}` only if supported. Disabled lookup returns 409 on the internal reconciliation operation. |

For a third-party voucher, deliver the signed result to the Bridge webhook. Redemption
links the verified outcome to its [Engine instance](workflow-engine.md#third-party-voucher-settlement).
Bank adapters never publish Engine jobs directly. Verify an issued voucher, a decline and
a late delivery against the original reservation before signing off.

For SOAP, validate the response against the expected customer reference. For SFTP, process a completed file only after checking batch ID, business day, currency, row count and total against its trailer. A repeated batch with changed content is an incident. The [SDK notes](https://github.com/batnam/rochallor-loyalty/blob/main/sdk/README.md) describe the reference journal and sample files. Production transport, credentials and partner certification remain bank work.

## 6. Sign off the connection

Record the bank, application build, profile and adapter versions, enabled capabilities, environment, cutoff and test owner. Retain sanitized evidence for one positive purchase, an invalid identity, replay, a partial refund, an early refund, a lost response, a declined order and a provider outage for each enabled route. Compare the external statement, reservations and ledger twice after writers stop. For cutover, pause intake, record checkpoints and open orders, deploy the compatible adapter, drain the same journal and recheck differences before resuming.
