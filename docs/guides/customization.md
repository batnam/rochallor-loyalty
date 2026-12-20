# Customize a bank deployment

Choose the smallest supported change that expresses the business rule. Confirm who owns the setting, what evidence changes and how the team will undo it before rollout. Use a lab profile and synthetic customer for the first run.

## Choose where to make the change

For a bank-specific algorithm, [compare the two SDKs](bank-sdks.md), [write and test a grocery classifier](bank-module.md), then [approve and roll it back](bank-module-rollout.md).

| Request | Change here | Release and recovery |
|---|---|---|
| Award 1 point per 1,000 VND, apply a daily limit or prioritize a benefit | Policy Studio, DSL v2 | Simulate, save a draft, request activation and approve independently. Restore earlier behavior through a successor. |
| Require a minimum retention period or forbid cap restoration | Earning's `bank.policy` settings | Deploy the approved configuration. Check affected active rules and mandatory dates before restoring settings. |
| Change the identity format, zone, channels or payout mode | Bank profile plus the actual connector and identity provider | Validate and render the profile. Existing deployments may need data migration. Preserve identity bindings and order lookup. |
| Add a Program, tier or qualifying metric | Reviewed Core Flyway migration and matching deployment settings | Rehearse against a database copy and check existing members. Use an explicit data repair or forward migration if needed. |
| Add an offer or change its price | Admin reward catalogue | Pause, revise and approve the new price. Existing orders retain their quotes. |
| Bring in a score or balance known at purchase time | Authorized Observation source | Grant the fields and Programs, verify freshness and units, then reference the fact in a rule. |
| Change a bank's native event or payout protocol | Adapter and Bank Integration SDK | Preserve the Loyalty contract. Run the adapter kit, replay and reconciliation checks. |
| Release a merchant classification algorithm independently | Bank Module SDK and approved module grant | Separate package review, Program access and policy activation. Retire or revoke deliberately. |
| Change a voucher decision or settlement job | [Versioned workflows and SDK handlers](workflow-engine.md#change-a-workflow) | Rehearse existing orders, decline, expiry and duplicate handling before switching new orders. |
| Coordinate checker work with a BPM | Workflow route and provider adapter | Observe first, then coordinate. A paused route preserves the owner of existing requests. |

## Recipe 1. Cap a card benefit at 75 points a day

**Business requirement** — Each 1,000 VND of eligible card spend earns one point on both balances. Each customer can earn at most 75 points per bank day from this policy. A second purchase may consume the remainder.

Continue in the [first transaction](first-transaction.md) Bash session. The variable `POLICY` contains the policy that awarded 50 points for 50,000 VND. The following commands run simulations only. Existing grants and production caps stay unchanged.

```bash
CANDIDATE=$(jq -c '. + {window:"DAY",limit:75}' <<<"$POLICY")
SAMPLES=$(cat <<'JSON'
[
  {"subject":"A","day":"2026-03-10","facts":{"amount":50000,"currency":"VND"}},
  {"subject":"A","day":"2026-03-10","facts":{"amount":50000,"currency":"VND"}},
  {"subject":"A","day":"2026-03-10","facts":{"amount":50000,"currency":"VND"}},
  {"subject":"A","day":"2026-03-11","facts":{"amount":50000,"currency":"VND"}},
  {"subject":"B","day":"2026-03-10","facts":{"amount":50000,"currency":"VND"}},
  {"subject":"B","day":"2026-03-10","facts":{"amount":50000,"currency":"USD"}}
]
JSON
)
guide_simulate() {
  jq -n --argjson policy "$1" --argjson samples "$SAMPLES" \
    '{policy:$policy,samples:$samples}' |
    curl -fsS "$ADMIN/programs/1/policies/simulate?$MAKER" \
      -H 'Content-Type: application/json' --data-binary @- |
    jq '{totalQualifying,totalRedeemable,missing,awards:(.samples | map(.grants.base // 0))}'
}
guide_simulate "$POLICY"
guide_simulate "$CANDIDATE"
```

On base Compose, with no tighter source cap, compare the two reports.

| Sample | Original | Candidate | Explanation |
|---|---:|---:|---|
| A, first purchase | 50 | 50 | Full grant fits |
| A, second purchase | 50 | 25 | Only 25 remain that day |
| A, third purchase | 50 | 0 | Daily limit reached |
| A, next day | 50 | 50 | A new daily bucket |
| B, same first day | 50 | 50 | Separate customer |
| B, USD | 0 | 0 | Currency condition excludes the purchase |
| **Total per balance** | **250** | **175** | **75 fewer points per balance** |

Expect `missing=0`. If the second grant disappears instead of earning 25, check whether you applied an individual benefit `cap` instead of the shared policy `limit`. If the first grant is unexpectedly small, inspect the source cap and bank or campaign ceiling. A fresh simulation has independent usage counters. For historical impact, choose complete windows and include the applicable `campaignId`.

### Take the change through review

1. In Studio load the active version for the correct Program and `CARD_SPEND`. Preserve stable benefit keys, group names, fact definitions and currency conditions. Inspect the JSON before saving.
2. Set `window` to `DAY` and `limit` to `75`. Compare the samples above and history across a period boundary. Check `previousRedeemable`, `totalRedeemable`, `affectedMembers` and `missing`. Investigate unresolved records before treating a projection as a forecast.
3. For the existing v2 policy, keep `previousRuleId` pointing to the latest release. Choose a later effective time with an explicit offset. An API client can form the successor with the command below. This only prints the candidate.

```bash
jq --argjson previous "$RULE" '. + {previousRuleId:$previous}' <<<"$CANDIDATE"
```

4. Use the [rule release procedure](operator.md#release-a-rule-safely). Compare a purchase just before the boundary with one exactly at it. Verify replay of the original event retains its original grant. Verify usage continues across revisions. A switch of window type needs an explicitly approved reset.
5. To restore earlier business behavior, create another successor from the earlier content, referencing the latest active rule. Compare usage and release it through the same approval process. Leave prior decisions and ledger rows intact.

### Common variants

| Change | How to express it | Check |
|---|---|---|
| Redeemable points only | Set the benefit's `balance` to `REDEEMABLE` | A 50,000 VND purchase adds 50 redeemable and 0 qualifying points. |
| Competing promotions | Put candidates in one `BEST_OF` group with the same balance type | Verify the highest payable amount after caps, including ties. |
| Overlapping conditions in a fixed order | Use `PRIORITY` with unique numeric priorities | Test a purchase that matches two conditions. The lower number wins. |
| Split a scarce cap among benefits | Use `split=PROPORTIONAL` with the [worked allocation](../dsl/business-policies.md#sample-policy) | Three equal candidates share 100 as 34, 33 and 33. |
| Give capacity back after refunds | Set `restoreCap=true` only where allowed by deployment settings | Verify the amount actually recovered, duplicate refund handling and original-period usage. |

## Recipe 2. Restrict an external score to one Program

An external score can qualify a bonus independently of a base benefit. Establish a source contract before editing the rule. Define who supplies the score, which customers it covers, how long it is valid and which evidence reference support can use.

**Maintainer step.** Merge this fragment into Earning's Spring settings. It is separate from the bank profile schema. Inject `SCORE_FEED_KEY` into Earning and the authorized connector only. Preserve existing settings when merging. Check the resolved configuration in an isolated deployment.

```yaml
bank:
  policy:
    sources:
      scores:
        programs: [1]
        fields:
          rating: NUMBER
        require-reference: true
        service-key: ${SCORE_FEED_KEY}
        timeout-millis: 1500
```

**Connector step.** Call the internal Earning service over the trusted service connection. The example is a template for an already mapped customer. Substitute the real test mapping and an observation timestamp no later than the purchase. A dimensionless rating has an empty units map. For currency amounts declare the unit in both the source and fact.

```http
POST /programs/1/policies/facts/scores HTTP/1.1
X-Service-Key: <connector-service-key>
Content-Type: application/json

{"customerId":90001,"observedAt":"2026-03-10T01:59:30Z","fields":{"rating":82},"reference":"score-sample-17","units":{}}
```

**Policy author step.** For a purchase at `02:00:00Z` the sample score is 30 seconds old. Define the fact in `facts` and reference it only from a separate bonus group. This is a complete candidate for the configured source. The bare lab has no `scores` grant.

```json
{
  "dslVersion": 2,
  "earnSource": "CARD_SPEND",
  "eligibleWhen": "amount > 0 && currency == 'VND'",
  "facts": [
    {"name":"score","version":1,"type":"NUMBER","source":"scores","field":"rating","maxAgeSeconds":900}
  ],
  "groups": {"regular":"STACK","bonus":"STACK"},
  "benefits": [
    {"key":"base","group":"regular","priority":0,"when":"true","points":"amount / 1000","balance":"BOTH"},
    {"key":"extra","group":"bonus","priority":1,"when":"score >= 80","points":"30","balance":"BOTH"}
  ]
}
```

**Verification.** In Studio, use the following sample array with the configured policy. Each subject represents a different customer. This checks the formula. Exercise the connector separately to verify permissions and the observation time.

```json
[
  {"subject":"A","facts":{"amount":50000,"currency":"VND","score":82}},
  {"subject":"B","facts":{"amount":50000,"currency":"VND","score":79}},
  {"subject":"C","facts":{"amount":50000,"currency":"VND"}}
]
```

With no competing caps, expect 80, 50 and 50 points respectively, a total of 180 in each balance and `missing=1`. C's independent base benefit can post while the bonus waits. A shared cap can hold both groups.

Send the same valid Observation twice. Both submissions should return 200. Removing a required reference should yield 400. Submitting to an ungranted Program should yield 403. Test the exact 900-second boundary, 901 seconds, a future time and a wrong field type. Invalid evidence must never qualify the bonus.

On retry, Earning reuses valid saved evidence, then looks for the latest eligible local Observation if needed. A late delivery must still have a valid observation time. Historical simulation only reads local evidence. Before removing a source, inspect waiting decisions and [upgrade dependent facts](../dsl/business-policies.md#upgrade-a-shared-fact). Preserve earlier evidence for support.

## Recipe 3. Prepare a Program or tier change

1. Record the numeric Program ID, unique code, currency, effective date, terms version, business zone and approved tier schedule. Use the [profile schema](../deployments/profile.schema.json). A bank has one deployment and can have several Programs.
2. Review Core's `src/main/resources/db/migration/` under `src/loyalty-core/`. The seeded example uses `ROLLING_12_MONTHS`, a 24-month default expiry and tier thresholds of 0, 50,000 and 200,000. Check any tier-specific expiry override and earning multiplier. A profile alone does not create the necessary rows.
3. Prepare a new reviewed Flyway migration in the owning service. Check `program`, `tier` and any pinned `deployment_program` values. Keep existing IDs and terms history stable. Do not edit a migration already applied to customer data. Review Earning source caps, Redemption offers and Campaign ownership for the new Program.
4. Run the [multi-Program rehearsal](../deployments/README.md#run-the-isolated-bank-labs). Check separate consent, thresholds just below and at each boundary, exact expiry dates in the bank zone, return after opt-out, late purchase and refund. Compare an existing member before and after migration.
5. Open enrollment only after checking the app terms, authorized Program list, rates and reward catalogue. A failed migration or unexplained balance change is a reason to pause enrollment and reconcile.

## Recipe 4. Decide whether an extension needs code

| Problem | Starting point | Test before release |
|---|---|---|
| The bank has native transaction states or a file format | `adapters/java-reference`, `adapters/ingress.py` and [adapter guide](integration.md) | A pending card maps to no earning event. A settled card maps once. Replaying the journal preserves identifiers. |
| Two payment types map to one source | Bridge `bridge.payment.payment-type-to-earn-source` and the preserved `paymentType` fact | The default routes `P2P_TRANSFER` and `QR_PAYMENT` to `FUND_TRANSFER`. Test both included and excluded types. |
| A new external channel is genuinely required | Update the ingress schema, Bridge validation and mapping, SDK fixtures and event catalogue together | Test old clients, invalid input, DLQ routing and replay before enabling a producer. |
| A bank needs a separately versioned card classifier | [Bank Module SDK](https://github.com/batnam/rochallor-loyalty/blob/main/sdk/bank-module-sdk/README.md) | Verify input MCC, output codes, package digest, grant scope, runner failure and revocation. |
| An approval process needs external coordination | [Workflow modes and limits](../supporting-artifacts/extension-lab.md) | Compare OFF and OBSERVE, then exercise COORDINATE with a real verified wait. Test interruption, owner recovery and PAUSED intake. |

The module lab supports a single `classify(i32) -> i32` merchant classifier. Test four-digit MCC strings at the policy boundary. Package approval, per-Program access and activation are independent controls. A workflow coordinator tracks work. Core verifies the decision and the owning service's receipt.

### Run focused checks after a change

Run only the commands relevant to the files you changed. Java tests use Gradle wrappers and some integration tests need Docker. The browser fixture needs Chrome, Node.js and `playwright-core`.

```bash
(cd src/loyalty-earning && ./gradlew test)
(cd src/loyalty-core && ./gradlew test)
(cd src/loyalty-admin-bff && ./gradlew test)
npm install --no-save --prefix "${TMPDIR:-/tmp}/loyalty-ui" playwright-core
NODE_PATH="${TMPDIR:-/tmp}/loyalty-ui/node_modules" node e2e/policy_studio_previews.cjs
```

For service changes, add a regression case in the owning service and run the relevant [isolated E2E suite](maintainer.md). Record the exact revision, inputs, expected balances, actual receipts, authorization denials, replay result and rollback owner. Rebuild packaged SDK contracts when their source definitions change.
