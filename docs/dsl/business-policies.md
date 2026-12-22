# Business policies and Policy Studio

Earning supports [v1 decision tables](../supporting-artifacts/sample-dsl-library.md) and typed v2 policies. Core owns membership eligibility, the points ledger, refunds and expiry. Redemption checks reward eligibility. Campaign owns entry budgets. Each bank has an isolated environment. All lab examples use synthetic data.

**If a customer buys on December 18, enrolls on December 19 and the bank delivers the purchase on December 19, how many points do they earn?** With the default bank profiles the answer is **zero**. The purchase time (`occurredAt`) determines eligibility. An exception needs both a bank allowance and an approved policy effective for that Program at purchase time. The compatibility stack uses one Program and current membership. Enable `earning.event-time-targets=true` as in the [bank profiles](../deployments/README.md) for historical membership and independent Program targets.

## Use the editor

For a command-line walkthrough, [run your first transaction](../guides/first-transaction.md). The interface is currently localized. The English action names below include the HTML IDs of the corresponding controls.

1. Open `/policy-studio/index.html` on Admin BFF through the employee gateway. For embedded use, host the BEP frame on the same origin. The gateway must supply an employee identity and Program access. Keep bearer tokens in the current page session. Never place one in a URL or configuration file.
2. Pick a Program (`#program`), load versions (`#load`) and choose the source (`#source`). Review any new limits and overdue queue warnings. The table and JSON editor share a draft.
3. Switch to the JSON editor (`#code`) and paste the policy below. Bridge has normalized `amount` into currency units. A 10,000 VND purchase produces three candidate awards of 100 points, sharing a 100-point limit.
4. Run a simulation (`#simulate`) with one sample, then two for the same subject and day. Compare the result before saving. In history mode, inspect affected members, points, estimated value, individual differences and missing data.
5. Set an effective start in browser local time or leave it blank for activation on approval. Save a new draft (`#save`) and request approval (`#submit`). An independent checker reviews the revision and supplies BEP proof. After activation, look up a purchase by event ID (`#lookup`).

Editing the policy, samples, interval or module selection clears related results. Rerun the preview. Late successes and failures from superseded requests cannot replace current results. Switching the Program or token resets the session.

### Use a bank module in the lab

To create your own module, [build two versions](../guides/bank-module.md) and [compare the results in Studio](../guides/bank-module-rollout.md). The grocery exercise uses `GROCERY`. The bundled merchant example below uses `LOCAL`.

Follow the [extension lab](../supporting-artifacts/extension-lab.md) to build a package. Open the module panel (`#packages`) and submit the generated JSON. A checker reviews the code, read permissions, tests and digest. An administrator grants the specific Program access.

Select `CARD_SPEND`, choose the classifier (`#module`) and try `moduleGroup == 'LOCAL'`. Studio pins `id`, `version` and `digest`. For the `merchant` v1 sample, pass `mcc` as a four-digit string. Code `5411` returns `LOCAL` and `PARTNER`. Code `7011` returns `OTHER` and `REGULAR`. Compare two granted versions on up to 100 identical samples before submitting a rule.

For `APPLYING`, the original checker retries using the original proof. Inspect the coordinator, waiting step and warnings through the workflow control (`#flow`). Look up the event to see its saved classification, package and evidence. Escalate missing evidence or a grant revoked during a pending case. Pre-enrollment purchases follow the same eligibility rules.

| Action or signal | Effect and operator response |
|---|---|
| `GRANTED` | Only granted versions appear in the Program catalogue. |
| `RETIRE` | Blocks new references. Existing references may still execute. |
| `REVOKE` | Stops execution for that Program. Inspect pending decisions and rules before changing access. |
| `MODULE_UNAVAILABLE` | Restore the runner and monitor retry of the original event. |
| `review=true` | Preserve evidence and investigate. Check `module.digest` and `blockedReason` in the decision response. Revocation preserves saved results. |

### Sample policy

The [v2 schema](schema/earning-policy-v2.schema.json) checks structure. Earning also validates types, names, limits, conflicts, effective dates and approval evidence. Retain v1 examples to reproduce older tables.

