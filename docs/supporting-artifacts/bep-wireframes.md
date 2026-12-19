# Rochallor Loyalty Platform — BEP UX Wireframes

The drawings below illustrate the bank portal. The working [Policy Studio](../dsl/business-policies.md) is served at `/policy-studio/index.html` by Admin BFF. It supports same-origin embedding, a decision table, expressions, simulation, shared fact proposals, approval review and decision lookup. The [operator guide](../USER-GUIDE.md) describes the other administrative actions.


> **Artifact §10.4** of [`enterprise-architect.md`](../enterprise-architect.md#104-supporting-artifacts-to-build).
> Low-fidelity wireframes for the Bank Employee Portal (BEP) admin screens, as PlantUML `salt` diagrams-as-code (Earning-Rule decision-table editor, Reward catalogue editor, Campaign editor, and Raise-adjustment). They render the contracts already defined: the **Earning-Rule decision-table editor** maps to the DSL grammar in [`sample-dsl-library.md`](sample-dsl-library.md); all are backed by [`loyalty-admin-bff`](api-catalogue.md). **Maker-checker is delegated to BEP's existing Approval Workflow**, while Core records proposals, decisions and their application status. These are layout/interaction proposals, not visual design.

---

## 0. BEP shell conventions (apply to every screen)

- **Employee access.** Admin verifies bearer context when bank IAM is enabled. Derive permissions from the returned roles and program grants.
- **Program selector.** Offer only granted programs. Keep the selected program visible through submission, approval and ledger review. Global member lookup and reward-type listing are unavailable in protected mode.
- **Every write is audit-logged** (`<svc>_audit_log`: actor, action, before/after JSON, ≥7yr) — §7.4.
- **Program lifecycle (create/activate/sunset/close) is *not* in BEP** — it is a migration. These screens *configure* an existing Program.

---

## 1. Earning-Rule decision-table editor

**Role:** `loyalty-campaign-manager` / `loyalty-admin`. **Backs:** `GET/POST /programs/{id}/rules`, `POST /programs/{id}/rules/{ruleId}/dry-run`, `PATCH /rules/{ruleId}`. **Renders:** the decision-table DSL ([schema](../dsl/schema/earning-rule.schema.json)).

<p align="center">
  <img src="../images/bep-wireframes.svg" alt="">
</p>

```plantuml
@startsalt
{
  {* File | Edit | View | Program: ^RDB_REWARDS^ }
  .
  "Loyalty Admin   >   Earning Rules   >   Dining & Grocery Accelerator"
  .
  {
    Rule name      | "Dining & Grocery Accelerator                       "
    .
    Earn source    | ^CARD_SPEND^
    Status         | "DRAFT  ·  v3                                       "
    .
    Effective from | "2026-06-01                                         "
    Effective to   | "2026-12-31                                         "
  }
  ==
  .
  Hit policy ^FIRST^        Rounding ^FLOOR^        [X] Apply tier multiplier
  .
  {#
   #  | when mcc          | when currency  | when amount  | earn  | per | points
   1  | in [5812, 5813]   | = USD          | *            | RATE  | 1   | 3
   2  | in [5411, 5422]   | = USD          | *            | RATE  | 1   | 2
   3  | *                 | = USD          | >= 1         | RATE  | 1   | 1
  }
  .
  [ + Add row ] | [ - Remove ] | [ Move up ] | [ Move down ]
  ==
  .
  Caps
  {
    perEventMax       | "500                                "
    perMemberPerDay   | "1000                               "
    .
    perMemberPerMonth | "                                    "
    perMemberPerRule  | "                                    "
  }
  ~~
  .
  {/ Decision table | Raw JSON (advanced) }
  .
  [ Validate against schema ] | "schema: OK — 0 errors                  "
  ~~
  .
  Dry-run  replay ^last 30 days^        [ Run dry-run ]
  .
  {
    Matched events | "12,403                              "
    Points         | "1.84M                               "
    Est. cost      | "$1,840                              "
  }
  ==
  .
  [ Save draft ] | [ Submit for approval ] | [ Cancel ]
}
@endsalt
```

**Notes.** Decision-table-first authoring with a **Raw JSON** tab as the power-user escape hatch — both produce the same canonical JSON. **Validate against schema** runs the same JSON-Schema check as save (a bad rule fails here, not in production). **Dry-run** replays historical events with no side effects and surfaces the **cost estimate** (the zero-fee economics gate, R5). Lifecycle `DRAFT → ACTIVE → ARCHIVED`; **Submit for approval** raises a `RULE_ACTIVATION` approval-request to **BEP's Approval Workflow** — economic activation is approval-gated and applies on `confirm`.

---

## 2. Reward catalogue editor

**Role:** `loyalty-admin`. **Backs:** `GET /reward-types`, `GET/POST /programs/{id}/rewards`, `PATCH /rewards/{rewardId}`.

<p align="center">
  <img src="../images/bep-wireframes_001.svg" alt="">
</p>

```plantuml
@startsalt
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Rewards }
  .
  {
    {T
     + Rewards
     ++ $5 Cashback         (ACTIVE)
     ++ 10,000pt Voucher    (ACTIVE)
     ++ Sweepstakes Entry   (ACTIVE)
     ++ $10 Cashback        (DRAFT)
    } |
    {
      Reward name    | "$5 Cashback                                "
      .
      Reward type    | ^CASHBACK^
      Status         | "DRAFT · rev 1                              "
      .
      Point cost     | "5000                                       "
      ==
      .
      "Fulfillment params (CASHBACK)"
      {
        amount       | "5.00                                       "
        currency     | ^USD^
        target       | ^Primary CASA^
      }
      --
      .
      "Eligibility gates"
      {
        Min tier         | ^Silver^
        Segment          | ^All^
        .
        Tenure ≥ months  | "0                                      "
        Currency         | ^USD^
        .
        Per-member cap   | "2 / month                              "
        Validity         | "2026-06-01 .. 2026-12-31               "
      }
      --
      .
      "Inventory"
      {
        [X] Limited stock
        Total            | "1000                                   "
        Remaining        | "1000                                   "
      }
      ==
      .
      [ Save draft ] | [ Activate ] | [ Archive ]
    }
  }
}
@endsalt
```

**Notes.** Reward types are seeded platform config (`reward_type`); the **Fulfillment params** panel is driven by the selected type's `parameter_schema`. **Eligibility gates** map 1:1 to `reward_eligibility` (tier/segment/tenure/currency/per-member cap/validity). **Limited stock** binds to `reward_inventory` with atomic decrement (no oversell). A reward becomes **immutable once redeemed against** — edits create a new `reward_revision`.

---

## 3. Campaign editor (Campaign · Drawings · Winners)

**Role:** `loyalty-campaign-manager`. **Backs:** `GET/POST /programs/{id}/campaigns`, `PATCH /campaigns/{id}`, `POST /campaigns/{id}/drawings`, `GET /drawings/{id}/winners`.

<p align="center">
  <img src="../images/bep-wireframes_002.svg" alt="">
</p>

```plantuml
@startsalt
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Campaigns }
  .
  {/ Campaign | Drawings | Winners }
  .
  {
    Campaign name        | "Ramadan Dining Boost                      "
    .
    Window from          | "2026-06-01                                "
    Window to            | "2026-06-30                                "
    .
    Status               | ^DRAFT^
    Target segment       | ^All members^
    --
    .
    Linked earning rule  | ^Dining 3x Bonus (campaign)^ | [ Open rule ]
  }
  ==
  .
  "Drawing (sweepstakes)"
  .
  {
    Scheduled draw       | "2026-07-01 12:00                          "
    Selection            | ^SEEDED_RNG^
    .
    Entry window from    | "2026-06-01                                "
    Entry window to      | "2026-06-30                                "
    .
    Prize                | ^$50 Cashback × 5 winners^
    .
    [X] One entry per member
  }
  ==
  .
  [ Save draft ] | [ Schedule ] | [ Activate ] | [ End ]
}
@endsalt
```

**Winners tab** (read-only, audit) lists the immutable `winner_record`s so a draw can be independently re-verified:

<p align="center">
  <img src="../images/bep-wireframes_003.svg" alt="">
</p>

```plantuml
@startsalt
{
  {* Program: ^RDB_REWARDS^ | Campaigns > Ramadan Dining Boost > Winners }
  .
  {
    Drawing    | "#4471                                          "
    Status     | "COMPLETED                                      "
    Drawn at   | "2026-07-01 12:00                               "
  }
  ==
  .
  {#
   #  | Member    | Winner index   | Seed (hex)         | Prize           | Fulfilled
   1  | 100482    | 38211          | a3f1…9c            | $50 Cashback    | yes
   2  | 100777    | 11904          | a3f1…9c            | $50 Cashback    | yes
   3  | 101559    | 70233          | a3f1…9c            | $50 Cashback    | pending
  }
  .
  "Re-verify: seed a3f1…9c + HMAC secret reproduces these indices."
  ==
  .
  [ Export audit ] | [ Re-verify selection ]
}
@endsalt
```

**Notes.** Campaign lifecycle `DRAFT → SCHEDULED → LIVE → ENDED → ARCHIVED`; drawing selection defaults to `SEEDED_RNG`. The Winners tab makes the **fairness audit** operable — the seed + HMAC secret deterministically reproduce the winner indices (threat-model T-12). Prize fulfilment reuses the standard reward pipeline (§4.6.5).

---

## 4. Raise adjustment → BEP approval inbox

A CS maker can raise an adjustment. A campaign manager requests rule or reward activation. An independent CS checker confirms or rejects it. The operator must have access to the target program.

List requests through `GET /approval-requests?status=PENDING`. Display `APPLYING` while the owner’s response is uncertain. Show `REVIEW` separately. BEP routes decisions and Core independently enforces the maker and checker distinction.

<p align="center">
  <img src="../images/bep-wireframes_004.svg" alt="">
</p>

```plantuml
@startsalt
{
  {* Program: ^RDB_REWARDS^ | Loyalty Admin > Members > 100482 > Adjust }
  .
  "Raise a manual adjustment (routes to BEP approval)"
  .
  {
    Member         | "100482                                       "
    Program        | "RDB_REWARDS                                  "
    .
    d Redeemable   | "+250                                         "
    d Qualifying   | "0                                            "
    .
    Reason         | "Goodwill — app outage 2026-05-26             "
    Case ref       | "CS-9921                                      "
  }
  ~~
  .
  "Submit -> POST /approval-requests { type: ADJUSTMENT, payload }."
  "Routing, 4-eyes and caps live in BEP's approval inbox; Loyalty applies on confirm."
  ==
  .
  [ Submit for approval ] | [ Open member ledger ] | [ Cancel ]
}
@endsalt
```

**Decision evidence.** Send the bank proof only to the confirmation endpoint. Display the public `approval-<id>` reference. For interrupted activation, let the original checker retry with the same evidence. Hide credentials from the audit screen.

---

## 5. Screen → endpoint / role traceability

| Screen | Role(s) | admin-bff endpoints |
|---|---|---|
| Earning-Rule editor | campaign-manager / admin | `GET·POST /programs/{id}/rules`, `POST …/dry-run`, `PATCH /rules/{id}` |
| Reward catalogue | admin | `GET /reward-types`, `GET·POST /programs/{id}/rewards`, `PATCH /rewards/{id}` |
| Campaign editor | campaign-manager | `GET·POST /programs/{id}/campaigns`, `PATCH /campaigns/{id}`, `POST /campaigns/{id}/drawings`, `GET /drawings/{id}/winners` |
| Adjustment | CS maker and separate CS checker | `POST /approval-requests`, `GET /approval-requests`, `POST /approval-requests/{id}/confirm` |

---

## 6. Open design items

- **Config activation.** An Admin PATCH to `ACTIVE` opens a request and returns 202. Keep the resource in draft until application succeeds. A reward price change needs a new draft.
- **OI-2 — Decision-table UX affordances.** Inline per-cell operator pickers (`in / between / >= / *`), drag-reorder for `FIRST` priority, and live dry-run on edit are assumed; detailed interaction spec is for the build phase.
- **OI-3 — Fidelity.** These are layout/interaction wireframes. Visual design (Host Bank design system, i18n for the deployment's languages — Khmer/English for the HBP deployment, accessibility) is out of scope here.

## Policy Studio extensions

[Policy Studio](../dsl/business-policies.md) exposes scoped package review, version comparison, an approval status filter and a workflow trace. Changing the Program or token clears the draft, module choices, review and saved decision results.
