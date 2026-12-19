# Rochallor Loyalty Platform — Operator User Guide

**Audience:** Bank Employee Portal (BEP) operators — loyalty program managers, customer-service staff,
fraud-ops, and admins who **configure and run** a loyalty Program day-to-day.

**Scope:** how to *set up and operate* the platform — Programs, tiers, earning rules, rewards,
redemption, campaigns, members, approvals. **Out of scope:** deployment, infrastructure, CI/CD, and
service internals (those live in [`enterprise-architect.md`](enterprise-architect.md), the
[C4 views](https://github.com/batnam/rochallor-loyalty/tree/main/docs/c4), and each service's `DETAILED-DESIGN.md`).

Use the Admin BFF for staff operations and the Mobile BFF for customer actions. The gateway prefixes below are examples. Set the service base URLs for your environment. All BEP and mobile screens in this guide are proposed wireframes. Use the [API catalogue](supporting-artifacts/api-catalogue.md) for available routes and the [deployment guide](deployments/README.md) for bank profiles. The lab uses synthetic credentials and accounts.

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

**Economic changes.** Manual adjustments, rule activation and reward activation need an
independent checker. Tier changes require a migration. To offer a new price through Admin,
create a new reward draft and follow §3.

**How the concepts fit together:**

<p align="center">
  <img src="images/user-guide-concept-map.svg" alt="Loyalty domain concept map">
</p>

```plantuml
@startuml user-guide-concept-map
title How the concepts fit together

skinparam shadowing false
skinparam defaultTextAlignment center
skinparam ranksep 30
skinparam nodesep 24
skinparam rectangle {
  BackgroundColor #0b4884
  FontColor #ffffff
  BorderColor #073661
  roundCorner 12
}
skinparam rectangle<<cfg>> {
  BackgroundColor #00897b
  BorderColor #00695c
}
skinparam rectangle<<flow>> {
  BackgroundColor #5d7a99
  BorderColor #3d5470
}

rectangle "Customer\n(bank account holder)" as cust
rectangle "Program\n(scheme: rules + tiers + rewards)" as prog
rectangle "Member\n(= Customer opted into a Program)" as mem
rectangle "Point Ledger\n(append-only; Redeemable + Qualifying)" as ledger
rectangle "Tier\n(Bronze / Silver / Gold)" as tier

rectangle "Earning Rules\n(DSL)" <<cfg>> as rules
rectangle "Reward catalogue" <<cfg>> as rewards
rectangle "Campaign + Drawing" <<cfg>> as camp

rectangle "EARNING\nevent -> Rule Engine -> Earned" <<flow>> as earn
rectangle "REDEMPTION\nreserve -> commit (Redeemed)" <<flow>> as redeem

cust --> mem : opt-in (accept T&Cs)
prog --> mem : defines roster
mem --> ledger : owns
ledger --> tier : Qualifying balance\ncrosses threshold

prog .down.> rules : you configure
prog .down.> rewards : you configure
prog .down.> camp : you configure

rules --> earn : drive
earn --> ledger : writes Earned (Redeemable & Qualifying)
mem --> redeem : spends on a Reward
rewards --> redeem : priced in points
redeem --> ledger : writes Redeemed
camp --> earn : bonus points (linked rule)
camp --> redeem : sweepstakes entry

@enduml
```

---

## 2. Access, roles & authentication

In a deployment with bank IAM enabled, Admin verifies the employee bearer through the bank context service. It derives the operator, roles and permitted programs from the result. Never send `userId` or `roles` query parameters with a bearer. In the isolated local fixture without IAM those parameters supply the test identity. The fixture must stay private.

| Role | Can do |
|---|---|
| `loyalty-readonly` | Permitted reads within the assigned scope. |
| `loyalty-cs-maker` | Member lookup/ledger; **raise** adjustments and other approval requests. |
| `loyalty-cs-checker` | Read permitted records and confirm or reject another operator’s request. |
| `loyalty-campaign-manager` | Author earning rules, rewards, campaigns, drawings (create/dry-run/transition). |
| `loyalty-fraud-ops` | View fraud alerts. |
| `loyalty-admin` | **Wildcard** — passes every role gate. Use sparingly (break-glass / platform admin). |

A missing/invalid token → `401`. Authenticated but lacking the role → `403`.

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
# Read (GET):
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/programs/1/rules"

# Request activation of an existing draft as the campaign manager.
curl -s -X PATCH "$ADMIN/rules/31" -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"status":"ACTIVE"}'
# → 202 with requestId and status PENDING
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

<p align="center">
  <img src="images/user-guide-ui-shell.svg" alt="BEP Loyalty Admin shell mockup">
</p>

```plantuml
@startsalt user-guide-ui-shell
{
  {* Bank Employee Portal | Loyalty Admin | Program: ^RDB_REWARDS^ | (.) j.doe — campaign-manager | [ Sign out ] }
  .
  {
    {T
     + Loyalty Admin
     ++ Members
     ++ Approvals
     ++ Earning Rules
     ++ Rewards
     ++ Campaigns
     ++ Fraud Alerts
    } |
    {
      "Welcome, j.doe"
      .
      "Roles:  loyalty-campaign-manager"
      "Program scope:  RDB_REWARDS"
      ==
      .
      "Pick a section on the left."
      "Sections needing a role you don't hold are greyed out (403 on access)."
    }
  }
}
@endsalt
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

**List what you've raised** (the bank's workflow is the authoritative inbox; this is Loyalty's copy):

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

**BEP screen — Approvals** (raise on the left; the list shows requests Loyalty has raised — the bank's
workflow is the authoritative inbox):

<p align="center">
  <img src="images/user-guide-ui-approval.svg" alt="BEP Approvals screen mockup">
</p>

```plantuml
@startsalt user-guide-ui-approval
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Approvals }
  .
  {/ Raise request | Raised by Loyalty }
  .
  {
    Type        | ^ADJUSTMENT^
    .
    "Payload"
    {
      Member        | "42"
      Program       | "1"
      d Redeemable  | "+1000"
      d Qualifying  | "0"
      Reason        | "Goodwill — dropped call"
      Case ref      | "CS-2026-8841"
    }
  }
  ~~
  "Submit -> POST /approval-requests. BEP's workflow approves (4-eyes, caps); Loyalty applies on confirm."
  ==
  {#
   id  | Type           | Status   | Raised by | Created
   900 | ADJUSTMENT     | PENDING  | cs-1      | 2026-05-31
   901 | REWARD_CHANGE  | PENDING  | mgr-1     | 2026-05-31
   898 | RULE_ACTIVATION| APPLIED  | mgr-1     | 2026-05-30
  }
  .
  [ Submit for approval ] | [ Refresh ]
}
@endsalt
```

> **Activation.** An Admin PATCH to `ACTIVE` opens an approval and returns HTTP 202. The resource stays in draft until the checker approves it and the owner applies the expected version. An archive request applies directly. Never put a decision credential in a draft.

---

## 4. Standing up a new Program (end-to-end)

Program IDs, codes, activation dates, currency, time zone and the identity mapping belong to the deployment. Review changes with the owner of Core migrations. Provision the program and tier ladder before opening enrollment. Use the lab runner to exercise A with one program, B with three and C with two.

**Setup sequence**

<p align="center">
  <img src="images/user-guide-setup-flow.svg" alt="New-Program setup sequence">
</p>

```plantuml
@startuml user-guide-setup-flow
title Standing up a new Program — setup sequence

