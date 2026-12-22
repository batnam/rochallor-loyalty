# Rochallor Loyalty Platform user guide

## Choose your starting point

For a map of the services, data and business flows, start with [How Rochallor Loyalty works](architecture.md).

| Your role | Start here | What you should be able to verify |
|---|---|---|
| First-time user | [Run your first transaction](guides/first-transaction.md) | A purchase earns 50 points once, including after a replay. |
| Operator, customer service or checker | [Operate a Program](guides/operator.md) | Identify the owner of a pending case, reconcile the ledger and approve a reviewed change. |
| Maintainer or deployment engineer | [Deploy and recover services](guides/maintainer.md) | Render the intended bank profile, inspect service health and migrations, and investigate interrupted delivery. |
| Integration engineer | [Connect a bank](guides/integration.md) | Map a bank customer and a settled purchase, then confirm a partial refund and check the external payment contract. |
| Product configurator or extension developer | [Customize a deployment](guides/customization.md) | Choose the correct configuration layer, prove the effect of a change and prepare a rollback. |
| Bank developer or module reviewer | [Choose an SDK](guides/bank-sdks.md), [build a classifier](guides/bank-module.md) and [test a rollout](guides/bank-module-rollout.md) | Verify the classifier, inspect an award and roll back a version while preserving the member’s limit. |

### How the examples fit together

1. In a fresh base lab, follow the first transaction through the approval queue and ledger. Keep that Bash session open.
2. Run the operator's read-only lookup and the customization exercise. Simulations preserve the original credit.
3. Run the integration guide's refund exercise. A refund of 20,000 VND on the original 50,000 VND purchase reduces each balance from 50 to 30. Replay the refund to check that it applies once.
4. Stop the lab before launching the E2E suite on the same host ports. Choose the [bank profile lab](deployments/README.md) to test event-time enrollment, multiple Programs or IAM.

### Select the correct environment

| Environment | Identity | Appropriate use |
|---|---|---|
| Base Compose | Synthetic employees via query parameters, local customer fixtures | Learn the APIs and trace points in a private lab. |
| Managed E2E or bank simulation | Test users, synthetic transactions, provider simulators and optional IAM controls | Exercise payment, recovery and deployment scenarios. The harness owns and resets its data. |
| Protected bank environment | Verified employee or customer context and bank-issued proofs | Use approved gateway addresses, Program scope and the bank's operating procedures. Omit fixture identity parameters. |

## Operator reference

Use Admin BFF for employee operations in the Bank Employee Portal (BEP) and Mobile BFF for customer actions. The gateway prefixes and numeric IDs below are examples. Replace them with the approved URLs and returned IDs from your own session. [Policy Studio](dsl/business-policies.md) is a working editor. The other screen drawings illustrate proposed portal and mobile layouts. Check the [API catalogue](supporting-artifacts/api-catalogue.md) for implemented routes and [service architecture](c4/level-2-containers.md) for ownership.

---

## Table of contents