```json
{
  "dslVersion": 2,
  "earnSource": "CARD_SPEND",
  "eligibleWhen": "amount > 0 && currency == 'VND'",
  "facts": [
    {"name": "basePoints", "version": 1, "type": "NUMBER", "expression": "amount / 100"}
  ],
  "window": "DAY",
  "limit": 100,
  "split": "PROPORTIONAL",
  "groups": {"offers": "STACK"},
  "benefits": [
    {"key": "base", "group": "offers", "priority": 0, "when": "true", "points": "basePoints", "balance": "BOTH", "proportional": true},
    {"key": "card", "group": "offers", "priority": 1, "when": "true", "points": "basePoints", "balance": "BOTH", "proportional": true},
    {"key": "bonus", "group": "offers", "priority": 2, "when": "true", "points": "basePoints", "balance": "BOTH", "proportional": true}
  ]
}
```

### Simulation input

```json
[
  {"subject": "A", "day": "2026-12-19", "facts": {"amount": 10000, "currency": "VND"}},
  {"subject": "A", "day": "2026-12-19", "facts": {"amount": 10000, "currency": "VND"}}
]
```

With at least 100 points left under the source cap, the first sample earns `base=34`, `card=33` and `bonus=33`. The second earns zero. Each balance totals 100. With just 15 available points, each benefit receives five. Each independent simulation starts with fresh counters.

## Facts and expressions

- Define facts in dependency order. Give each a unique name, positive integer version and type `NUMBER`, `BOOLEAN` or `TEXT`. A policy allows up to 64 facts, 64 groups and 64 benefits. Expressions allow 2,048 characters and a default of 128 tokens, configurable up to 256.
- Built-ins include `amount`, `currency`, `tier`, `multiplier`, `membershipHours`, `merchantCategory`, `mcc`, `paymentType`, `termMonths`, `dayOfWeek`, `hour`, `channel`, `country` and `merchantId`. Monday is day 1 and Sunday day 7 in the bank's time zone. Live evaluation and simulation of v1 history derive `hour` and `dayOfWeek` from `occurredAt`. Membership facts remain unknown without historical evidence.
- Arithmetic uses decimals. Supported operators are `+`, `-`, `*`, `/`, `==`, `!=`, `<`, `<=`, `>`, `>=`, `!`, `&&`, `||` and parentheses. Use single quotes for strings. Type errors fail validation. Missing inputs or division by zero may yield `UNKNOWN` and hold the affected group.
- Set each `balance` to `QUALIFYING`, `REDEEMABLE` or `BOTH`. Points round down. Negative awards are rejected. The entire grant must fit its individual `cap`. `maxUses` limits frequency. Lower priority numbers run first and must be unique. Keep benefit keys stable across revisions to carry usage forward.

| Group mode | Use it when |
|---|---|
| `STACK` | All eligible benefits add together. |
| `BEST_OF` | Choose the highest payable award after caps. Candidates must target the same balance type. |
| `PRIORITY` | Conditions can overlap. The first eligible candidate wins. |
| `EXCLUSIVE` | At most one condition can hold. Earning checks each pair before release and at runtime. For example, `amount < 10` and `amount >= 10` are disjoint. Including 10 on both sides, or a condition the engine cannot prove disjoint, can trigger `EXCLUSIVE_CONFLICT`. |

`split` allocates a shared cap by priority or proportional largest remainder. A benefit's `proportional` flag controls recovery on partial refunds. Configure these independently.

### Units and currencies

`membershipHours` and `hour` use hours. `termMonths` uses months. Earning rejects `amount + membershipHours`. Older unitless v2 policies can use `amount / 100`. Once `amountCurrency` or `unit` is declared, award expressions must yield a constant, a dimensionless ratio (`SCALAR`) or `POINT`. Add, subtract and compare only compatible quantities. Dividing quantities of the same unit yields a scalar. Do not multiply two quantities that both have units.

For example, set `amountCurrency` to `VND`. Read a numeric fact `balance` from `scores.funds` in VND. Define `average` as `(balance + amount) / 2` and `price` as `100`, both in VND. The formula `average / price` yields 150 points for a 10,000 VND balance and a 20,000 VND purchase. A different currency earns zero. A missing currency holds the decision.