skinparam shadowing false
skinparam activity {
  BackgroundColor #0b4884
  FontColor #ffffff
  BorderColor #073661
  DiamondBackgroundColor #5d7a99
  DiamondFontColor #ffffff
}

start
:**§4.1** Migration —\ninsert Program + Tier ladder\n(NOT a BEP operation);
note right: chooses qualifying metric\n+ default expiry
:**§4.2** Confirm Earn Source catalogue\n(GET /programs/{id}/earn-sources);
:**§4.3** Author Earning Rule(s)\nDRAFT -> dry-run -> activate\n(RULE_ACTIVATION approval);
:**§7** Author Reward catalogue\nDRAFT -> activate\n(REWARD_CHANGE approval);
:**§11** Publish T&Cs v1 to the app;
:**§9** (optional) configure launch Campaign;
:**§4.4** Enable opt-in in the mobile app;
stop
@enduml
```

### 4.1 Create the Program + tier ladder (migration)

1. Validate the [deployment profile](deployments/README.md) and its bank ID, identity source, calendar and currency. A profile change alone cannot move member balances.
2. Apply the reviewed Core migrations. Check the `program` and `tier` rows, the effective date, consent version, thresholds and expiry terms. Each program needs its own member record per customer.
3. Run the profile checks including a purchase before enrollment, duplicate delivery and refund. Confirm program separation before opening access.

**Qualifying Metric** decides how the tier counter is computed over time — pick one:

| Value | Behaviour |
|---|---|
| `LIFETIME` | Cumulative forever — tier is sticky. |
| `ROLLING_12_MONTHS` | Trailing 12-month window — re-evaluated on each member's anniversary. **(v1 default)** |
| `CALENDAR_YEAR` | Annual reset. |

### 4.2 Confirm the Earn Source catalogue

Earn Sources are the categories of activity that *can* award points. The v1 catalogue is seeded and
shared across Programs; confirm what's available before authoring rules:

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/programs/2/earn-sources"
```

