# Operate a loyalty Program

Use this guide for a shift handover, a release or a customer case. For a first practice run, complete [one purchase and a replay](first-transaction.md). The [operator reference](../USER-GUIDE.md) covers each feature and its request fields. The [Admin contract](../openapi/loyalty-admin-bff.yaml) defines the available operations.

## Pick the right interface

| Task | Who acts | Where to start |
|---|---|---|
| Check a purchase | A scoped reader or campaign manager | Policy Studio decision lookup, then the scoped ledger with an authorized reader |
| Change a rule or reward | `loyalty-campaign-manager` | Save a draft, simulate the policy or verify the offer, then request activation |
| Correct a balance | `loyalty-cs-maker` | Investigate first, then create an `ADJUSTMENT` for the verified difference |
| Review another person's change | `loyalty-cs-checker` | Approval queue and the underlying resource revision |
| Investigate a velocity alert | `loyalty-fraud-ops` | `GET /fraud/alerts` and the associated member history, subject to granted access |
| Manage module grants or workflow routes | `loyalty-admin` within the assigned Program | [Extension runbook](../supporting-artifacts/extension-lab.md) |
| Enroll, inspect personal activity or redeem | The verified customer | [Mobile BFF](../openapi/loyalty-mobile-bff.yaml) |

Policy Studio is the working rule editor. The other BEP screens in the reference illustrate a possible bank portal. Use the corresponding API through the bank's authenticated tools if your portal lacks a screen.

**Before opening a case**, record the bank environment, Program ID, business date and time zone, and a case reference. Collect the event ID for earning, request ID for approval, or redemption and Bank order IDs for payment. A customer's external reference, Core customer ID, Program member ID and payout account are different identifiers. Do not attach tokens, proof values, full account numbers or raw customer records to tickets.

## Start the shift

In a protected environment, set `ADMIN` to the bank's Admin BFF base URL with the gateway prefix, `PROGRAM` to the assigned numeric Program ID and `TOKEN` to a short-lived employee bearer from your approved session. Use an authorized workstation with shell tracing disabled. The commands below read selected fields. Repeat for each Program you own.

```bash
curl -fsS -H "Authorization: Bearer $TOKEN" "$ADMIN/programs/$PROGRAM/policies/pending" |
  jq '{pending,oldestSeconds,warning}'
curl -fsS -H "Authorization: Bearer $TOKEN" "$ADMIN/programs/$PROGRAM/policies/limit-changes" | jq .
for state in PENDING APPLYING REVIEW; do
  curl -fsS -H "Authorization: Bearer $TOKEN" "$ADMIN/approval-requests?status=$state" |
    jq --argjson p "$PROGRAM" '[.[] | select(.payload.programId==$p) |
      {requestId,type,status,createdAt}]'
done
```

1. Compare the oldest item and total with the previous shift. A partial award can leave one open decision even after its current delivery succeeds. Include unresolved source events and provider exceptions in your handover. They have separate queues.
2. Review incoming mandatory caps before the effective time. Compare current usage with the new ceiling. A member who already exceeded the new ceiling has zero remaining capacity.
3. Assign a named owner to each `REVIEW` case. For long-running `APPLYING` requests, locate the owner's receipt before repeating a decision. Alert maintainers if the same backlog grows across Programs.
4. Capture the opening counts and the time of the last successful reconciliation. A healthy service probe alone cannot establish settlement.

## A customer reports missing points

### Practice on the disposable lab

Run this block **only** in the Bash session from [the first transaction](first-transaction.md), before shutting it down. The local compatibility fixture allows customer lookup. Protected mode denies this global lookup. Obtain the scoped member ID from the bank's authorized customer-service process instead.

```bash
MEMBER=$(jq -n --arg customer "$CUSTOMER" '{source:"RETAIL",externalId:$customer}' |
  curl -fsS "$ADMIN/v2/members/lookup?$CHECKER" \
    -H 'Content-Type: application/json' --data-binary @- |
  jq -er 'if length==1 then .[0].memberId else error("Expected one lab membership") end')
curl -fsS "$ADMIN/programs/1/policies/decisions?$MAKER&eventId=$EVENT" |
  jq '{ruleId,eventId,state,result,qualifying,redeemable,deliveryPending}'
curl -fsS "$ADMIN/members/$MEMBER/programs/1/ledger?$CHECKER" |
  jq '.items | map({entryId,entryType,sourceRef,qualifyingDelta,redeemableDelta})'
```

The lookup returns member IDs without Program IDs. Stop if there is more than one match. This example assumes a fresh single-Program lab. Find the `Earned` entry for the purchase. Before a refund it contributes +50 to both balances. Its `sourceRef` includes the original event ID. Mobile shows the customer's transaction history. The scoped Admin ledger also exposes the source reference needed for support.

### Investigate a protected case

Set `EVENT` and `MEMBER` from the case. A scoped `loyalty-readonly` session can inspect the decision and ledger. Use `--data-urlencode` for IDs containing reserved characters.

```bash
curl -fsSG -H "Authorization: Bearer $TOKEN" \
  --data-urlencode "eventId=$EVENT" "$ADMIN/programs/$PROGRAM/policies/decisions" |
  jq '{eventId,ruleId,epoch,period,state,deliveryPending,result,qualifying,redeemable,evidenceMissing}'
curl -fsS -H "Authorization: Bearer $TOKEN" \
  "$ADMIN/members/$MEMBER/programs/$PROGRAM/ledger" |
  jq '{items:[.items[]|{entryId,sourceRef,entryType,redeemableDelta,qualifyingDelta}],nextCursor}'
```

Follow `nextCursor` by passing it as the next `cursor` until it is null or you locate the transaction. Keep the Program and member fixed. Multiple benefits can produce several entries for the same event.

