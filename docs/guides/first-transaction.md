# Run your first points transaction

**Goal** — Enroll a test customer, award 50 redeemable points and 50 qualifying points for a 50,000 VND card purchase, then replay the purchase. You should see one earned entry and two balances of 50.

Use **base Compose** on an isolated development host. It seeds one Program, `RDB_REWARDS` with ID `1`. This lab uses synthetic employees and customer headers. It has no IAM, Payment Hub or voucher simulator. For a protected environment, follow [Connect a bank](integration.md). For a full payment test, use the [maintainer guide](maintainer.md).

## 1. Start a clean project

Use Bash, Docker with Compose v2, `curl` and `jq`. Start at the repository root, where `src/`, `docs/` and `e2e/` reside. Run the examples in order in **one Bash session**. Stop at the first unexpected result. The first build downloads images and Gradle dependencies.

```bash
docker compose version
jq --version
export LAB="loyalty-guide-$(date -u +%Y%m%d%H%M%S)"
echo "$LAB"
docker compose -p "$LAB" -f src/docker-compose.yml up -d --build
```

Save the project name printed by `echo`. Each project has its own networks and database volumes. Compose pulls the released Engine image and verifies three workflow definitions. The host ports are shared. Check `docker ps` if ports 5432, 29092, 8081–8085, 8090 or 8091 are occupied. Use a separate test host or stop your own conflicting lab. Base Compose publishes ports and uses development credentials. Keep it off shared networks.

```bash
set -o pipefail
ADMIN=http://127.0.0.1:8091
MOBILE=http://127.0.0.1:8090
MAKER='userId=guide-maker&roles=loyalty-campaign-manager'
CHECKER='userId=guide-checker&roles=loyalty-cs-checker'
RUN=$(date -u +%Y%m%d%H%M%S)
CUSTOMER="guide-$RUN"
EVENT="purchase-$RUN"
for port in 8081 8082 8083 8084 8085 8090 8091; do
  printf '%s ' "$port"
  curl -fsS "http://127.0.0.1:$port/actuator/health" | jq -er '.status'
done
```

Wait for **seven `UP` responses**. Repeat just the `for` loop during startup. If a service stays down, use `docker compose -p "$LAB" -f src/docker-compose.yml ps` and the [diagnostic steps](maintainer.md).

## 2. Simulate before making a change

In the v2 rule below, a positive VND card purchase earns one point in both balances per 1,000 VND. The preview uses isolated counters.

```bash
SOURCE_ID=$(curl -fsS "$ADMIN/programs/1/earn-sources?$MAKER" |
  jq -er '.[] | select(.earnSourceCode=="CARD_SPEND") | .earnSourceId')
curl -fsS "$ADMIN/programs/1/rules?$MAKER" | jq 'length'
POLICY=$(cat <<'JSON'
{
  "dslVersion":2, "earnSource":"CARD_SPEND",
  "eligibleWhen":"amount > 0 && currency == 'VND'",
  "groups":{"regular":"STACK"},
  "benefits":[{"key":"base","group":"regular","priority":0,
    "when":"true","points":"amount / 1000","balance":"BOTH","proportional":true}]
}
JSON
)
jq -n --argjson p "$POLICY" \
  '{policy:$p,samples:[{subject:"A",facts:{amount:50000,currency:"VND"}}]}' |
  curl -fsS "$ADMIN/programs/1/policies/simulate?$MAKER" \
    -H 'Content-Type: application/json' --data-binary @- |
  jq '{evaluated,totalQualifying,totalRedeemable,missing}'
```

A fresh lab has `0` rules. If you see existing rules, check the project before creating another. Expect `evaluated=1`, `totalQualifying=50`, `totalRedeemable=50` and `missing=0`. To try a negative case, change VND to USD **in the sample only**. Both totals should be zero.

## 3. Create and approve a draft

The maker creates a draft, reads the assigned ID and saves its version for review.

```bash
DRAFT=$(jq -n --argjson id "$SOURCE_ID" --argjson p "$POLICY" \
  '{earnSourceId:$id,dslJson:$p}' |
  curl -fsS "$ADMIN/programs/1/rules?$MAKER" \
    -H 'Content-Type: application/json' --data-binary @-)
echo "$DRAFT" | jq '{ruleId,version,status,dslJson}'
RULE=$(echo "$DRAFT" | jq -er '.ruleId')
VERSION=$(echo "$DRAFT" | jq -er '.version')
KEY="guide-$RUN-$RULE-$VERSION"
```

Check `status=DRAFT` and the formula. The next command requests activation and returns HTTP 202. If the response is lost, repeat that request with the same key, maker, rule and version. Do not create a second draft.

```bash
REQUEST=$(jq -n --argjson v "$VERSION" '{status:"ACTIVE",expectedVersion:$v}' |
  curl -fsS -X PATCH "$ADMIN/rules/$RULE?$MAKER" \
    -H "Idempotency-Key: $KEY" -H 'Content-Type: application/json' --data-binary @-)
echo "$REQUEST" | jq '{requestId,type,status}'
RID=$(echo "$REQUEST" | jq -er '.requestId')
curl -fsS "$ADMIN/approval-requests?$CHECKER&status=PENDING" |
  jq --argjson id "$RID" '.[] | select(.requestId==$id)'
```

As the checker, verify `type=RULE_ACTIVATION`, the maker, Program, rule ID and revision against the draft. Approve only your lab's `PENDING` request. This example uses synthetic evidence. A protected bank environment requires proof from the bank.