Seeded v1 sources: `CARD_SPEND`, `BILL_PAYMENT`, `FUND_TRANSFER`, `TOPUP`, `TERM_DEPOSIT_OPENED`
(plus `MANUAL_ADJUSTMENT`, which is the maker-checker path, not event-driven). Adding a *brand-new* source
is an engineering task (it needs an inbound event channel); activating an existing one is config.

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

<p align="center">
  <img src="images/user-guide-ui-optin.svg" alt="Mobile opt-in screen mockup">
</p>

```plantuml
@startsalt user-guide-ui-optin
{+
  "HBP Mobile   ·   Rewards"
  ==
  "Join RDB Core Rewards"
  .
  "Earn points on card spend, bill payments and more."
  "Redeem for cashback, vouchers and prize draws."
  ~~
  [X] "I accept the Terms & Conditions (v1)"
  .
  [        Join now        ]
  ==
  "After joining: you're a BRONZE member with 0 points."
}
@endsalt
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

<p align="center">
  <img src="images/user-guide-ui-tier.svg" alt="BEP Tier ladder screen mockup">
</p>

```plantuml
@startsalt user-guide-ui-tier
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Tier Ladder }
  .
  {#
   Tier   | Ordinal | Qualifying threshold | Expiry override
   BRONZE | 1       | 0                    | (inherits 24 mo)
   SILVER | 2       | 50000                | 36 months
   GOLD   | 3       | 200000               | 60 months
  }
  ~~
  "Threshold / benefit changes are economic — Submit raises a TIER_CHANGE approval."
  ==
  Edit tier ^SILVER^
  .
  Qualifying threshold | "40000"
  Expiry override (mo) | "36"
  .
  [ Submit for approval (TIER_CHANGE) ] | [ Cancel ]
}
@endsalt
```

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

> **Multiple rules, same source.** Allowed (e.g. base rate + a campaign bonus). Each matching rule fires
> independently and writes its own ledger entry (`Rule Conflict` is resolved by **summing**), so awards
> are individually auditable and reversible.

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

Dry-run replays the rule against **historical events** using the *same interpreter* the live engine uses —
no points are awarded, no side effects. Use it to sanity-check reach and cost:

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -X POST "$ADMIN/programs/1/rules/31/dry-run" -d '{ "eventReplayWindow": "P30D" }'
# → 200 { "matchedEvents": 14213, "totalQualifying": 982140, "totalRedeemable": 982140 }
```

**BEP screen — Earning-Rule decision-table editor** (the decision table maps 1:1 to the DSL rows; the
Raw JSON tab is the power-user escape hatch; Validate runs the same schema check as save; Dry-run replays
history with no side effects):

<p align="center">
  <img src="images/user-guide-ui-rule.svg" alt="BEP Earning-Rule editor mockup">
</p>