| Finding | What to do | Evidence for closure |
|---|---|---|
| No decision, HTTP 404 | Confirm the correct Program, original time, enrollment at purchase and source. A v1 posting can have no v2 decision. Ask Integration to check settlement, accepted event ID and dead-letter queue. | Core's no-target receipt, a Program's zero-grant receipt or the actual ledger entries |
| `WAITING_FACTS` | Inspect the waiting groups and authorized Observation reference. Request evidence valid at purchase time. Check the module grant if applicable. | Decision progresses after evidence arrives, or the owner accepts the documented hold |
| `WAITING_CLOSE` | Check the bank's local period end and `closeAfterHours`. | Scheduled close and the resulting decision |
| `REVIEW_LATE` or `OUTSIDE_WINDOW` | Check the original timestamp and permitted late window. Simulate the potential difference before requesting any adjustment. | Reviewed disposition and any approved compensating entry |
| `deliveryPending=true` | Have maintainers check Core and delivery retries. The final calculated total can already be visible. | Confirmed Core receipt and matching ledger entries |
| `APPLIED`, zero points | Check currency, qualifying conditions, competing groups, caps and member status. | Rule ID, period and the reason the member did not qualify |
| Credit smaller than expected | Compare split, source cap, previous usage, reversals, expired cohorts and reservations. Separate redeemable and qualifying balances. | Reconciled deltas for the original grant and each later movement |
| Same purchase in two Programs | Compare the frozen targets and per-Program source references. Each eligible Program may award separately. | One reconciled grant set per eligible Program |

For a worked example, see [50 points followed by 30](../dsl/business-policies.md#read-a-partially-delivered-award). Never create a second purchase to clear a missing-credit case.

## Release a rule safely

1. Load the right Program in Policy Studio. Record source, current rule, version, effective interval and campaign. Check whether the change affects a shared fact or a cap used by existing customers.
2. Create a draft. Test a typical purchase, threshold values on both sides, a missing fact and an exhausted cap. Compare historical results over a complete cap period. Explain any material change in points, members or missing data to the checker.
3. Save the reviewed version. Submit with `expectedVersion` and one stable `Idempotency-Key`. The response is an approval record. HTTP 202 can also return a previous submission. Record the request ID and read its status.
4. An independent checker compares the Program, maker, target ID, revision, activation time, rule diff, affected population and evidence. A fact-upgrade approval changes drafts. Activating the resulting rule is a separate request.
5. After approval, read the rule and confirm its status and interval. Inspect the first eligible event after the boundary and a late event from before it. A held or rejected release must leave the previous rule available under its existing terms.

| Request status | Next action |
|---|---|
| `PENDING` | Another authorized person approves or rejects the exact revision. |
| `APPLYING` | The original checker can retry the same decision with the original proof and request ID. Check the owning service's receipt. |
| `APPLIED` | Verify `appliedRef` and the actual target or adjustment. Do not submit another request. |
| `REJECTED` | Record the reason. Any revised proposal needs a new submission. |
| `REVIEW` | Compare owner, version, proof binding and recorded result. Escalate mismatches before any new economic change. |

Use the [approval request examples](../USER-GUIDE.md#3-the-approval-workflow-how-economic-changes-get-applied) for exact commands. A workflow task reaching its end does not establish that Core applied the change.

## Handle adjustments, offers and customer orders

**Adjustment.** First reconcile the original receipt, ledger, refunds and outstanding requests. Calculate the difference on each balance separately. For a previously approved 50-point redeemable credit where only 30 posted and all automated work is complete, the difference is `+20` redeemable and `0` qualifying. The maker submits one `ADJUSTMENT` with the scoped member, Program, deltas and case reason. A checker confirms it. Record `appliedRef` and verify one `Adjusted` entry. Use a new approved compensating entry for an incorrect adjustment. Never edit ledger rows.

**Reward.** Review type, inventory, fulfillment parameters, customer eligibility and `pointCost`. Activate a draft through `REWARD_CHANGE`. For a price change, pause the active offer using `status=DRAFT` and the current `rewardRevision` as `expectedVersion`, then approve the new revision. Confirm the revised quote on Mobile. Preserve the accepted price for existing orders. See [reward operations](../USER-GUIDE.md#7-configuring-rewards).

**Campaign and draw.** Check the Program, entry budget, entry window, drawing time, prize and selection strategy. Review the live campaign before opening entries. After the scheduled draw, look up recorded winners by drawing ID. Escalate a missing result to Campaign Operations. Preserve the drawing ID and selection evidence. See [campaign procedures](../USER-GUIDE.md#9-configuring-campaigns-drawings).

**Customer is waiting for a partner voucher.** Keep the redemption ID and original request key. Check the order and hold first. The [Engine runbook](workflow-engine.md) explains how a maintainer can check the linked instance and settlement job. A delayed worker can leave a valid order in `FULFILLING`. A confirmed delivery after release belongs in the late-voucher queue. Never request a second voucher to clear the wait.

**Customer sees points on hold.** Locate the order before acting. Ask Payments to reconcile the original Bank order ID, reservation, provider reference and independent statement. Missing evidence or a timeout leaves the outcome uncertain. Preserve the hold. Reissuing payment or releasing points can pay twice. For a late voucher, consult the provider using the original reference and authorized lookup if supported. [Integration recovery](integration.md) explains how to correlate both sides.

## End the shift

Record opening and closing counts, oldest unresolved age, open case IDs, disabled routes, owner and next check time. Hand over unresolved payments, retained partial grants, activation receipts and any missing evidence separately. Document the statement cutoff and whether the second reconciliation agrees. Redact the record before sharing it.
