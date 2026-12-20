# Rochallor Loyalty Platform — BEP UX Wireframes

The drawings below illustrate the bank portal. The working [Policy Studio](../dsl/business-policies.md) is served at `/policy-studio/index.html` by Admin BFF. It supports same-origin embedding, a decision table, expressions, simulation, shared fact proposals, approval review and decision lookup. The [operator guide](../USER-GUIDE.md) describes the other administrative actions.


> **Artifact §10.4** of [`enterprise-architect.md`](../enterprise-architect.md#104-supporting-artifacts).
> Low-fidelity wireframes for the Bank Employee Portal (BEP) admin screens, shown as Mermaid interaction flows and example records (Earning-Rule decision-table editor, Reward catalogue editor, Campaign editor, and Raise-adjustment). They render the contracts already defined: the **Earning-Rule decision-table editor** maps to the DSL grammar in [`sample-dsl-library.md`](sample-dsl-library.md); all are backed by [`loyalty-admin-bff`](api-catalogue.md). **Maker-checker is delegated to BEP's existing Approval Workflow**, while Core records proposals, decisions and their application status. These are layout/interaction proposals, not visual design.

---

## 0. BEP shell conventions (apply to every screen)

- **Employee access.** Admin verifies bearer context when bank IAM is enabled. Derive permissions from the returned roles and program grants.
- **Program selector.** Offer only granted programs. Keep the selected program visible through submission, approval and ledger review. Global member lookup and reward-type listing are unavailable in protected mode.
- **Audit.** Link the actor, action and recorded before/after state to the proposal. Agree on archival retention with the bank.
- **Program lifecycle (create/activate/sunset/close) is *not* in BEP** — it is a migration. These screens *configure* an existing Program.

---

## 1. Earning-Rule decision-table editor

**Role:** `loyalty-campaign-manager` / `loyalty-admin`. **Backs:** `GET/POST /programs/{id}/rules`, `POST /programs/{id}/rules/{ruleId}/dry-run`, `PATCH /rules/{ruleId}`. **Renders:** the decision-table DSL ([schema](../dsl/schema/earning-rule.schema.json)).


```mermaid
flowchart TD
    S0["Select Program · Dining and Grocery<br/>Accelerator"]
    S0 --> S1["CARD_SPEND · DRAFT v3 · June to<br/>December 2026"]
    S1 --> S2["Choose FIRST and FLOOR, then order<br/>the MCC conditions"]
    S2 --> S3["Apply event and daily caps"]
    S3 --> S4["Validate the decision table or JSON"]
    S4 --> S5["Replay 30 days and review the impact"]
    S5 --> S6["Save draft and submit for approval"]
```

| # | when mcc | when currency | when amount | earn | per | points |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | in [5812, 5813] | = USD | * | RATE | 1 | 3 |
| 2 | in [5411, 5422] | = USD | * | RATE | 1 | 2 |
| 3 | * | = USD | >= 1 | RATE | 1 | 1 |

**Notes.** Decision-table-first authoring with a **Raw JSON** tab as the power-user escape hatch — both produce the same canonical JSON. **Validate against schema** runs the same JSON-Schema check as save (a bad rule fails here, not in production). **Dry-run** replays historical events with no side effects and surfaces the **cost estimate** (the zero-fee economics gate, R5). Lifecycle `DRAFT → ACTIVE → ARCHIVED`; **Submit for approval** raises a `RULE_ACTIVATION` approval-request to **BEP's Approval Workflow** — economic activation is approval-gated and applies on `confirm`.

---

## 2. Reward catalogue editor

**Role:** `loyalty-admin`. **Backs:** `GET /reward-types`, `GET/POST /programs/{id}/rewards`, `PATCH /rewards/{rewardId}`.


```mermaid
flowchart TD
    S0["Select a reward in the catalogue"]
    S0 --> S1["Edit the price and fulfillment<br/>parameters"]
    S1 --> S2["Check eligibility and validity"]
    S2 --> S3["Review stock and per-member limits"]
    S3 --> S4["Save the new draft"]
    S4 --> S5["Submit the exact reward revision for<br/>review"]
```

**Reward pricing.** The seeded reward types are available through the local compatibility API. Under IAM, use the scoped program reward list. A manager pauses an active offer with `status=DRAFT`, `pointCost` and `expectedVersion`. A new activation requires approval. Existing orders keep their accepted revision and cost. A new order using a stale price gets `409 QUOTE_CHANGED`. Show the refreshed price and obtain confirmation again.

---

## 3. Campaign editor (Campaign · Drawings · Winners)

**Role:** `loyalty-campaign-manager`. **Backs:** `GET/POST /programs/{id}/campaigns`, `PATCH /campaigns/{id}`, `POST /campaigns/{id}/drawings`, `GET /drawings/{id}/winners`.


```mermaid
flowchart TD
    S0["Campaign editor"]
    S0 --> S1["Set the name, dates, audience and<br/>linked rule"]
    S1 --> S2["Configure a drawing and entry window"]
    S2 --> S3["Review selection method, winner<br/>count and prize"]
    S3 --> S4["Check the budget and limits"]
    S4 --> S5["Save and schedule or activate"]
```

**Winners tab** (read-only, audit) lists the immutable `winner_record`s so a draw can be independently re-verified:


```mermaid
flowchart TD
    S0["Ramadan Dining Boost · Drawing 4471"]
    S0 --> S1["Read the July 1 selection record"]
    S1 --> S2["Check winner indices, seed and<br/>ordered entries"]
    S2 --> S3["Verify results and export evidence"]
    S3 --> S4["Follow up pending prizes separately"]
```

| # | Member | Winner index | Seed (hex) | Prize | Fulfilled |
| --- | --- | --- | --- | --- | --- |
| 1 | 100482 | 38211 | a3f1…9c | $50 Cashback | yes |
| 2 | 100777 | 11904 | a3f1…9c | $50 Cashback | yes |
| 3 | 101559 | 70233 | a3f1…9c | $50 Cashback | pending |

**Drawing audit.** A campaign can progress through `DRAFT → SCHEDULED → LIVE → ENDED → ARCHIVED`. Review the entry window, budget, member limit and winner count. Preserve the ordered entries and strategy-specific evidence for replay. The service records winners and publishes the result. The portal needs a separate process to deliver prizes.

---

## 4. Raise adjustment → BEP approval inbox

A CS maker can raise an adjustment. A campaign manager requests rule or reward activation. An independent CS checker confirms or rejects it. The operator must have access to the target program.

List requests through `GET /approval-requests?status=PENDING`. Display `APPLYING` while the owner’s response is uncertain. Show `REVIEW` separately. BEP routes decisions and Core independently enforces the maker and checker distinction.


```mermaid
flowchart TD
    S0["CS maker selects Program and member"]
    S0 --> S1["Read current balances"]
    S1 --> S2["Enter both deltas, reason and case<br/>reference"]
    S2 --> S3["Submit adjustment for independent<br/>review"]
    S3 --> S4["Track the request in the BEP inbox"]
    S4 --> S5["Check the applied ledger reference"]
```

**Decision evidence.** Send the bank proof only to the confirmation endpoint. Display the public `approval-<id>` reference. For interrupted activation, let the original checker retry with the same evidence. Hide credentials from the audit screen.

---

## 5. Screen → endpoint / role traceability

| Screen | Role(s) | admin-bff endpoints |
|---|---|---|
| Earning-Rule editor | campaign-manager | `GET·POST /programs/{id}/rules`, `POST /programs/{id}/rules/{ruleId}/dry-run`, `PATCH /rules/{id}` |
| Reward catalogue | campaign-manager for changes, readonly for listing | `GET·POST /programs/{id}/rewards`, `PATCH /rewards/{id}` |
| Campaign editor | campaign-manager | `GET·POST /programs/{id}/campaigns`, `PATCH /campaigns/{id}`, `POST /campaigns/{id}/drawings`, `GET /drawings/{id}/winners` |
| Adjustment | CS maker and separate CS checker | `POST /approval-requests`, `GET /approval-requests`, `POST /approval-requests/{id}/confirm` |

---

## 6. Open design items

- **Config activation.** A manager requests activation. HTTP 202 can return an existing approval on retry. Read the current status before prompting a checker.
- **OI-2 — Decision-table UX affordances.** Inline per-cell operator pickers (`in / between / >= / *`), drag-reorder for `FIRST` priority, and live dry-run on edit are assumed; detailed interaction spec is for the build phase.
- **OI-3 — Fidelity.** These are layout/interaction wireframes. Visual design (Host Bank design system, i18n for the deployment's languages — Khmer/English for the HBP deployment, accessibility) is out of scope here.

## Policy Studio extensions

[Policy Studio](../dsl/business-policies.md) exposes scoped package review, version comparison, an approval status filter and a workflow trace. Changing the Program or token clears the draft, module choices, review and saved decision results.

| Actor with program access | Studio actions and scope |
|---|---|
| `loyalty-readonly` | Simulate samples or history, inspect decisions and view workflow status. Saving and submitting require a manager. |
| `loyalty-campaign-manager` | Author a draft, simulate, submit the reviewed revision or propose a shared fact upgrade. Submit a module package under the authenticated author. |
| `loyalty-cs-checker` | Inspect the proposal, verify the revision and supply independent decision proof. Review submitted packages separately from rule activation. |
| `loyalty-admin` | Grant, retire or revoke a module for the selected program. Configure the route for new rule approvals using the workflow API. |

For extension routes the gateway must supply an IAM program grant. Changing the workflow route leaves open cases with their original owner. The [extension runbook](extension-lab.md) describes how to reconcile a delayed response.