```plantuml
@startsalt user-guide-ui-rule
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Earning Rules > Card-spend tiered }
  .
  {
    Rule name   | "Card-spend tiered MCC                          "
    Earn source | ^CARD_SPEND^
    Status      | "DRAFT · v1                                     "
  }
  ==
  Hit policy ^FIRST^    Rounding ^FLOOR^    [X] Apply tier multiplier
  .
  {#
   row | when mcc        | when currency | when amount | earn | per | points
   1   | in [5812,5813]  | = USD         | *           | RATE | 1   | 3
   2   | in [5411,5422]  | = USD         | *           | RATE | 1   | 2
   3   | *               | = USD         | >= 1        | RATE | 1   | 1
  }
  .
  [ + Add row ] | [ - Remove ] | [ Move up ] | [ Move down ]
  ==
  Caps     perEventMax | "500"    perMemberPerDay | "1000"
  .
  {/ Decision table | Raw JSON (advanced) }
  .
  [ Validate against schema ] | "schema: OK — 0 errors"
  ~~
  Dry-run replay ^last 30 days^   [ Run dry-run ]
  .
  Matched events | "12,403"     Points | "1.84M"     Est. cost | "$1,840"
  ==
  [ Save draft ] | [ Submit for approval (RULE_ACTIVATION) ] | [ Archive ]
}
@endsalt
```

### 6.5 Activate (approval-gated) or archive

Submit the activation request and follow §3. Archive only when retiring the rule.

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -X PATCH "$ADMIN/rules/31" -d '{"status":"ACTIVE"}'
# → 202 with a pending RULE_ACTIVATION request
# To retire a rule, use the same route with {"status":"ARCHIVED"}.
```

**Rule lifecycle:** `DRAFT → ACTIVE → ARCHIVED`. You cannot go back to `DRAFT`.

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

> The broader catalogue (`MATERIAL_GOODS`, `CHARITY_DONATION`, `TIER_BOOST`, …) is defined in
> [`CONTEXT.md`](domain-context.md) and enabled per deployment; the four above are wired in v1.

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

<p align="center">
  <img src="images/user-guide-ui-reward.svg" alt="BEP Reward editor mockup">
</p>

```plantuml
@startsalt user-guide-ui-reward
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Rewards }
  .
  {
    {T
     + Rewards
     ++ USD 5 Cashback     (DRAFT)
     ++ Coffee Voucher     (ACTIVE)
     ++ Sweepstakes Entry  (ACTIVE)
    } |
    {
      Reward name | "USD 5 Cashback                         "
      Reward type | ^CASHBACK^
      Status      | "DRAFT · rev 1                          "
      Point cost  | "5000                                   "
      ==
      "Fulfillment params (CASHBACK)"
      {
        amount   | "5.00                                   "
        currency | ^USD^
      }
      --
      "Eligibility gates"
      {
        Min tier       | ^SILVER^
        Per-member cap | "2 / month                         "
        Validity       | "2026-06-01 .. 2026-12-31           "
      }
      --
      "Inventory"
      {
        [X] Limited stock
        Total | "1000"   Remaining | "1000"
      }
      ==
      [ Save draft ] | [ Submit for approval (REWARD_CHANGE) ] | [ Archive ]
    }
  }
}
@endsalt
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
- A verified payment commits the hold. A confirmed decline or cancellation before dispatch allows release. A voucher arriving after timeout goes to separate review.

**Mobile screen — Redeem a reward**

<p align="center">
  <img src="images/user-guide-ui-redeem.svg" alt="Mobile redeem screen mockup">
</p>

```plantuml
@startsalt user-guide-ui-redeem
{+
  "HBP Mobile   ·   Rewards"
  ==
  "USD 5 Cashback"
  "Cost:  5,000 pts"
  .
  "Your redeemable balance:  12,000 pts"
  "Tier:  Gold"
  ~~
  "High-value redemption — confirm with transaction PIN"
  PIN | "* * * *"
  .
  [          Redeem now          ]
  ==
  "Status:  COMPLETED   (ref PH-TXN-1182)"
  "USD 5.00 credited to your CASA"
}
@endsalt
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

<p align="center">
  <img src="images/user-guide-ui-campaign.svg" alt="BEP Campaign editor mockup">
</p>

```plantuml
@startsalt user-guide-ui-campaign
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Campaigns }
  .
  {/ Campaign | Drawing | Winners }
  .
  {
    Campaign name | "Dining Double Points May                      "
    Window from   | "2026-05-01                                    "
    Window to     | "2026-05-31                                    "
    Status        | ^DRAFT^
    Linked rule   | ^Dining 2x bonus (COLLECT)^ | [ Open rule ]
  }
  ==
  "Drawing (sweepstakes)"
  {
    Scheduled draw | "2026-06-01 12:00                             "
    Selection      | ^SEEDED_RNG^
    Prize          | ^USD 1,000 Cashback x 3 winners^
    [X] One entry per member
  }
  ==
  [ Save draft ] | [ Schedule ] | [ Activate ] | [ End ]
}
@endsalt
```

### 9.2 Transition a campaign

`DRAFT → SCHEDULED → LIVE → ENDED → ARCHIVED`:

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
  "allowMultipleEntries": false
}'
# → 201 { "drawingId": 7, "status": "OPEN", ... }
```