1. [Core concepts (read this first)](#1-core-concepts-read-this-first)
2. [Access, roles & authentication](#2-access-roles-authentication)
3. [The approval workflow (how economic changes get applied)](#3-the-approval-workflow-how-economic-changes-get-applied)
4. [Standing up a new Program (end-to-end)](#4-standing-up-a-new-program-end-to-end)
5. [Configuring the Tier ladder](#5-configuring-the-tier-ladder)
6. [Configuring Earning — Earn Sources & Rules (the DSL)](#6-configuring-earning-earn-sources-rules-the-dsl)
7. [Configuring Rewards](#7-configuring-rewards)
8. [Redemption — how members spend points](#8-redemption-how-members-spend-points)
9. [Configuring Campaigns & Drawings](#9-configuring-campaigns-drawings)
10. [Member servicing — lookup, ledger, manual adjustments](#10-member-servicing-lookup-ledger-manual-adjustments)
11. [Terms & Conditions versioning](#11-terms-conditions-versioning)
12. [Point expiry](#12-point-expiry)
13. [Fraud alerts (Fraud Ops)](#13-fraud-alerts-fraud-ops)
14. [Audit & governance](#14-audit-governance)
15. [Quick reference](#15-quick-reference)

---

## 1. Core concepts (read this first)

Five nouns explain the whole platform. (Full definitions live in [`CONTEXT.md`](domain-context.md).)

| Concept | One-line meaning | You configure it in |
|---|---|---|
| **Program** | Each scheme has independent consent, earning rules, tier ladder, rewards and balances. Bank deployments can enable several programs. | Profile and migration (§4) |
| **Member** | A Customer who opted into a Program. One Member per `{customerId, programId}`. | Mobile app / opt-in (§4.4) |
| **Point** | The integer unit of value. Two balances per member: **Redeemable** (spendable) and **Qualifying** (drives tier). | Earned/spent automatically |
| **Tier** | A ranked level (Bronze/Silver/Gold) reached when Qualifying Balance crosses a threshold. | Tier ladder (§5) |
| **Reward** | A catalogue item a member exchanges points for. | Rewards (§7) |

Two flows move points:

- **Earning** — a real-world event (card spend, bill payment, term deposit…) arrives, the **Rule Engine**
  evaluates the Program's **Earning Rules**, and writes `Earned` ledger entries. You author the rules (§6).
- **Redemption** — a member spends points on a Reward via a **two-phase** reserve → commit flow (§8).

And one time-bounded overlay:

- **Campaign** — a date-bounded promotion *within* a Program (e.g. "Dining Double Points May"), optionally
  with a **Drawing** (sweepstakes) (§9).

**Economic changes.** Adjustments, rule and reward activation, shared fact upgrades and
cohort expiry changes require an independent checker. Tier changes require a Core migration.
To reprice an active reward, pause it and submit the new revision for approval (§7.4).

**How the concepts fit together:**


```mermaid
flowchart TB
    n_cust["Customer<br/>(bank account holder)"]
    n_prog["Program<br/>(scheme: rules + tiers + rewards)"]
    n_mem["Member<br/>(= Customer opted into a Program)"]
    n_ledger["Point Ledger<br/>(append-only, Redeemable + Qualifying)"]
    n_tier["Tier<br/>(Bronze / Silver / Gold)"]
    n_rules["Earning Rules<br/>(DSL)"]
    n_rewards["Reward catalogue"]
    n_camp["Campaign + Drawing"]
    n_earn["EARNING<br/>event → Rule Engine → Earned"]
    n_redeem["REDEMPTION<br/>reserve → commit (Redeemed)"]
    n_cust -->|"opt-in (accept T&Cs)"| n_mem
    n_prog -->|"defines roster"| n_mem
    n_mem -->|"owns"| n_ledger
    n_ledger -->|"Qualifying balance<br/>crosses threshold"| n_tier
    n_prog -.->|"you configure"| n_rules
    n_prog -.->|"you configure"| n_rewards
    n_prog -.->|"you configure"| n_camp
    n_rules -->|"drive"| n_earn
    n_earn -->|"writes Earned (Redeemable &<br/>Qualifying)"| n_ledger
    n_mem -->|"spends on a Reward"| n_redeem
    n_rewards -->|"priced in points"| n_redeem
    n_redeem -->|"writes Redeemed"| n_ledger
    n_camp -->|"bonus points (linked rule)"| n_earn
    n_camp -->|"sweepstakes entry"| n_redeem
```

---

## 2. Access, roles & authentication

In a deployment with bank IAM enabled, Admin verifies the employee bearer through the bank context service. It derives the operator, roles and permitted programs from the result. Never send `userId` or `roles` query parameters with a bearer. In the isolated local fixture without IAM those parameters supply the test identity. The fixture must stay private.

| Role | Can do |
|---|---|
| `loyalty-readonly` | Permitted reads within the assigned scope. |
| `loyalty-cs-maker` | Read the scoped ledger and request adjustments. |
| `loyalty-cs-checker` | Read permitted records and confirm or reject another operator’s request. |
| `loyalty-campaign-manager` | Author earning rules, rewards, campaigns, drawings (create/dry-run/transition). |
| `loyalty-fraud-ops` | View fraud alerts. |
| `loyalty-admin` | Passes role checks within the granted programs. Manages module access and workflow routes. Maker/checker separation still applies. |

Missing or invalid credentials return `401`. Missing roles, forbidden identity overrides and out-of-scope requests return `403`. With IAM, global member search, external lookup, unscoped member detail and the global reward-type list also return `403`. Use the program-scoped ledger and reward catalogue.

Open `/policy-studio/index.html` through the employee gateway or the protected BEP lab. A bare development stack serves the page but needs the fixture identity on every API call. The [browser harness](https://github.com/batnam/rochallor-loyalty/blob/main/e2e/policy_studio.cjs) injects a read-only identity for local tests.

### Conventions used in every example

The examples assume IAM is enabled unless marked as compatibility examples. Use IDs returned in your session in place of the sample IDs. Export the tokens for each actor from the bank session. Keep them out of logs and shell history. For a repeatable synthetic session see [the control cases](https://github.com/batnam/rochallor-loyalty/blob/main/e2e/control_cases.py).

```bash
# Run once per shell session.
export ADMIN="https://api.rdb.example/api/loyalty/admin"    # Admin BFF base URL (BEP operators)
export MOBILE="https://api.rdb.example/api/loyalty/mobile"  # Mobile BFF base URL (customer actions)
# TOKEN, CHECKER_TOKEN and CUSTOMER_TOKEN belong to different sessions.
```

Send the employee bearer in the `Authorization` header. Set the content type to JSON when writing.

```bash
# Read the reviewed version before requesting activation (§6.5).
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/programs/1/rules" | \
  jq '.[] | select(.ruleId == 31) | {ruleId, version, status}'
```

| Token | Meaning |
|---|---|
| `$ADMIN` / `$MOBILE` | Admin BFF (`/api/loyalty/admin`) / Mobile BFF (`/api/loyalty/mobile`) base URL |
| `$TOKEN` | Employee bearer for the intended role |
| `-X POST` / `-d '{...}'` | HTTP method / JSON request body |
| `# → ...` | a **comment** showing the expected response — not part of the command |

The bank’s credential format is provider-specific. The lab uses opaque tokens. Set `IDENTITY_SOURCE` and `EXTERNAL_ID` to the customer identity in the verified context before using a mobile example.

**BEP screen — Loyalty Admin shell** (role-gated left nav; the Program selector sits in the top bar of
every screen; greyed items need a role you don't hold):


```mermaid
flowchart TD
    S0["BEP · Loyalty Admin / RDB_REWARDS"]
    S0 --> S1["Verify employee and Program grants"]
    S1 --> S2["Select an authorized section"]
    S2 --> S3["Members or approvals"]
    S3 --> S4["Earning rules, rewards or campaigns"]
    S4 --> S5["Fraud alerts"]
```

> **Program scope.** Access to program A grants no rights to program B. This applies even to a user with `loyalty-admin`. When a resource has no program in its route, Admin resolves its owner or denies access. Global member lookup, member detail and reward-type listing return 403 in protected mode.

---

## 3. The approval workflow (how economic changes get applied)

The bank routes work to the checker. Core records the maker and checks that the checker is a different authorized person. With IAM enabled, a proof must match the actors, decision, request, program, payload and target revision where applicable.

| State | Operator action |
|---|---|
| `PENDING` | A different employee checks the request and submits a decision. |
| `APPLYING` | Check the queue after a lost response. Retry with the same request ID, checker and proof. Core checks the owner’s activation receipt. |
| `APPLIED` | Verify the adjustment or activation once. Replaying the same decision must leave it unchanged. |
| `REJECTED` | No change was applied. |
| `REVIEW` | Investigate the target version and the owner’s receipt before issuing another request. |

**What requires approval** (the `type` you raise):

| `type` | Used for | What "apply" does |
|---|---|---|
| `ADJUSTMENT` | Manual goodwill / correction credit or debit | Writes an `Adjusted` ledger entry (§10.3) |
| `RULE_ACTIVATION` | Turning an Earning Rule **ACTIVE** | Activates the rule (§6.5) |
| `REWARD_CHANGE` | Activating a draft reward | Activates the approved revision (§7.4) |
| `FACT_UPGRADE` | Submitting a reviewed fact upgrade | Updates the selected drafts together. Each release still needs activation. |
| `EXPIRY_CHANGE` | Proposing an earlier expiry for one cohort | Authorizes the change subject to notice and grace (§12). |

**Review a late account closure.** Query `GET /approval-requests?status=REVIEW&type=CLOSURE_REVIEW`. Match `payload.earnedEntryId` to the member's original award and check refunds and expiry. Core leaves the balance unchanged. For a correction, a CS maker submits an `ADJUSTMENT` with the same member and program, a reason, the proposed deltas and `payload.closureReviewId` set to the review's `requestId`. An independent checker decides the adjustment. Approval closes the review. Rejection leaves it open. If Core reports `STALE_CLOSURE_REVIEW`, reject the outdated proposal and recheck the award. A later refund that overlaps a prior correction is flagged as `CLOSURE_ADJUSTMENT`.

**Raise an adjustment.** With IAM enabled this is the only type accepted by direct `POST /approval-requests`. For a draft rule or reward use the PATCH routes in §§6–7. Other direct request types return 403 under IAM. The compatibility fixture also accepts direct activation requests.

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X POST "$ADMIN/approval-requests" -d '{
  "type": "ADJUSTMENT",
  "payload": { "memberId": 42, "programId": 1,
               "qualifyingDelta": 0, "redeemableDelta": 1000,
               "reason": "Goodwill — case CS-2026-8841" }
}'
# → 201 { "requestId": 900, "status": "PENDING", ... }
```

**Review the program queue.** Admin returns requests in your allowed programs. The default filter is `PENDING`. Query `APPLYING` and `REVIEW` explicitly when investigating an interrupted activation.

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/approval-requests?status=PENDING"
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/approval-requests?status=PENDING&type=REWARD_CHANGE"
```

**Confirm as a separate checker.** Use the bank-issued decision proof. The example uses `jq` to encode it as JSON. The reference in the response is safe to display and cannot be used to confirm a request.

```bash
jq -n '{decision:"APPROVED", bepApprovalRef:env.APPROVAL_PROOF}' | \
  curl -s -H "Authorization: Bearer $CHECKER_TOKEN" -H "Content-Type: application/json" \
  -X POST "$ADMIN/approval-requests/900/confirm" --data-binary @-
# → 200 with status APPLIED and public bepApprovalRef "approval-900" on success
```

**BEP screen — Approvals** (proposed layout). Core records the decision. If a rule has a linked workflow, its progress is visible separately in §6.6.


```mermaid
flowchart TD
    S0["BEP · RDB_REWARDS · Member 42"]
    S0 --> S1["CS maker requests ADJUSTMENT"]
    S1 --> S2["Redeemable +1,000 · qualifying 0"]
    S2 --> S3["Goodwill · case CS-2026-8841"]
    S3 --> S4["Submit and track the request ID"]
    S4 --> S5["Separate checker confirms or rejects"]
    S5 --> S6["Review the resulting ledger entry"]
```

| id | Type | Status | Raised by | Created |
| --- | --- | --- | --- | --- |
| 900 | ADJUSTMENT | PENDING | cs-1 | 2026-05-31 |
| 901 | REWARD_CHANGE | PENDING | mgr-1 | 2026-05-31 |
| 898 | RULE_ACTIVATION | APPLIED | mgr-1 | 2026-05-30 |

> **Activation.** An Admin PATCH to `ACTIVE` opens an approval and returns HTTP 202. The resource stays in draft until the checker approves it and the owner applies the expected version. An archive request applies directly. Never put a decision credential in a draft.

---

## 4. Standing up a new Program (end-to-end)

Program IDs, codes, activation dates, currency, time zone and the identity mapping belong to the deployment. Review changes with the owner of Core migrations. Provision the program and tier ladder before opening enrollment. Use the lab runner to exercise A with one program, B with three and C with two.

**Setup sequence**


```mermaid
flowchart TD
    A["4.1 · Insert Program and tiers by migration<br/>Choose the tier metric and default expiry"]
    A --> B["4.2 · Confirm earn sources"]
    B --> C["4.3 · Draft, simulate and approve rules"]
    C --> D["7 · Draft and approve rewards"]
    D --> E["11 · Publish terms in the app"]
    E --> F{"Launch campaign?"}
    F -->|Yes| G["9 · Configure campaign"]
    F -->|No| H["4.4 · Enable mobile opt-in"]
    G --> H
```

### 4.1 Create the Program + tier ladder (migration)

1. Validate the [deployment profile](deployments/README.md) and its bank ID, identity source, calendar and currency. A profile change alone cannot move member balances.
2. Apply the reviewed Core migrations. Check the `program` and `tier` rows, the effective date, consent version, thresholds and expiry terms. Each program needs its own member record per customer.
3. Run the profile checks including a purchase before enrollment, duplicate delivery and refund. Confirm program separation before opening access.

**Qualifying Metric** decides how the tier counter is computed over time — pick one:

| Value | Behaviour |
|---|---|
| `LIFETIME` | Cumulative qualifying balance, including corrections. |
| `ROLLING_12_MONTHS` | Trailing 12-month window, reevaluated on qualifying changes, on return and by the scheduled job. **Local default.** |
| `CALENDAR_YEAR` | Annual reset. |

### 4.2 Confirm the Earn Source catalogue

Earn Sources are the categories of activity that *can* award points. The v1 catalogue is seeded and
shared across Programs; confirm what's available before authoring rules:

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/programs/2/earn-sources"
```

The five seeded sources are `CARD_SPEND`, `BILL_PAYMENT`, `FUND_TRANSFER`, `TOPUP` and `TERM_DEPOSIT_OPENED`. Adjustments use the checker flow. A source outside the current vocabulary needs a supported event translation and registry entry.

### 4.3 Author → dry-run → activate the earning rules

See §6. At minimum a Program needs one base earn rule (e.g. "1 point per 10,000 spent").

### 4.4 Open the Program for opt-in

Use the current consent version for the selected program and exactly one of each identity header. The values must match the bearer. Substitute the program and version from the deployment.

```bash
curl -s -H "Authorization: Bearer $CUSTOMER_TOKEN" -H "Content-Type: application/json" \
  -H "X-Identity-Source: $IDENTITY_SOURCE" -H "X-External-Customer-Id: $EXTERNAL_ID" \
  -X POST "$MOBILE/v2/me/programs/1/opt-in" -d '{"tcsVersion":1}'
```

**Leaving and returning.** Send `POST /v2/me/programs/1/opt-out` with the same customer headers. An existing membership is required. On return, submit current consent again. The member keeps the same identity, any unexpired points and lifetime usage. A closed customer needs reverification before opting in.

**Late bank delivery.** If the customer bought yesterday and joined today, yesterday’s purchase earns zero in that program even if the bank first sends it today. Check the original `occurredAt` and membership interval. Replays preserve the original targets. A refund of a purchase with no awards creates no point debit.

**Mobile screen — Join the Program** (customer-facing; T&Cs acceptance is mandatory to opt in):


```mermaid
flowchart TD
    S0["Mobile · Join RDB Core Rewards"]
    S0 --> S1["Read earn and redemption terms"]
    S1 --> S2["Accept terms v1"]
    S2 --> S3["Join the Program"]
    S3 --> S4["BRONZE · 0 points"]
```

### 4.5 Add rewards and (optionally) campaigns

See §7 and §9.

**New-Program checklist:**

- [ ] `program` row + tier ladder migrated (§4.1)
- [ ] Earn Sources confirmed (§4.2)
- [ ] ≥ 1 base Earning Rule authored, dry-run, and **activated via approval** (§6)
- [ ] Reward catalogue authored and **activated via approval** (§7)
- [ ] T&Cs version 1 content published to the app (§11)
- [ ] (optional) launch Campaign configured (§9)
- [ ] Opt-in enabled in the mobile app (§4.4)

---

## 5. Configuring the Tier ladder

A Program's tier ladder is an ordered, **configurable** list (not a hardcoded enum). The v1 seed:

| Tier | Ordinal | Qualifying threshold | Expiry override |
|---|---|---|---|
| Bronze | 1 | 0 (floor — everyone starts here) | inherits Program default (24 mo) |
| Silver | 2 | 50,000 | 36 months |
| Gold | 3 | 200,000 | 60 months |

A member's tier is recomputed as their **Qualifying Balance** crosses a threshold; redemptions never lower
it (only expiry and earn reversals reduce qualifying balance).

**Changing thresholds or benefits.** Use a reviewed Core migration and verify the affected program’s balances and thresholds. `TIER_CHANGE` is reserved. A direct request returns 403 under IAM or 400 in the compatibility fixture with a suitable role.

**Proposed tier screen.** The edit controls below describe a future workflow.


```mermaid
flowchart TD
    S0["BEP · Tier ladder"]
    S0 --> S1["Inspect current thresholds and<br/>expiry"]
    S1 --> S2["Propose SILVER at 40,000 points"]
    S2 --> S3["Review 36-month expiry override"]
    S3 --> S4["Check migration and bank approval<br/>requirements"]
```

| Tier | Ordinal | Qualifying threshold | Expiry override |
| --- | --- | --- | --- |
| BRONZE | 1 | 0 | (inherits 24 mo) |
| SILVER | 2 | 50000 | 36 months |
| GOLD | 3 | 200000 | 60 months |

> **Adding a tier** is config (a new ordinal + threshold). **Removing a tier that has active members**
> requires a documented migration plan — members must be re-mapped. **Tier Expiry Override** lets a higher
> tier extend or disable point expiry (e.g. Gold = no expiry) — set per tier.

---

## 6. Configuring Earning — Earn Sources & Rules (the DSL)

### Choosing an authoring mode

For module submissions, independent grants, workflow routing and rollback, see the [extension lab](supporting-artifacts/extension-lab.md). These options require explicit lab configuration.

Use [Policy Studio and the DSL v2 runbook](dsl/business-policies.md) for expressions, typed facts, competing benefits, point-value estimates, timed limits and shadow releases. Open `/policy-studio/index.html` on Admin BFF through the employee gateway. A campaign manager can prepare a proposal. An independent checker reviews the pinned revision and its evidence. A fact upgrade updates drafts only. Each release still needs a separate decision.

The examples in sections 6.1 onward cover the v1 table grammar. Archiving applies to v1. A released v2 policy changes through a successor with `previousRuleId`. With bank profiles a purchase before enrollment earns zero by default even if delivered later. A time-limited exception requires both a bank allowance and a previously approved policy. After account closure, a trusted identity service must supply fresh evidence before a new opt-in.

Use the program's `GET /programs/{programId}/policies/decisions?eventId=…` to inspect awards, and `GET /programs/{programId}/policies/pending` to check backlog. Wait for the final receipt before counting a multi-stage award as complete. Refunds already apply to the confirmed portion. Keep the original grant keys. Check recovery shortfalls separately from ledger replay.

This is where most operator effort goes. An **Earning Rule** says: *"for events from this Earn Source
matching these conditions, award points by this formula, capped by these limits."* Rules are written in a
small, safe **JSON DSL** (not a programming language) and authored per Program.

### 6.1 The DSL at a glance

```jsonc
{
  "dslVersion": 1,
  "earnSource": "CARD_SPEND",        // which Earn Source this rule observes
  "inputs": ["mcc", "amount", "currency"],   // payload fields the rule reads (documentation aid)
  "hitPolicy": "FIRST",              // FIRST = first matching row wins; COLLECT = sum every match
  "tierMultiplier": false,           // multiply by the member's tier multiplier before rounding (v1: off)
  "rounding": "FLOOR",               // FLOOR | ROUND | CEIL — applied per row
  "rows": [
    { "when": { "amount": { "gte": 1 } },
      "earn": { "type": "RATE", "perAmount": 10000, "points": 1,
                "balances": ["qualifying", "redeemable"] } }
  ],
  "caps": { "perEventMax": 500, "perMemberPerDay": 1000,
            "perMemberPerRule": null }
}
```

**Condition operators** (inside `when`, per field, implicit AND):

| Operator | Meaning | Example |
|---|---|---|
| bare value or `eq` | equals | `"currency": "USD"` |
| `ne` | not equals | `"currency": { "ne": "VND" }` |
| `in` / `nin` | in / not in a list | `"mcc": { "in": ["5812","5813"] }` |
| `gt` `gte` `lt` `lte` | numeric comparison | `"amount": { "gte": 100 }` |
| `between [low,high]` | inclusive range | `"amount": { "between": [1000, 4999.99] }` |
| `"*"` | wildcard / catch-all (else row) | `"mcc": "*"` |

**Earn formulas** (inside `earn`):

| `type` | Formula | Fields |
|---|---|---|
| `RATE` | `round(amount / perAmount) × points` | `perAmount`, `points` |
| `FIXED` | flat `points` | `points` |

`balances` routes the award to `["qualifying"]`, `["redeemable"]`, or both (default both). Qualifying drives
tier; redeemable is spendable.

**Caps.** Omit unused limits. Each rule window counts points.

| Cap | Limits |
|---|---|
| `perEventMax` | Max points from a single event |
| `perMemberPerDay` / `perMemberPerMonth` | Per-member calendar windows in the bank business zone |
| `perMemberPerRule` | Lifetime points per member for this rule. Set 1000 for a fixed 1000-point welcome bonus. |

> The rule award must fit all applicable daily, monthly and lifetime limits or the entire award is skipped. An aggregate source cap can reduce an award that passed those limits. The unused portion is returned to the rule counters. A fixed welcome amount enforces a single full grant when there is no tighter source limit.

### 6.2 Worked examples

**Base rate — 1 point per 10,000 spent:**

```json
{ "dslVersion": 1, "earnSource": "CARD_SPEND", "hitPolicy": "FIRST", "rounding": "FLOOR",
  "rows": [ { "when": { "amount": { "gte": 1 } },
             "earn": { "type": "RATE", "perAmount": 10000, "points": 1 } } ],
  "caps": { "perEventMax": 500, "perMemberPerDay": 1000 } }
```

**Tiered category bonus — 3×/2×/1× by merchant category (FIRST wins, so order matters):**

```json
{ "dslVersion": 1, "earnSource": "CARD_SPEND", "inputs": ["mcc","amount","currency"],
  "hitPolicy": "FIRST", "tierMultiplier": true, "rounding": "FLOOR",
  "rows": [
    { "when": { "currency": "USD", "mcc": { "in": ["5812","5813","5814"] } },
      "earn": { "type": "RATE", "perAmount": 1, "points": 3 } },
    { "when": { "currency": "USD", "mcc": { "in": ["5411","5422","5499"] } },
      "earn": { "type": "RATE", "perAmount": 1, "points": 2 } },
    { "when": { "currency": "USD", "mcc": "*" },
      "earn": { "type": "RATE", "perAmount": 1, "points": 1 } }
  ],
  "caps": { "perEventMax": 500, "perMemberPerDay": 1000 } }
```

**One-time welcome bonus (1,000 points, once per member, redeemable only):**

```json
{ "dslVersion": 1, "earnSource": "CARD_SPEND", "hitPolicy": "FIRST", "rounding": "FLOOR",
  "rows": [ { "when": { "amount": { "gte": 10 } },
             "earn": { "type": "FIXED", "points": 1000, "balances": ["redeemable"] } } ],
  "caps": { "perMemberPerRule": 1000 } }
```

**Banded term-deposit bonus (different flat points per deposit size):**

```json
{ "dslVersion": 1, "earnSource": "TERM_DEPOSIT_OPENED", "inputs": ["amount","currency"],
  "hitPolicy": "FIRST", "rounding": "FLOOR",
  "rows": [
    { "when": { "currency": "USD", "amount": { "gte": 5000 } },
      "earn": { "type": "FIXED", "points": 5000 } },
    { "when": { "currency": "USD", "amount": { "between": [1000, 4999.99] } },
      "earn": { "type": "FIXED", "points": 1000 } }
  ] }
```

> **Multiple rules, same source.** Matching v1 rules can stack within the applicable caps. A v2 policy selects benefits according to its group rules and split settings. Check the resulting ledger entries and grant references when reconciling a refund.

### 6.3 Create a rule (always starts as DRAFT)

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X POST "$ADMIN/programs/1/rules" -d '{
  "earnSourceId": 1,
  "dslJson": { "dslVersion": 1, "earnSource": "CARD_SPEND", "hitPolicy": "FIRST", "rounding": "FLOOR",
               "rows": [ { "when": { "amount": { "gte": 1 } },
                          "earn": { "type": "RATE", "perAmount": 10000, "points": 1 } } ],
               "caps": { "perEventMax": 500, "perMemberPerDay": 1000 } },
  "effectiveFrom": "2026-07-01T00:00:00Z"
}'
# → 201 { "ruleId": 31, "status": "DRAFT", "version": 1, ... }
```

The DSL is **schema-validated on save** — a malformed rule returns `400 DSL_INVALID`. (Requires
`loyalty-campaign-manager`.)

### 6.4 Dry-run before you activate

Send `eventReplayWindow` to Admin BFF as a positive duration or two ISO instants separated by `/`. Admin forwards `from` and `to` to Earning. A missing or reversed interval returns `400 INVALID_WINDOW`.

V1 estimates the award from historical payloads without member context or live cap usage. V2 uses the program's policy history and simulation counters. Neither path posts points. Compare the result with a representative customer journey before release.

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X POST "$ADMIN/programs/1/rules/31/dry-run" -d '{ "eventReplayWindow": "P30D" }'
# → 200 { "matchedEvents": 14213, "totalQualifying": 982140, "totalRedeemable": 982140 }
```

**BEP screen — Earning-Rule decision-table editor** (the decision table maps 1:1 to the DSL rows; the
Raw JSON tab is the power-user escape hatch; Validate runs the same schema check as save; Dry-run replays
history with no side effects):


```mermaid
flowchart TD
    S0["BEP · CARD_SPEND draft"]
    S0 --> S1["FIRST · FLOOR · apply tier<br/>multiplier"]
    S1 --> S2["Add, reorder or remove rows"]
    S2 --> S3["Set cap of 500 per event and 1,000<br/>per day"]
    S3 --> S4["Validate JSON and replay 30 days"]
    S4 --> S5["Review 12,403 matches and estimated<br/>cost"]
    S5 --> S6["Save draft and request<br/>RULE_ACTIVATION"]
```

| row | when mcc | when currency | when amount | earn | per | points |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | in [5812,5813] | = USD | * | RATE | 1 | 3 |
| 2 | in [5411,5422] | = USD | * | RATE | 1 | 2 |
| 3 | * | = USD | >= 1 | RATE | 1 | 1 |

### 6.5 Activate (approval-gated) or archive

Select the saved draft and check its version, effective time and simulation. Generate one key for this proposal. The example assumes rule 31 is still at version 1. Retain the same key and version if the response is lost.

```bash
export RULE_KEY="$(uuidgen)"   # run once for this proposal
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -H "Idempotency-Key: $RULE_KEY" -X PATCH "$ADMIN/rules/31" \
  -d '{"status":"ACTIVE","expectedVersion":1}'
```

A fresh request returns HTTP 202 and a `PENDING` case. Follow §3. A matching retry can return the original decision, including a rejection. Studio retains an unanswered submission key in the current tab across reloads. A different proposal needs a fresh key. A changed draft returns `409 STALE_VERSION`. Reusing a key with a different maker, rule or expected version returns `409 SUBMISSION_CONFLICT`.

For v1, archive with `{"status":"ARCHIVED"}`. Replace a published v2 policy with an approved successor referencing `previousRuleId`. Verify the cutover using event times on both sides of the effective boundary.

### 6.6 Inspect a rule workflow or blocked award

[Rochallor Engine](guides/workflow-engine.md) observes Program 1 rule activations in base Compose. Bank profiles require an explicit route. An explicit `OFF` keeps approval in Core. The protected [extension lab](supporting-artifacts/extension-lab.md) exercises route changes and recovery. For a linked request compare `decision` (Core) and `state` (workflow) using `GET /programs/{programId}/workflows/{requestId}`.

| Observation | Next action |
|---|---|
| `QUEUED` or `STARTING` | Restore connectivity. Keep the business key and provider. An unknown start must be located before any new attempt. |
| `WAITING` | In `COORDINATE` the checker needs a verified live WAIT. In `OBSERVE` Core can decide during an outage. |
| `MATCHED` | Check the recorded Core decision. Both rejection and successful activation can reconcile. |
| `REVIEW` or overdue | Compare the original instance history, checker decision and Earning receipt. Pause new submissions if evidence conflicts. A timeout grants no approval. |

For an earn query, select the original program and event. Use `GET /programs/{programId}/policies/decisions?eventId=…` and `GET /programs/{programId}/policies/pending`. A missing observation or disabled module can hold one group while independent benefits post. Check the stored grant references and Core receipt before any adjustment. Revocation preserves prior classifications. It does not authorize re-execution.

---

## 7. Configuring Rewards

A **Reward** is a catalogue item a member exchanges points for. Each Reward is an instance of a platform
**Reward Type**, which binds it to a fulfillment adapter and declares the parameter shape.

### 7.1 The Reward Type catalogue (platform-seeded)

The global `GET /reward-types` catalogue is available in the compatibility fixture. In protected mode use the program catalogue in §7.3. Confirm the bank’s enabled capabilities before authoring rewards. Use integer minor units in bank profiles. For USD, `amountMinor: 500` means USD 5.00.

| `rewardTypeCode` | Delivers | Fulfillment | `fulfillmentParams` example |
|---|---|---|---|
| `CASHBACK` | Credit to a verified account | Synchronous or pending settlement | `{ "amountMinor": 50000, "currency": "VND" }` |
| `BILL_PAYMENT_VOUCHER` | Bill-payment voucher artifact | Synchronous | `{ "billerCode": "...", "faceValue": 50000 }` |
| `THIRD_PARTY_VOUCHER` | Partner voucher code (e.g. coffee) | **Async** (partner — returns later) | `{ "sku": "COFFEE-REGULAR" }` |
| `SWEEPSTAKES` | A sweepstakes entry into a Drawing | Synchronous (writes a Drawing Entry) | `{ "drawingId": 7 }` |
| `TIER_BOOST` | Qualifying points | Posted by Core with the redemption debit | `{ "qualifyingDelta": 1000 }` |

`MATERIAL_GOODS` and `CHARITY_DONATION` appear in the registry but have no connected provider. Their adapters fail and the saga restores points and inventory.

### 7.2 Create a Reward (starts as DRAFT)

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X POST "$ADMIN/programs/1/rewards" -d '{
  "rewardTypeCode": "CASHBACK",
  "name": "USD 5 Cashback",
  "pointCost": 5000,
"fulfillmentParams": { "amountMinor": 500, "currency": "USD" },
  "eligibility": { "minTierOrdinal": 2, "perMemberCap": 2 },
  "inventoryTotal": 1000
}'
# → 201 { "rewardId": 88, "status": "DRAFT", "rewardRevision": 1, ... }
```

- **`eligibility`** accepts `minTierOrdinal`, `segment`, `minTenureDays`, `currency` and `perMemberCap`. Silver has ordinal 2 in the sample ladder. A text `minTier` field has no effect.
- **`inventoryTotal`** (optional) caps total redemptions; the platform decrements atomically and restores
  on a failed/expired reservation, so inventory is never leaked.

**BEP screen — Reward catalogue editor** (the Fulfillment-params panel is driven by the selected Reward
Type's parameter schema; Eligibility maps 1:1 to the reward's gates; Limited stock binds to inventory):


```mermaid
flowchart TD
    S0["BEP · Reward catalogue"]
    S0 --> S1["USD 5 cashback · DRAFT"]
    S1 --> S2["Price 5,000 points · SILVER minimum"]
    S2 --> S3["2 per month · June to December 2026"]
    S3 --> S4["Check inventory · 1,000 available"]
    S4 --> S5["Submit REWARD_CHANGE for approval"]
```

### 7.3 List the catalogue (all statuses)

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/programs/1/rewards"
```

### 7.4 Activate, pause or archive a reward

To pause an active offer, send `PATCH /rewards/88` to Admin with `{"status":"DRAFT","expectedVersion":1,"pointCost":7000}`. Use the current `rewardRevision` for `expectedVersion`. Omit `pointCost` to keep the price. The example creates revision 2. An outdated revision returns HTTP 409. Orders already accepted retain their original price. Request activation and obtain a fresh checker decision to resume.

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -X PATCH "$ADMIN/rewards/88" -d '{"status":"ACTIVE"}'
# → 202 with a pending REWARD_CHANGE request
# After approval, archive only when retiring the offer, using {"status":"ARCHIVED"}.
```

**Reward lifecycle** starts with `DRAFT → ACTIVE`. A pause returns the offer to `DRAFT` at the next revision. Archiving retires the offer permanently.

---

## 8. Redemption — how members spend points

**Cashback.** Verify the customer, account and terms before submission. Set `ACCOUNT_NUMBER` to a verified account and `STEP_UP_TOKEN` to the bank proof. Generate one key for a new order and retain it for any retry. The current example assumes reward 88 belongs to program 1. Read `GET /v2/me/programs/1/rewards` with the same identity headers before requesting proof. Show the customer the current `pointCost` and set `CONFIRMED_REVISION` to the corresponding `rewardRevision` after confirmation. A new order with no revision accepts only revision 1. For `409 QUOTE_CHANGED`, refresh the offer, collect a new confirmation and obtain matching proof. A retry of an accepted order uses the original key and details.

```bash
export ORDER_KEY="$(uuidgen)"  # once per new order
jq -n --argjson rev "$CONFIRMED_REVISION" '{programId:1, rewardId:88, rewardRevision:$rev, accountNumber:env.ACCOUNT_NUMBER}' | \
  curl -s -H "Authorization: Bearer $CUSTOMER_TOKEN" -H "Content-Type: application/json" \
  -H "X-Identity-Source: $IDENTITY_SOURCE" -H "X-External-Customer-Id: $EXTERNAL_ID" \
  -H "Idempotency-Key: $ORDER_KEY" -H "X-Step-Up-Token: $STEP_UP_TOKEN" \
  -X POST "$MOBILE/v2/redemptions" --data-binary @-

# Set REDEMPTION_ID to the redemptionId in the response.
curl -s -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  -H "X-Identity-Source: $IDENTITY_SOURCE" -H "X-External-Customer-Id: $EXTERNAL_ID" \
  "$MOBILE/v2/me/programs/1/redemptions/$REDEMPTION_ID"
```

- For the submission POST, HTTP 200 carries the terminal status. Only `COMPLETED` means success.
- A status GET returns HTTP 200 even while pending. Read `status` before showing a result.
- The submission POST can return HTTP 202 with `PENDING` for cashback or `FULFILLING` for a voucher. Poll the same program and order. Reuse the original key and facts after a lost response.
- While bank payment is uncertain, Core retains the protected hold beyond its ordinary TTL. Record the order for reconciliation. Never pay again or release points based on elapsed time.
- For third-party vouchers, Redemption records the partner result and a Rochallor Engine job selects commit or release. Check the [workflow and reservation](guides/workflow-engine.md#third-party-voucher-settlement) before escalating. A hold can expire independently.
- A verified payment commits the hold. A confirmed decline or cancellation before dispatch allows release. A voucher arriving after timeout goes to separate review.

**Mobile screen — Redeem a reward**


```mermaid
flowchart TD
    S0["Mobile · USD 5 cashback · GOLD"]
    S0 --> S1["Check price 5,000 against 12,000<br/>points"]
    S1 --> S2["Verify the payout account and obtain<br/>step-up proof"]
    S2 --> S3["Submit once with an idempotency key"]
    S3 --> S4["Read status until terminal"]
    S4 --> S5["COMPLETED · PH-TXN-1182"]
```

**Step-up.** All IAM-protected cashback requires account ownership and proof for the exact customer, account, program, reward, revision, points, currency and amount. A proof cannot authorize a second order. Changing the quote requires fresh authorization.

**Common rejections** (surfaced with an RFC-7807 `code`): `INSUFFICIENT_BALANCE`, `INVENTORY_EXHAUSTED`,
`STEP_UP_REQUIRED`, `BALANCE_NEGATIVE`, `TCS_NOT_ACCEPTED`.

> **Negative balance.** If an upstream reversal (e.g. a refunded card transaction) claws back points a
> member already spent, their redeemable balance can go negative. The account stays active but **cannot
> redeem until balance ≥ 0** — restored by future earning or a goodwill `Adjusted` entry (§10.3).

---

## 9. Configuring Campaigns & Drawings

A **Campaign** is a date-bounded promotion within a Program; a **Drawing** is an optional sweepstakes
attached to a campaign. Campaign authoring requires `loyalty-campaign-manager`.

### 9.1 Create a campaign (DRAFT)

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X POST "$ADMIN/programs/1/campaigns" -d '{
  "name": "Dining Double Points May",
  "startsAt": "2026-05-01T00:00:00Z",
  "endsAt":   "2026-05-31T23:59:59Z",
  "targetSegment": { "tier": ["SILVER","GOLD"] }
}'
# → 201 { "campaignId": 10, "status": "DRAFT", ... }
```

To make the campaign actually *award bonus points*, pair it with an Earning Rule that references it (the
rule's `campaignId`) — e.g. a `COLLECT` dining-bonus rule (see §6.2) so the base rate **and** the bonus both
fire.

**BEP screen — Campaign editor** (tabs for the campaign, its drawing, and the winners audit):


```mermaid
flowchart TD
    S0["BEP · Dining Double Points May"]
    S0 --> S1["Set the May campaign window and link<br/>the bonus rule"]
    S1 --> S2["Configure the June 1 drawing ·<br/>SEEDED_RNG"]
    S2 --> S3["Review three prizes and entry limits"]
    S3 --> S4["Save draft, schedule or activate"]
    S4 --> S5["End the campaign and check winners"]
```

### 9.2 Transition a campaign

For a campaign created through Admin BFF, a manager can move through `DRAFT → SCHEDULED → LIVE → ENDED → ARCHIVED`. Publish the bonus rule separately. The internal service also accepts campaign multiplier metadata. Such a campaign requires an approval reference to go live, which this Admin operation cannot supply.

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X PATCH "$ADMIN/campaigns/10" -d '{ "status": "SCHEDULED" }'
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X PATCH "$ADMIN/campaigns/10" -d '{ "status": "LIVE" }'
```

### 9.3 Add a Drawing (sweepstakes)

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X POST "$ADMIN/campaigns/10/drawings" -d '{
  "scheduledAt":      "2026-06-01T12:00:00Z",
  "selectionStrategy": "SEEDED_RNG",
  "prize":            { "prizeRewardId": 1, "label": "USD 1,000 Cashback" },
  "entryWindowStart": "2026-05-01T00:00:00Z",
  "entryWindowEnd":   "2026-05-31T23:59:59Z",
  "entryBudget": 1000,
  "winnersCount": 1,
  "allowMultipleEntries": false
}'
# → 201 { "drawingId": 7, "status": "OPEN", ... }
```

Use a future drawing time and an open entry window when exercising the example. If supplied, `entryBudget` must cover at least `winnersCount`. A member enters by redeeming a `SWEEPSTAKES` reward (§7). The example allows 1,000 entries overall and one per member. For multiple entries set `allowMultipleEntries` to true and provide `entriesPerMember`. Each entry counts once regardless of its selection weight. A matching retry returns the original entry. A changed payload under the same key conflicts.

At `scheduledAt` the scheduler records winners and publishes the outcome. A drawing with no entries becomes `VOID`. Check prize delivery separately. The current services do not issue prizes automatically.

### 9.4 Review winners

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/drawings/7/winners"
# → [ { "winnerId": 1, "memberId": 42, "seedHex": "…", "winnerIndex": 0, "drawnAt": "…" }, ... ]
```

**BEP screen — Winners (audit, read-only)** — the seed + winner indices are stored so a draw is fully
replayable:


```mermaid
flowchart TD
    S0["BEP · Drawing 7 · June 1"]
    S0 --> S1["Read the stored selection and<br/>ordered entries"]
    S1 --> S2["Check winner indices against<br/>selection evidence"]
    S2 --> S3["Export the audit record"]
    S3 --> S4["Track prize delivery separately"]
```

| rank | Member | Winner index | Seed (hex) | Prize | Fulfilled |
| --- | --- | --- | --- | --- | --- |
| 1 | 100482 | 38211 | a3f1…9c | USD 1,000 Cash | yes |
| 2 | 100777 | 11904 | a3f1…9c | USD 1,000 Cash | yes |
| 3 | 101559 | 70233 | a3f1…9c | USD 1,000 Cash | pending |

---

## 10. Member servicing — lookup, ledger, manual adjustments

### 10.1 Find a member

In protected mode use the member and program from the authorized case to read the ledger in §10.3. Unscoped search and detail calls are denied. For isolated compatibility testing, use a numeric CIF with `GET /members?customerId=1001` or a string identity with the following request. Pass the configured fixture identity only in the local stack.

```bash
curl -s -H "Content-Type: application/json" -X POST \
  "$ADMIN/v2/members/lookup?userId=fixture&roles=loyalty-readonly" \
  -d '{"source":"CIF","externalId":"00123"}'
```

Use the exact source and external ID from enrollment. The compatibility result lists `memberId`, `customerId` and `createdAt`. If a customer has several memberships, check the Program in the member detail before selecting a ledger. Do not assume the first result belongs to the requested Program.

### 10.2 Member detail (enrolled programs, balances, tier)

```bash
curl -s "$ADMIN/members/42?userId=fixture&roles=loyalty-readonly"  # compatibility only
# → { "memberId": 42, "customerId": 1001,
#     "programs": [ { "programId": 1, "programCode": "RDB_REWARDS", "status": "ACTIVE",
#                     "redeemableBalance": 12000, "qualifyingBalance": 80000,
#                     "tcsVersionAccepted": 1 } ] }
```

### 10.3 Audit the Point Ledger

The ledger is **append-only**. Corrections create compensating entries. The scoped audit view includes movement type, deltas, source reference and, for adjustments, maker and checker. Mobile activity omits the internal source reference.

For a scoped purchase, read `eventId:programId.memberId.ruleId` with an additional zero-based benefit index for multi-benefit policies. A legacy single-Program reference can read `eventId:ruleId`. Compare the complete reference to distinguish independent grants.

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/members/42/programs/1/ledger?limit=50"
# → { "items": [ { "entryType": "Earned",   "redeemableDelta": 120, "sourceRef": "evt-123:1.42.31", ... },
#                { "entryType": "Redeemed", "redeemableDelta": -5000, "sourceRef": "redemption-…", ... },
#                { "entryType": "Adjusted", "redeemableDelta": 1000, "makerUserId": "cs-1",
#                  "checkerUserId": "cs-sup-3", "reason": "Goodwill", ... } ],
#     "nextCursor": null }
```

Entry-type effects: `Earned`(+qualifying,+redeemable), `Redeemed`(0,−), `Expired`(−,−), `Reversed`(−,−),
`Adjusted`(configurable per entry).

**BEP screen — Member detail** (balances + tier header, the append-only Ledger tab, and an Adjust tab that
raises an `ADJUSTMENT` approval):


```mermaid
flowchart TD
    S0["BEP · Member 42 · ACTIVE · GOLD"]
    S0 --> S1["Review 12,000 redeemable and 80,000<br/>qualifying"]
    S1 --> S2["Open ledger and match source<br/>references"]
    S2 --> S3["Export ledger or request adjustment"]
    S3 --> S4["Track maker-checker approval"]
```

| Type | qDelta | rDelta | Source | When |
| --- | --- | --- | --- | --- |
| Earned | 120 | 120 | evt-…:rule-31 | 2026-05-20 |
| Redeemed | 0 | -5000 | redemption-7781 | 2026-05-22 |
| Adjusted | 0 | +1000 | CS-2026-8841 | 2026-05-26 |

### 10.4 Manual adjustment (goodwill / correction)

Follow the [adjustment example in §3](#3-the-approval-workflow-how-economic-changes-get-applied).
Include the service case in the reason. The request does not persist a separate case reference.
After approval verify the linked ledger entry and the maker and checker in the approval audit.

Use adjustments for: goodwill credits, clearing small negative balances, regulatory corrections, dispute
resolution. Per-maker amount caps are enforced by the bank's approval workflow.

---

## 11. Terms & Conditions versioning

Core tracks the program terms version and the version each member accepted. Publish terms through a reviewed deployment change. Admin reserves `TCS_VERSION`. A direct request returns 403 under IAM or 400 in the compatibility fixture with a suitable role. Confirm the bank’s consent process and any grace period before a version change.

The protected v2 surface accepts consent on opt-in. It has no separate re-acceptance route. The legacy acceptance route is restricted to the compatibility fixture. Treat a bank’s required re-acceptance journey as a rollout dependency.

**Proposed terms screen.** Publication and approval controls below are design examples.


```mermaid
flowchart TD
    S0["BEP · Terms and conditions"]
    S0 --> S1["Review v1 · 248,910 members"]
    S1 --> S2["Prepare v2 documents and July 1<br/>effective date"]
    S2 --> S3["Verify the 30-day grace period"]
    S3 --> S4["Review the proposed terms change"]
    S4 --> S5["Flag members for re-acceptance"]
```

| Version | Published | Members on this version |
| --- | --- | --- |
| v1 | 2025-11-01 | 248,910 |

**Mobile screen — Re-accept updated T&Cs** (shown during the grace window; redemption stays blocked until
accepted):


```mermaid
flowchart TD
    S0["Mobile · Updated terms"]
    S0 --> S1["23 days of earning grace left ·<br/>redemption paused"]
    S1 --> S2["Read the new terms"]
    S2 --> S3["Accept version 2"]
    S3 --> S4["Check redemption eligibility again"]
```

---

## 12. Point expiry

Core records the expiry of each earn cohort when it posts. A grant can specify `expiryMonths`. Otherwise Core applies the applicable tier or program duration (§5). At the expiry instant, unreserved points disappear from `effectiveRedeemableBalance`. The posted `redeemableBalance` catches up when Core records expiry.

A reservation holds the oldest eligible points first. Suppose 100 points expire today and another 100 next month. If a customer reserves 70 before today's deadline, 30 expire and 100 remain available. Settlement uses the original 70. Releasing them after the deadline expires them immediately. A cashback order awaiting the bank's decision keeps its hold beyond the ordinary reservation timeout.

**Shortening a cohort's expiry requires a separate approval.**

1. Submit `POST /programs/{programId}/expiry-conversions` with `cohortId`, `months` and `graceDays`. Read the plan at `GET /programs/{programId}/expiry-conversions/{id}`. Verify remaining points, original expiry and proposed date.
2. A different checker handles the `EXPIRY_CHANGE` case. If the cohort changed during review, inspect the current balance before proposing another change.
3. After approval the trusted notifier records delivery at Core's internal `POST /programs/{programId}/expiry-conversions/{id}/notice`. Follow the [notice contract](openapi/internal/loyalty-core.yaml). The effective expiry cannot precede either the proposal or the end of calendar grace. The original ledger entry stays intact.

The `GET /me/programs/{id}/expiring-points` screen below uses the compatibility API.

**Mobile screen — Points expiring soon** (customer-facing; soonest cohort first, so members can redeem
before they lose value):


```mermaid
flowchart TD
    S0["Mobile · GOLD"]
    S0 --> S1["Review expiring cohorts by date"]
    S1 --> S2["Oldest available points are used<br/>first"]
    S2 --> S3["Browse rewards"]
```

| Amount | Expires on |
| --- | --- |
| 2,000 pts | 2026-07-31 |
| 3,500 pts | 2026-09-30 |
| 6,500 pts | 2027-01-15 |

---

## 13. Fraud alerts (Fraud Ops)

Velocity-anomaly fraud detection runs continuously (inside the integration bridge). Fraud-Ops operators
review the alerts it raises. Requires `loyalty-fraud-ops`:

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/fraud/alerts?programId=1&limit=50"
# → { "items": [ { "memberId": 42, "anomalyType": "EARN_VELOCITY_SPIKE",
#                  "observedRate": 12.5, "threshold": 5.0, "detectedAt": "…" } ],
#     "nextCursor": null }
```

**BEP screen — Fraud alerts** (Fraud-Ops only; click through to the member to action):


```mermaid
flowchart TD
    S0["BEP · Fraud Ops · RDB_REWARDS"]
    S0 --> S1["Refresh alerts and check the<br/>detection time"]
    S1 --> S2["Compare observed and configured<br/>velocity"]
    S2 --> S3["Open the member or export evidence"]
    S3 --> S4["Investigate before taking action"]
```

| Member | Anomaly | Observed | Threshold | Detected |
| --- | --- | --- | --- | --- |
| 42 | EARN_VELOCITY_SPIKE | 12.5 /h | 5.0 /h | 2026-05-31 09:14 |
| 1188 | EARN_VELOCITY_SPIKE | 7.2 /h | 5.0 /h | 2026-05-31 08:50 |

Follow-up (suspend earning, claw back via adjustment, escalate) is handled through member servicing (§10)
and the bank's case-management process. Fraud detection is a *degraded-availability* feature — alerts may
lag during a restart; the earning/ledger hot path is unaffected.

---

## 14. Audit & governance

- **Every administrative write** via BEP is recorded in a per-service audit log
  `{actor, action, entity, before, after, occurred_at}`, **hash-chained and DB-immutable**, retained ≥ 7
  years (or longer if the Central Bank requires). The `X-Actor` (your user id) is propagated on every
  write so the audit attributes the change to you.
- **The Point Ledger is the customer-facing source of truth** and is append-only; the audit log is the
  *operational* record of admin actions — they are distinct.
- **Approval audit.** Retain the maker, checker, request ID, decision and public reference. Keep bank proof material out of operator logs. A new decision stores a fingerprint.
- **Drawings are replayable**: the seed and winner indices are stored, so any winner selection can be
  independently re-verified.

**BEP screen — Audit log viewer** (read-only; filter by actor/action/entity; each row shows the before/after
and the approval reference — the operational trail, distinct from the customer Point Ledger):


```mermaid
flowchart TD
    S0["BEP · Audit viewer"]
    S0 --> S1["Filter actor, action, entity and<br/>time interval"]
    S1 --> S2["Select a change and match approval<br/>reference"]
    S2 --> S3["Compare before and after values"]
    S3 --> S4["Export the approved record"]
```

| When | Actor | Action | Entity | Approval ref | Before -> After |
| --- | --- | --- | --- | --- | --- |
| 2026-05-31 09:14 | mgr-1 | RuleStatus:ACTIVE | rule 31 | approval-898 | DRAFT -> ACTIVE |
| 2026-05-30 16:02 | mgr-1 | RewardCreated | reward 88 | — | (null) -> DRAFT |
| 2026-05-26 11:48 | cs-1/cs-3 | Adjusted | member 42 | approval-899 | +1000 redeemable |

---

### Settlement and exceptions

At day close compare the bank statement with orders, holds and ledger entries using the [deployment reconciliation procedure](deployments/README.md). Check the cutoff in the bank calendar, original order IDs, currency and integer minor units. Route missing evidence, conflicts and unresolved transfers to operations. Repeat the comparison after new evidence arrives. A report alone cannot authorize a payout, release or adjustment.

## 15. Quick reference

### Admin BFF endpoints (`/api/loyalty/admin`)

| Area | Method & path | Role | Notes |
|---|---|---|---|
| Members | `GET /members?customerId=` | cs / readonly | Compatibility lookup |
| | `POST /v2/members/lookup` | cs / readonly | Compatibility lookup by external identity |
| | `GET /members/{memberId}` | cs / readonly | Compatibility detail |
| | `GET /members/{memberId}/programs/{programId}/ledger` | cs / readonly | Audit view (paged) |
| Approvals | `POST /approval-requests` | cs-maker | Adjustment under IAM (§3) |
| | `GET /approval-requests?status=&type=` | cs / campaign-manager / readonly | List |
| | `POST /approval-requests/{id}/confirm` | cs-checker | Apply or reject with decision proof |
| Earning | `GET /programs/{id}/earn-sources` | campaign-manager / readonly | |
| | `GET /programs/{id}/rules` | campaign-manager / readonly / cs-checker | |
| | `POST /programs/{id}/rules` | campaign-manager | Create DRAFT |
| | `POST /programs/{id}/rules/{ruleId}/dry-run` | campaign-manager / readonly | Side-effect-free |
| | `PATCH /rules/{ruleId}` | campaign-manager | ACTIVE opens approval. Publish a successor to replace active v2. |
| Rewards | `GET /reward-types` | campaign-manager / readonly | Compatibility catalogue |
| | `GET /programs/{id}/rewards` | campaign-manager / readonly | All statuses |
| | `POST /programs/{id}/rewards` | campaign-manager | Create DRAFT |
| | `PATCH /rewards/{rewardId}` | campaign-manager | DRAFT pauses and reprices, ACTIVE requests approval, ARCHIVED retires |
| Campaigns | `GET /programs/{id}/campaigns` | campaign-manager / readonly | |
| | `POST /programs/{id}/campaigns` | campaign-manager | Create DRAFT |
| | `PATCH /campaigns/{campaignId}` | campaign-manager | Transition |
| | `POST /campaigns/{campaignId}/drawings` | campaign-manager | |
| | `GET /drawings/{drawingId}/winners` | campaign-manager / readonly | |
| Fraud | `GET /fraud/alerts?programId=1` | fraud-ops | Program required with IAM |

### Additional program operations

Prefix every path below with `/programs/{programId}`. **Reviewers** here means campaign-manager, cs-checker and readonly. Admin also passes the role checks in its authorized programs. See the [API catalogue](supporting-artifacts/api-catalogue.md#32-loyalty-admin-bff-38-operations) for all routes.

| Operation | Role | Purpose |
|---|---|---|
| `POST /policies/simulate` | campaign-manager / readonly | Preview samples or history |
| `GET /policies/pending`, `GET /policies/limit-changes` | Reviewers | Check unresolved work and bank limits |
| `GET /policies/decisions`, `GET /policies/dependencies` | Reviewers | Inspect a decision or identify affected rules |
| `POST /policies/upgrades`, `POST /policies/upgrades/{id}/submit` | campaign-manager | Create an upgrade and submit it as its maker |
| `GET /policies/upgrades/{id}` | Reviewers | Inspect changes and receipt |
| `POST /expiry-conversions`, `GET /expiry-conversions/{id}` | campaign-manager creates, reviewers read | Review an earlier expiry |
| `GET /modules/catalog` | Reviewers | List granted versions |
| `POST /modules`, `GET /modules` | campaign-manager submits, manager and checker inspect | Register and review the package |
| `POST /modules/{action}` | cs-checker for `APPROVE`, admin for `GRANT`, `RETIRE`, `REVOKE` | Record a decision on one program grant |
| `PUT /workflows`, `GET /workflows/{requestId}` | admin configures, reviewers inspect | Route new proposals or reconcile an existing case |

### Approval types

`ADJUSTMENT` · `RULE_ACTIVATION` · `REWARD_CHANGE` · `FACT_UPGRADE` · `EXPIRY_CHANGE`

### Earn Sources (v1)

`CARD_SPEND` · `BILL_PAYMENT` · `FUND_TRANSFER` · `TOPUP` · `TERM_DEPOSIT_OPENED`

### Supported reward flows

`CASHBACK` · `BILL_PAYMENT_VOUCHER` · `THIRD_PARTY_VOUCHER` · `SWEEPSTAKES` · `TIER_BOOST`

### Lifecycles

- **Earning Rule** follows `DRAFT → ACTIVE → ARCHIVED` for v1. An active v2 policy changes by successor.
- **Reward** follows `DRAFT → ACTIVE → ARCHIVED` with an optional pause to a new draft and reapproval before retirement
- **Campaign:** `DRAFT → SCHEDULED → LIVE → ENDED → ARCHIVED`
- **Redemption** — `RESERVED` enters `FULFILLING` or `RECONCILING`. Terminal states are `COMMITTED`, `RELEASED` and `FAILED`.
- **Reservation** — `HELD` or `RECONCILING` settles as `COMMITTED` or `RELEASED`.

### Common error codes

`MISSING_APPROVAL` · `DSL_INVALID` · `INSUFFICIENT_BALANCE` · `INVENTORY_EXHAUSTED` · `STEP_UP_REQUIRED` ·
`BALANCE_NEGATIVE` · `TCS_NOT_ACCEPTED` · `CAP_EXCEEDED` · `UNAUTHORIZED` · `FORBIDDEN`

---

### Related documentation

- Domain vocabulary — [`CONTEXT.md`](domain-context.md)
- Architecture — [`enterprise-architect.md`](enterprise-architect.md)
- Edge API contracts — [`openapi/loyalty-admin-bff.yaml`](openapi/loyalty-admin-bff.yaml),
  [`openapi/loyalty-mobile-bff.yaml`](openapi/loyalty-mobile-bff.yaml)
- Component views — [`c4/`](https://github.com/batnam/rochallor-loyalty/tree/main/docs/c4) (incl. the BFF L3s and per-service designs)
- Earning DSL schema — [`dsl/schema/earning-rule.schema.json`](dsl/schema/earning-rule.schema.json) and
  [`dsl/examples/`](https://github.com/batnam/rochallor-loyalty/tree/main/docs/dsl/examples)

*For profile-specific values, see [bank deployment profiles](deployments/README.md).*