## Configure bank policy limits

Apply this example to **Earning's Spring configuration**. Keep it separate from the deployment compiler's `profile.json`. Inject service credentials from the secret store. Limit each connector to its authorized fields and Programs.

```yaml
bank:
  policy:
    bank:
      lookback-hours: 48
      rejoin-hours: 0
      max-tokens: 160
      late-hours: 72
    programs:
      1:
        lookback-hours: 24
        min-history-days: 90
        locked-fields:
          restoreCap: "false"
        single-approval-members: 100
        single-approval-points: 10000
        single-approval-amount: 50000
    campaigns:
      80:
        max-points: 5000
        mandatory-from: "2027-01-01T00:00:00Z"
    valuation:
      currency: VND
      amount-per-point: 5
    sources:
      scores:
        programs: [1]
        fields:
          rating: NUMBER
          funds: NUMBER
        units:
          funds: VND
        service-key: ${SCORE_FEED_KEY}
        timeout-millis: 1500
earning:
  event-time-targets: true
  recovery:
    batch-size: 20
    retry-seconds: 60
    warning-count: 500
    warning-hours: 24
```

A narrower scope can only restrict permissions. With `campaignId`, Earning applies campaign constraints and carries the association to the successor. It checks `max-points` for new drafts and again at release. `mandatory-from` also applies the new limit to purchases from that instant on existing releases. If usage is 6,000 and the limit falls from 10,000 to 5,000, remaining capacity is zero. Record the deployed settings with each release.

`locked-fields` pins resolved scalar values by path, including `benefits.0.balance`. Bank, Program and campaign scopes support locks. Locking `lookbackHours` to `"0"` on P2 prevents a child campaign from enabling pre-enrollment awards. Verify both draft creation and release.

`historyDays` sets a decision retention floor of 30 to 36,500 days. Cover lookback, rejoin, close and late-arrival windows. Where the draft omits a value, the highest applicable `min-history-days` applies. The decision API returns `retainUntil`. PostgreSQL protects covered records against deletion and shortening. Without any configured floor, the decision has no separate hold. Expiration does not delete data automatically. Define separate source, backup, ledger and purge policies.

### External Observations

For stricter sources, set `bank.policy.sources.<source>.require-reference=true`. Use a `reference` of up to 64 letters, digits, underscores or hyphens, and a `units` map by field. Keep customer identifiers out of references. Eligibility includes both endpoints of `[occurredAt - maxAgeSeconds, occurredAt]`. Older evidence without a reference becomes ineligible when references are required.

On retry and in historical simulations, Earning keeps a saved Observation if its fact definition, current Program permission, type, unit and reference still match. Otherwise it selects the latest eligible Observation in the purchase window. A dependent group waits if no eligible value exists.

Historical simulation reads the local store only. Late arrivals can change a projection. An original decision awaiting evidence or delivery still contributes to `missing`. Simulation leaves the original decision, evidence and ledger entries intact.

Add an entry like this to `facts`.

```json
{"name": "score", "version": 1, "type": "NUMBER", "source": "scores", "field": "rating", "maxAgeSeconds": 900}
```

The connector calls Earning at `POST /programs/1/policies/facts/scores` with `X-Service-Key`, `customerId`, `observedAt` and `fields`. A mapped Core customer ID can be negative. A repeat for the same source, Program, customer and observation time must carry the same content and units. Earning records units on receipt. Historical values missing a newly required unit or using a different unit cannot supply an award.

With `url` configured, Earning can fetch evidence via GET with `programId`, `customerId`, `at` and the source key before locking capacity. The maximum timeout is 5,000 ms. The example accepts evidence observed at purchase or up to 900 seconds earlier, even when received later. Use an adapter for Kafka or file feeds.

### Upgrade a shared fact

Open the shared fact panel (`#shared`), find a name and version, then choose up to 100 policies in the same Program with the same previous definition. Preserve name and type, increase the version and save a 30-day preview (`#previewUpgrade`). Any change to the replacement or selected policies requires another preview. Submission (`#sendUpgrade`) becomes available only for the current selection.