Members **enter** a drawing by redeeming a `SWEEPSTAKES` reward (§7) — not via this API. At `scheduledAt`
the platform selects winners with an **auditable seeded RNG** (the seed + winner index are recorded so a
draw is fully replayable).

### 9.4 Review winners

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/drawings/7/winners"
# → [ { "winnerId": 1, "memberId": 42, "seedHex": "…", "winnerIndex": 0, "drawnAt": "…" }, ... ]
```

**BEP screen — Winners (audit, read-only)** — the seed + winner indices are stored so a draw is fully
replayable:

<p align="center">
  <img src="images/user-guide-ui-winners.svg" alt="BEP Drawing winners audit mockup">
</p>

```plantuml
@startsalt user-guide-ui-winners
{
  {* Program: ^RDB_REWARDS^ | Campaigns > Dining Double Points May > Winners }
  .
  Drawing | "#7"     Status | "COMPLETED"     Drawn at | "2026-06-01 12:00"
  ==
  {#
   rank | Member | Winner index | Seed (hex) | Prize            | Fulfilled
   1    | 100482 | 38211        | a3f1…9c    | USD 1,000 Cash   | yes
   2    | 100777 | 11904        | a3f1…9c    | USD 1,000 Cash   | yes
   3    | 101559 | 70233        | a3f1…9c    | USD 1,000 Cash   | pending
  }
  ~~
  "Re-verify: seed a3f1…9c + HMAC secret deterministically reproduces these indices."
  ==
  [ Export audit ] | [ Re-verify selection ]
}
@endsalt
```

---

## 10. Member servicing — lookup, ledger, manual adjustments

### 10.1 Find a member

In protected mode use the member and program from the authorized case to read the ledger in §10.3. Unscoped search and detail calls are denied. For isolated compatibility testing, use a numeric CIF with `GET /members?customerId=1001` or a string identity with the following request. Pass the configured fixture identity only in the local stack.

```bash
curl -s -H "Content-Type: application/json" -X POST \
  "$ADMIN/v2/members/lookup?userId=fixture&roles=loyalty-readonly" \
  -d '{"source":"BANK_A","externalId":"00123"}'
