# Approve, test and roll back a bank module

Start with the [two grocery packages](bank-module.md). You will grant v1 to Program 1, approve a 23-point rule, compare v2, switch versions and roll back. The example uses **Bank B, synthetic data, one new member and no competing card rule**. It was exercised with the seven services, a private runner, test IAM, Chrome and Kafka. It is a lab example. A bank pilot still requires operational and security review.

## Prepare the environment

Use a protected lab with employee identity, Program scope and approval proofs. Open `/policy-studio/index.html` through Admin BFF in the Bank Employee Portal (BEP). The English steps below include control IDs so you can find the controls in a localized interface. Keep credentials in the current session.

**Base Compose alone is insufficient.** Its employee query parameters cannot supply the verified Program scope that the module endpoints require. If you only have a checkout, you can complete the [offline build](bank-module.md) and run the [automated extension lab](../supporting-artifacts/extension-lab.md#running-the-experiment). That harness exercises the bundled `merchant` sample, then removes its project. Use a separate persistent test deployment for the manual `grocery` exercise.

| Maintainer check | Expected configuration |
|---|---|
| Identity | Earning's `bank.id` is `bank-b`. The package author matches the maker's authenticated subject. Each employee has Program 1 access. |
| Internal access | Admin BFF and Earning share `bank.modules.key`. Earning's separate `bank.modules.runner-key` matches `RUNNER_KEY` on the private runner. |
| Execution | Earning's `bank.modules.runner` points to the private base URL, for example `http://module-runner:8080`. Only Earning needs access. Keep this endpoint off the public gateway. |
| Ingress | The `RETAIL` external ID is the same UUID used at enrollment. The settled USD event contains the original `event.mcc` as text. |
| Timing | Enable event-time targets for the profile. Check the bank clock, browser time zone and effective start before sending an event. |

See [lab settings and execution limits](../supporting-artifacts/extension-lab.md#bank-module-sdk-010) and [bank profiles](../deployments/README.md). Use distinct secret references. Never put service keys into package JSON.

## 1. Approve the package and grant access

```mermaid
flowchart TD
    A["Maker submits package"] --> B["SUBMITTED"]
    B -->|Checker approves| C["APPROVED"]
    C -->|Administrator grants Program access| D["GRANTED"]
    D --> E["Maker saves a rule referencing this version"]
    E --> F["Independent checker approves rule activation"]
    F --> G["Eligible purchases use the rule"]
    D -->|Retire| H["Existing rules can finish"]
    D -->|Revoke| I["Execution blocked for this Program"]
    H -->|Revoke| I
```

Use a separate session for each role. Each person selects Program 1 (`#program`) and opens the package panel (`#packages`).

1. **Maker** (`loyalty-campaign-manager`). Paste the whole `v1/package.json` into `#package` and submit with `#register`. Inspect the record with `#inspect` and select `grocery · v1` in `#inspection`. Expect `SUBMITTED`, `tested=4` and the digest printed by the offline verifier.
2. **Checker** (`loyalty-cs-checker`). Reload the record. Read the WAT alongside the submitted outputs and tests, compare bank, maker, digest and `permissions=["mcc"]`. Select `APPROVE` in `#moduleAction`, enter a reason code such as `CHECKED_CODES` in `#reason` and confirm with `#reviewModule`. Expect `APPROVED`.
3. **Administrator** (`loyalty-admin`). Inspect the exact version in the intended Program. Use `GRANT` with a reason such as `PROGRAM_APPROVED`. Expect `GRANTED`. Check the history for all three actors. The maker cannot approve or grant their own submission.

Refresh the catalogue with `#load`. Only granted versions appear in the classifier selector. Repeat the submission, review and grant for each additional Program. A grant by itself awards no points.

## 2. Simulate the rule

As the maker, start a new `CARD_SPEND` rule. Open the JSON editor (`#code`) and paste **`v1/policy.json`**. This smaller file contains the versioned reference and a benefit called `basket`. Its condition reads `moduleGroup == 'GROCERY'`. `BOTH` credits qualifying and redeemable balances. `LIFE` keeps one 50-point limit across purchases for this member.

Choose sample mode (`#mode`). Paste this array into `#samples` and run `#simulate`.

```json
[
  {"subject":"A","facts":{"mcc":"5411"}},
  {"subject":"A","facts":{"mcc":"5499"}},
  {"subject":"A","facts":{"mcc":"7011"}}
]
```

Inspect `#result`. Expect three samples, **23 qualifying and 23 redeemable points in total**, with no missing data. Only the first row earns a grant. Check `modules` for the v1 digest, group and reason. Each preview uses isolated counters. The member's actual balances stay unchanged.

## 3. Activate the rule

1. Confirm the Program and source. Leave the start time (`#start`) empty for activation on approval in this lab. A scheduled start uses the browser's local time. Verify the resulting UTC instant.
2. Save a new draft (`#save`). Record its ID and revision. Submit it (`#submit`) and record the pending request ID. If the response is lost, retry the same submission in the same tab to reuse the idempotency key.
3. In an independent checker session, load the queue (`#requests`). Select the request (`#request`). In `#detail`, compare the maker, Program, rule ID, revision, effective start, digest, points and cap to the review.
4. Enter the bank-issued proof for that exact request in `#approval` and confirm with `#approve`. Check `APPLIED` and the active rule. For `APPLYING` or `REVIEW`, follow [operator recovery](operator.md). Do not create a duplicate request.

## Check an actual purchase

Enroll a new Bank B lab member through Mobile and check both opening balances are zero. Wait until both enrollment and the rule are effective. Use the member's own external ID and a fresh purchase time. The shell below generates the first synthetic envelope with Bash and `jq`. Replace the example UUID if your test member uses a different one.

```bash
CUSTOMER=cc7983d4-7ae6-4622-9ed9-28d6bf6c28c1
EVENT="grocery-$(date -u +%Y%m%d%H%M%S)-1"
jq -cn --arg id "$EVENT" --arg customer "$CUSTOMER" \
  --arg at "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
  '{schemaVersion:2,source:"RETAIL",externalId:$customer,channel:"card_spend",
    event:{eventId:$id,occurredAt:$at,amountMinor:100000,currency:"USD",mcc:"5411"}}' \
  > purchase.json
```

Publish the contents of `purchase.json` to `loyalty.ingress.v2` with the external ID as the key, provider and trace headers, and broker acknowledgement. Use the lab's configured producer. The [first transaction](first-transaction.md#5-publish-a-settled-purchase) illustrates the console producer for a local broker. Check your own project and topic first. The reference [HTTP card mapper](bank-sdks.md#follow-a-card-purchase) omits the MCC.

Look up the event ID in `#event` with `#lookup`. Wait for `APPLIED` and `deliveryPending=false`. Match the rule ID, module version, digest and `GROCERY / SUPERMARKET` to the package. Verify the ledger credit and both Mobile balances. An approved package or a successful simulation alone does not prove a credit.

### Expected results in transaction order

Run rows 1–2, perform the upgrade below, then run rows 3–6. Give each new purchase a different ID and a fresh timestamp. For replay, reuse the entire original envelope.

| Step | Event | Module result | Credit to each balance | Each balance |
|---|---|---|---:|---:|
| 1 | v1, `5411` | GROCERY / SUPERMARKET | 23 | 23 |
| 2 | v1, `5499` | OTHER / OUTSIDE_LIST | 0 | 23 |
| 3 | v2, `5499` | GROCERY / SPECIALTY | 23 | 46 |
| 4 | v2, `5411` | GROCERY / SUPERMARKET | 4 | 50 |
| 5 | v2, `7011` | OTHER / OUTSIDE_LIST | 0 | 50 |
| 6 | Replay step 1 unchanged | Original v1 decision | 0 additional | 50 |

Step 4 proves the successor carried forward the consumed limit. Step 6 proves the previously settled ID does not create another movement.

## 4. Upgrade from v1 to v2

1. Repeat the package checks with `v2/package.json`. Keep v1 granted while evaluating the change. Confirm both versions are selectable in the same Program.
2. Load the active rule (`#versions`). Leave v1 as the baseline, select v2 in `#compareModule` and compare (`#compare`) using the same three samples. Check `#comparison`. The changes in order should be **0, +23, 0**. Only `5499` moves to `GROCERY / SPECIALTY`. Preview totals start with fresh capacity.
3. Select the active rule again, switch its classifier (`#module`) to v2 and inspect the JSON. Verify `previousRuleId` equals the active rule ID and the new module reference matches `v2/policy.json`. Preserve the predecessor field when copying a template. Leave `reset` absent or false to carry forward usage.
4. Simulate again. Save a successor, obtain a new approval and record the effective instant. Complete rows 3–6. For late arrivals, compare `occurredAt` against the cutover. With event-time evaluation a purchase before the change still uses the earlier revision.

## 5. Roll back without losing evidence

For a routine rollback, keep a known good version granted. Select the current active rule, replace its classifier with v1, verify `previousRuleId` points to the current v2 rule and keep the existing cap. Simulate, save and obtain independent approval. After the new start, a new `5499` event must show **v1, OTHER / OUTSIDE_LIST**. Check the saved classification because a zero credit also occurs at the cap. The existing member stays at 50.

Inspect `rules`, `pending` and `warnings` in the v2 record. Choose an action with a reason and confirm it in the same Program.

| Situation | Action | What to check afterwards |
|---|---|---|
| Routine retirement | `RETIRE` on the old granted version | It disappears from new selections. Existing rules can still evaluate it for earlier purchases. |
| Unsafe version | `REVOKE` immediately for the affected Program | Execution stops. Inspect blocked cases, preserve prior decisions and review other Programs separately. |
| Previous good version was retired or revoked | Build a fresh version from the reviewed source | Submit, review and grant it, then approve a successor rule. There is no re-enable action for a revoked grant. |

A rollback changes future evaluation. Preserve existing grants and receipts. Investigate any incorrect prior awards through the bank's [adjustment and reconciliation process](operator.md).

## Troubleshoot by symptom

| Symptom | Check first |
|---|---|
| Empty module list or HTTP 403 | Verify employee scope, Program grant, bank ID, author, role and the Admin BFF to Earning key. |
| `MODULE_CONFLICT` | Inspect the existing digest, version and state. Reuse the original package for a retry. Give changed content a new version. |
| `MODULE_INVALID` or failed verification | Run the offline verifier. Check output indexes, input permissions, export signature, test coverage, size and execution limits. |
| `MISSING_MCC` | Inspect `event.mcc` before publishing. Use four digits in a string. Follow the bank's correction procedure for an already received event. |
| `MODULE_UNAVAILABLE` or `WAITING_FACTS` | Check runner availability, keys, latency and the original decision. Independent awards can settle. Allow recovery to retry the held groups. |
| `review=true` or revoked version | Record the blocked reason and original digest. Escalate for review. Avoid resending the purchase with a new event ID. |

Use the [extension verification cases](../supporting-artifacts/extension-verification.md#module-cases) for additional outage, revocation, late-delivery and replay checks. Their bundled `merchant` classifier uses different labels from this custom example.