```bash
jq -n --arg proof "LAB-$RUN-$RID" '{decision:"APPROVED",bepApprovalRef:$proof}' |
  curl -fsS "$ADMIN/approval-requests/$RID/confirm?$CHECKER" \
    -H 'Content-Type: application/json' --data-binary @- |
  jq '{status,appliedRef}'
curl -fsS "$ADMIN/programs/1/rules?$MAKER" |
  jq --argjson id "$RULE" '.[] | select(.ruleId==$id) | {ruleId,status,version}'
```

Expect `status=APPLIED` with `appliedRef` equal to `RULE`. Confirm the rule itself is `ACTIVE`. For `APPLYING` or `REVIEW`, use the [operator guide](operator.md) before proceeding.

The base stack observes this approval through Rochallor Engine. Confirm the
latest request reaches `MATCHED` with `APPLIED` in Core. Observation runs asynchronously.
If the request stays queued, check the [workflow runbook](workflow-engine.md) before retrying.

```bash
docker compose -p "$LAB" -f src/docker-compose.yml exec -T postgres \
  psql -U loyalty -d loyalty_core -c "SELECT request_id, state, status AS approval
  FROM rule_workflow JOIN approval_request ON request_id=approval_request_id
  ORDER BY request_id DESC LIMIT 1"
```

## 4. Enroll a customer and read the opening balance

Mobile v2 identifies the customer by the pair `RETAIL` and `CUSTOMER`. Reuse the exact strings in the Kafka event. Send the terms version in the opt-in body. The fixture accepts version 1.

```bash
IDENTITY=(-H 'X-Identity-Source: RETAIL' -H "X-External-Customer-Id: $CUSTOMER")
curl -fsS "$MOBILE/v2/me/programs/1/opt-in" "${IDENTITY[@]}" \
  -H 'Content-Type: application/json' -d '{"tcsVersion":1}' |
  jq '{programCode,optInStatus,redeemableBalance}'
guide_balance() {
  curl -fsS "$MOBILE/v2/me/programs/1/balance" "${IDENTITY[@]}" |
    jq '{qualifyingBalance,redeemableBalance}'
}
guide_balance
```

Expect an active membership in `RDB_REWARDS` and two zero balances. Leave `customerId` and `memberId` out of the v2 body.

## 5. Publish a settled purchase

An adapter normally publishes this event. Here the Kafka console producer in the broker container takes its place. Bridge normalizes the purchase, Earning calculates the award and Core posts it. Create the timestamp **after** enrollment and activation. The short pause avoids rounding the timestamp down to the second before activation.

```bash
sleep 1
PURCHASE=$(jq -cn --arg customer "$CUSTOMER" --arg id "$EVENT" \
  --arg at "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
  '{schemaVersion:2,source:"RETAIL",externalId:$customer,channel:"card_spend",
    event:{eventId:$id,occurredAt:$at,amountMinor:50000,currency:"VND",mcc:"5411"}}')
guide_publish() {
  printf 'source:guide,traceparent:00-0123456789abcdef0123456789abcdef-0123456789abcdef-01\t%s\t%s\n' \
    "$CUSTOMER" "$1" |
    docker compose -p "$LAB" -f src/docker-compose.yml exec -T kafka \
      /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:9092 \
      --topic loyalty.ingress.v2 --property parse.headers=true --property parse.key=true
}
guide_publish "$PURCHASE"
```

The two tab characters separate headers, partition key and JSON. The fixed trace header illustrates one transaction. A real adapter propagates the originating trace. Kafka acknowledgement precedes asynchronous processing.

```bash
for attempt in $(seq 1 30); do
  BALANCE=$(guide_balance)
  if echo "$BALANCE" | jq -e '.redeemableBalance==50 and .qualifyingBalance==50' >/dev/null; then
    break
  fi
  sleep 2
done
echo "$BALANCE"
curl -fsS "$ADMIN/programs/1/policies/decisions?$MAKER&eventId=$EVENT" |
  jq '{eventId,ruleId,state,qualifying,redeemable,deliveryPending}'
```

Check for **50 in each balance** and a decision for the same event ID and rule ID with `state=APPLIED` and `deliveryPending=false`. If the balances are still zero after about a minute, save `EVENT` and follow the checks below.

## 6. Verify replay without a second credit

```bash
guide_transactions() {
  curl -fsS "$MOBILE/v2/me/programs/1/transactions" "${IDENTITY[@]}" |
    jq '.items | map({entryId,entryType,qualifyingDelta,redeemableDelta})'
}
guide_transactions
guide_publish "$PURCHASE"
sleep 5
guide_balance
guide_transactions
```

On this fresh customer the transaction list should contain **one `Earned` entry** with the same `entryId` and deltas of 50 before and after replay. Repeat the two read commands once the consumer has caught up. Preserve the entire `PURCHASE` including its time. A new event ID would describe a different purchase.

| Symptom | First check |
|---|---|
| Studio loads but reports 401 | Bare Compose serves the page. Its API calls need employee context. Use the lab commands above or a [protected gateway](integration.md). |
| No v2 decision | Check Program, event ID, source and external ID, activation time, topic and `loyalty.ingress.v2.dlq`. |
| `deliveryPending=true` | Check Core health and Earning's pending queue. Allow the saved request to retry. |
| More than 50 points | Check the initial volume, customer, active rules and original event ID. Use the scoped Admin ledger to investigate individual grant references. |

## 7. Stop the lab

Leave it running to try the [customization exercises](customization.md) or [refund example](integration.md). When done, check the value of `LAB` against step 1.

```bash
docker compose -p "$LAB" -f src/docker-compose.yml down
```

This keeps the application and Engine PostgreSQL volumes. The sample Kafka service has no named persistent volume. To pause and resume the same containers, use `stop` and `start`. For another clean run, free the ports and use a new project name.