Only the maker can submit the plan. A stale selected revision invalidates the batch. Approval updates drafts or creates successors for active policies. Activation requires a separate release decision. Unselected policies keep the prior definition.

## Award and recovery rules

| Situation | Behavior |
|---|---|
| First enrollment | `lookbackHours=0` by default. An approved exception checks the customer, purchase and enrollment times against the frozen target set. A customer who misses the window receives zero. |
| Rejoining | `rejoinHours=0` excludes the opted-out interval. `waitingHours` can delay eligibility. Use `POST /v2/me/programs/{programId}/opt-out` to leave. Core locks the membership, processes expiry and recalculates the tier on rejoin. After `CLOSED`, identity reverification and explicit opt-in are required. Member ID and `LIFE` usage persist. |
| Rate selection | Use the purchase-time version by default. `enrollmentRate=true` selects the enrollment-time version for the exception. The cap period remains tied to purchase time. |
| Missing membership history | Core may return `HISTORY_UNKNOWN` with `includeGaps=true`. Hold that target while others proceed. |
| Multiple Programs | Retain the frozen target set. Skip confirmed Programs. Resend saved final requests, including zero grants, without another history lookup or cap charge. Use `no-targets` only for an entirely ineligible set. |
| Missing facts | `WAITING_FACTS` holds dependent groups. Shared or source caps keep competing benefits together. Independent groups can post early. A supplement must preserve every settled grant. |
| Cap windows | `DAY`, `MONTH` and `LIFE`. Arrival order is the default. Usage carries forward unless a checker approves `reset=true`. A window type change requires a reset. Source counters move to `cap_history`. Resolve `CAP_HISTORY_UNKNOWN` before replay. |
| Closing a period | `closeAfterHours>0` holds `WAITING_CLOSE` until after day or month end and processes events by purchase time. Simulate a correction for `REVIEW_LATE` within `lateHours`. Later events are `OUTSIDE_WINDOW`. Corrections require approved adjustments. |
| Shadow comparison | `shadow=true` records `SHADOW` or `SHADOW_ERROR` while active v1 rules continue posting. Projections use source capacity before the current v1 grant and leave real usage unchanged. A stale comparison records an error while v1 continues. |
| Refund and shortfall | Core uses actual grants. Defaults allow negative balances and retain cap usage. `floorRedeemable` excludes held points from recoverable funds. `floorQualifying` protects qualifying points. Inspect `GET /reconciliation/recovery-shortfalls`. |
| Return capacity | With `restoreCap=true`, store the original terms. Core publishes `loyalty.ledger.cap_released.v1` for actual recovery. Earning deduplicates by event ID. Refunds affect posted partial grants immediately. Core reconciles later grants within their posting transaction. |
| Expiry | `expiryMonths` ranges from 1 to 1,200 for new cohorts. The default comes from the Program and tier. Protect held points and use a separate conversion for existing cohorts. |

### Read a partially delivered award

One group earns 50 points. A second group needs evidence for another 30. The decision lookup and historical `previousRedeemable` use the saved final evaluation when available. Before that, both use the last confirmed partial, or zero.

| Stage | Displayed redeemable points | `deliveryPending` | Queue items for this purchase |
|---|---:|---|---:|
| First 50 sent, awaiting Core | 0 | `true` | 1 |
| Core confirmed 50, evidence still missing | 50 | `false` | 1 |
| Final 80 prepared, awaiting Core | 80 | `true` | 1 |
| Core confirmed the final request | 80 | `false` | 0 |

Use the Core receipt and ledger to establish what was actually posted. A late acknowledgement of 50 cannot reopen the final decision. Earning stages one aggregate `PointsEarned` event when Core confirms the nonempty final request.

## Approvals, schedules and reconciliation

The Admin BFF prefix for this table is `/programs/{programId}/policies`. See [Admin OpenAPI](../openapi/loyalty-admin-bff.yaml), [Earning](../openapi/internal/loyalty-earning.yaml) and [Core](../openapi/internal/loyalty-core.yaml).