```

### 10.2 Member detail (enrolled programs, balances, tier)

```bash
curl -s "$ADMIN/members/42?userId=fixture&roles=loyalty-readonly"  # compatibility only
# → { "memberId": 42, "customerId": 1001,
#     "programs": [ { "programId": 1, "programCode": "RDB_REWARDS", "status": "ACTIVE",
#                     "redeemableBalance": 12000, "qualifyingBalance": 80000,
#                     "tcsVersionAccepted": 1 } ] }
```

### 10.3 Audit the Point Ledger

The ledger is **append-only** — corrections are new compensating entries, never edits. The audit view shows
every movement with its `entryType`, deltas, source, and (for adjustments) maker/checker:

```bash
curl -s -H "Authorization: Bearer $TOKEN" "$ADMIN/members/42/programs/1/ledger?limit=50"
# → { "items": [ { "entryType": "Earned",   "redeemableDelta": 120, "sourceRef": "evt-…:rule-31", ... },
#                { "entryType": "Redeemed", "redeemableDelta": -5000, "sourceRef": "redemption-…", ... },
#                { "entryType": "Adjusted", "redeemableDelta": 1000, "makerUserId": "cs-1",
#                  "checkerUserId": "cs-sup-3", "reason": "Goodwill", ... } ],
#     "nextCursor": null }
```

Entry-type effects: `Earned`(+qualifying,+redeemable), `Redeemed`(0,−), `Expired`(−,−), `Reversed`(−,−),
`Adjusted`(configurable per entry).

**BEP screen — Member detail** (balances + tier header, the append-only Ledger tab, and an Adjust tab that
raises an `ADJUSTMENT` approval):

<p align="center">
  <img src="images/user-guide-ui-member.svg" alt="BEP Member detail + ledger mockup">
</p>

```plantuml
@startsalt user-guide-ui-member
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Members > 42 }
  .
  Member 42 | "customer 1001 · ACTIVE · Tier: GOLD"
  .
  Redeemable | "12,000 pts"     Qualifying | "80,000 pts"     T&Cs accepted | "v1"
  ==
  {/ Ledger | Adjust }
  .
  {#
   Type     | qDelta | rDelta | Source         | When
   Earned   | 120    | 120    | evt-…:rule-31  | 2026-05-20
   Redeemed | 0      | -5000  | redemption-7781| 2026-05-22
   Adjusted | 0      | +1000  | CS-2026-8841   | 2026-05-26
  }
  ~~
  "Ledger is append-only. The Adjust tab raises an ADJUSTMENT approval (maker-checker via BEP)."
  ==
  [ Raise adjustment ] | [ Export ledger ]
}
@endsalt
```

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

<p align="center">
  <img src="images/user-guide-ui-tcs.svg" alt="BEP T&Cs version publish mockup">
</p>

```plantuml
@startsalt user-guide-ui-tcs
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Terms & Conditions }
  .
  Current version | "v1   (published 2025-11-01)"
  .
  {#
   Version | Published   | Members on this version
   v1      | 2025-11-01  | 248,910
  }
  ==
  "Publish new version"
  {
    New version    | "2"
    Effective from | "2026-07-01"
    Grace window   | "30 days  (earn allowed, redeem blocked)"
    Document       | "tcs-v2-en.pdf  ·  tcs-v2-km.pdf" | [ Upload ]
  }
  ~~
  "Submit raises a TCS_VERSION approval. On apply, members are flagged for re-acceptance."
  ==
  [ Submit for approval (TCS_VERSION) ] | [ Cancel ]
}
@endsalt
```

**Mobile screen — Re-accept updated T&Cs** (shown during the grace window; redemption stays blocked until
accepted):

<p align="center">
  <img src="images/user-guide-ui-tcs-accept.svg" alt="Mobile T&Cs re-acceptance mockup">
</p>

```plantuml
@startsalt user-guide-ui-tcs-accept
{+
  "HBP Mobile   ·   Rewards"
  ==
  "Updated Terms & Conditions (v2)"
  .
  "We've updated the Rewards terms."
  "You can keep earning for 23 more days,"
  "but redemption is paused until you accept."
  ~~
  [ View full terms (PDF) ]
  .
  [X] "I accept the updated Terms & Conditions (v2)"
  .
  [        Accept & continue        ]
  ==
  "After accepting: redemption is unlocked again."
}
@endsalt
```

---

## 12. Point expiry

Expiry is **fixed-from-earn-date with FIFO consumption**:

- Each `Earned` entry carries `expires_at = earned_at + programExpiryMonths` (v1 default **24 months**).
- The value is **snapshotted at earn time** — later changes to Program/tier config never retroactively
  re-date already-earned points.
- Redemptions consume the **oldest** cohorts first (FIFO).
- A nightly per-Program job writes `Expired` ledger entries for unconsumed expired cohorts.
- **Tier Expiry Override** (§5) can lengthen or disable expiry for a tier (e.g. Gold = no expiry).

Members see soonest-expiring cohorts in the app via `GET /me/programs/{id}/expiring-points`; there is no
operator action required for normal expiry — it is automatic.

**Mobile screen — Points expiring soon** (customer-facing; soonest cohort first, so members can redeem
before they lose value):

<p align="center">
  <img src="images/user-guide-ui-expiring.svg" alt="Mobile expiring-points screen mockup">
</p>

```plantuml
@startsalt user-guide-ui-expiring
{+
  "HBP Mobile   ·   Points expiring"
  ==
  "Redeemable balance:  12,000 pts"
  "Tier:  Gold  (expiry extended to 60 months)"
  ~~
  {#
   Amount      | Expires on
   2,000 pts   | 2026-07-31
   3,500 pts   | 2026-09-30
   6,500 pts   | 2027-01-15
  }
  .
  "Points are used oldest-first when you redeem (FIFO)."
  ==
  [        Browse rewards        ]
}
@endsalt
```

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

<p align="center">
  <img src="images/user-guide-ui-fraud.svg" alt="BEP Fraud alerts screen mockup">
</p>

```plantuml
@startsalt user-guide-ui-fraud
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Fraud Alerts | role: fraud-ops }
  .
  Filter program ^RDB_REWARDS^   [ Refresh ]
  .
  {#
   Member | Anomaly             | Observed | Threshold | Detected
   42     | EARN_VELOCITY_SPIKE | 12.5 /h  | 5.0 /h    | 2026-05-31 09:14
   1188   | EARN_VELOCITY_SPIKE | 7.2 /h   | 5.0 /h    | 2026-05-31 08:50
  }
  ~~
  "Degraded-availability feature — alerts may lag during a bridge restart."
  ==
  [ Open member ] | [ Export ]
}
@endsalt
```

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

<p align="center">
  <img src="images/user-guide-ui-audit.svg" alt="BEP Audit log viewer mockup">
</p>

```plantuml
@startsalt user-guide-ui-audit
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Audit Log }
  .
  Actor ^all^   Action ^all^   Entity ^all^   From "2026-05-01"   To "2026-05-31"   [ Search ]
  ==
  {#
   When             | Actor      | Action            | Entity        | Approval ref | Before -> After
   2026-05-31 09:14 | mgr-1      | RuleStatus:ACTIVE | rule 31       | approval-898 | DRAFT -> ACTIVE
   2026-05-30 16:02 | mgr-1      | RewardCreated     | reward 88     | —            | (null) -> DRAFT
   2026-05-26 11:48 | cs-1/cs-3  | Adjusted          | member 42     | approval-899 | +1000 redeemable
  }
  ~~
  "Hash-chained + DB-immutable · retained >= 7 years · maker/checker recorded for adjustments."
  ==
  [ View row detail (before/after JSON) ] | [ Export (WORM archive) ]
}
@endsalt
```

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
| | `GET /programs/{id}/rules` | campaign-manager / readonly | |
| | `POST /programs/{id}/rules` | campaign-manager | Create DRAFT |
| | `POST /programs/{id}/rules/{ruleId}/dry-run` | campaign-manager / readonly | Side-effect-free |
| | `PATCH /rules/{ruleId}` | campaign-manager | ACTIVE = approval-gated; ARCHIVED direct |
| Rewards | `GET /reward-types` | campaign-manager / readonly | Compatibility catalogue |
| | `GET /programs/{id}/rewards` | campaign-manager / readonly | All statuses |
| | `POST /programs/{id}/rewards` | campaign-manager | Create DRAFT |
| | `PATCH /rewards/{rewardId}` | campaign-manager | ACTIVE opens approval, ARCHIVED retires |
| Campaigns | `GET /programs/{id}/campaigns` | campaign-manager / readonly | |
| | `POST /programs/{id}/campaigns` | campaign-manager | Create DRAFT |
| | `PATCH /campaigns/{campaignId}` | campaign-manager | Transition |
| | `POST /campaigns/{campaignId}/drawings` | campaign-manager | |
| | `GET /drawings/{drawingId}/winners` | campaign-manager / readonly | |
| Fraud | `GET /fraud/alerts?programId=1` | fraud-ops | Program required with IAM |

### Approval types

`ADJUSTMENT` · `RULE_ACTIVATION` · `REWARD_CHANGE`

### Earn Sources (v1)

`CARD_SPEND` · `BILL_PAYMENT` · `FUND_TRANSFER` · `TOPUP` · `TERM_DEPOSIT_OPENED` · (`MANUAL_ADJUSTMENT`)

### Reward Types (v1 wired)

`CASHBACK` · `BILL_PAYMENT_VOUCHER` · `THIRD_PARTY_VOUCHER` (async) · `SWEEPSTAKES`

### Lifecycles

- **Earning Rule** follows `DRAFT → ACTIVE → ARCHIVED`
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