| API | Use |
|---|---|
| `POST /simulate` | Submit `policy` and up to 1,000 `samples` or up to 10,000 historical rows from `from` inclusive to `to` exclusive. Include `campaignId` when applicable. |
| `GET /decisions?eventId=…` | Revision, period, state, benefits, totals and delivery flag. Raw facts stay in Earning. |
| `GET /pending` | Count waiting, closing and late-review decisions plus pending final requests. Warnings use count or age. Check unresolved source events separately. |
| `GET /limit-changes` | Affected releases, new limits and mandatory start time if present. |
| `GET /dependencies?fact=…&version=…` | Dependencies, revisions and states. |
| `POST /upgrades`, `GET /upgrades/{id}`, `POST /upgrades/{id}/submit` | Save, inspect and submit a `FACT_UPGRADE` plan. Supply `previousVersion`, `replacement` and `rules` with `ruleId` and `version`. |

- Create a rule at `POST /programs/{programId}/rules` with `earnSourceId`, `dslJson` and optional `campaignId`, `effectiveFrom` and `effectiveTo`. Activate via `PATCH /rules/{ruleId}` with `status=ACTIVE`, the reviewed `expectedVersion` and a unique `Idempotency-Key` per submission.
- Retry a lost response with the same maker, key, rule and version. HTTP 202 can return a closed case. Read `status`. Investigate the original request on `SUBMISSION_CONFLICT`. A new proposal after rejection needs a new key.
- Core verifies the checker at `POST /approval-requests/{requestId}/confirm`. One approval level is supported. Unsupported thresholds or missing evidence block completion. Inspect Earning's receipt before resubmitting a case in `REVIEW`.
- A successor references `previousRuleId` and starts later for the same Program and source. V2 includes the start and excludes the end. Send an explicit offset at daylight-saving transitions. V1 includes its last day. To return to v1, verify the v1 rules first and activate a shadow successor. To restore an earlier v2 policy, copy its content into a successor referencing the latest release.
- History simulations initialize isolated counters for the selected interval. Choose complete periods where possible. Results exclude usage outside that interval and return up to 100 samples and 100 changes. `affectedPoints` adds the larger absolute balance change per event. `affectedAmount` multiplies absolute redeemable changes by the configured point value. This excludes FX, liability buyback and individual reward costs.
- To shorten an existing cohort's lifetime, propose `POST /programs/{programId}/expiry-conversions` with `cohortId`, `months` and `graceDays`. Check the remainder and old and proposed expiry before approval. The notice service submits a `receipt` at `POST /programs/{programId}/expiry-conversions/{requestId}/notice` on Core with its own `X-Service-Key` (`bank.expiry.notice-key`). Grace starts in bank calendar days from receipt. Use the later of proposed expiry and grace end. Keep the original ledger and provide a real notice provider for rollout.
- The identity service sends `customerId` and `receipt` to Core via `POST /members/reverification` using `bank.identity.reverification-key`. Evidence predating the latest closure is insufficient. Configure both service keys separately. Both routes are closed by default.
- Recovery accepts batches of 1–200 and intervals of 5–3,600 seconds. Preserve source events and evidence. Reconcile the source, Program targets, grants, caps and independent statement before acting on a discrepancy. Simulation alone cannot justify a balance correction.

## Reward quotes

Read `pointCost` and `rewardRevision` from `GET /v2/me/programs/{programId}/rewards` and return the accepted revision on `POST /v2/redemptions`. Omission is supported only for the original v1 price. For `409 QUOTE_CHANGED` reload the offer and obtain consent again. After a lost response, retain the original order key.

To pause and reprice an active reward, use `PATCH /rewards/{id}` with `status=DRAFT`, the current `expectedVersion` and optional `pointCost`. Each pause creates a revision. Reactivation needs approval. Accepted orders keep their original price during callback and recovery.

## Bank acceptance

Validate Program scope, maker/checker separation, service identity, provider evidence, retention, failure recovery and sustained load. The [extension lab](../supporting-artifacts/extension-lab.md) exercised a Bank Module SDK card classifier, a Rochallor decision wait and simulated BPM. Multi-level approval, automatic connector deployment, live bank BPM and arbitrary bank code remain outside that verified scope.
