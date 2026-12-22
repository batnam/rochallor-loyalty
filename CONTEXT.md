# Rochallor Loyalty Platform

Domain glossary for the Loyalty services deployed alongside a **Host Bank Platform (HBP)**. Each deployment has one bank identity and its own [program registry and integration settings](docs/deployments/README.md).

## Language

**Host Bank Platform (HBP)**:
The bank systems that Loyalty connects to, including customer identity, core banking, payments, the mobile app and employee portal. Each [deployment profile](docs/deployments/README.md) selects the bank identity, currency, calendar and adapter capabilities.
_Avoid_: using "HBP" as a synonym for the institution's name; using vendor names (e.g. "T24", "Keycloak") in domain prose — those are deployment-specific.

**Host Bank**:
The institution that owns the HBP this Loyalty deployment runs against. Used as the subject when the institution's identity is irrelevant ("a Host Bank Customer"). The [bank profile](docs/deployments/README.md) defines the deployment identity.
_Avoid_: "the Bank" (ambiguous), "the client" (implies vendor relationship), institution-specific names in domain prose.

**Program**:
A loyalty scheme with its own membership, earning rules, tier ladder and rewards. One program is seeded by default. Bank profiles can provision several program IDs with separate effective dates. Program and tier setup uses migrations.
_Avoid_: "scheme", "campaign" (a Campaign is a time-bounded thing *within* a Program — different concept).

**Customer**:
A bank customer identified externally by a source and exact identifier. A numeric CIF, UUID or opaque key maps to a deployment-local customer key in Core. The bank remains the identity authority. Do not expose an internal surrogate to the payment provider.
_Avoid_: "user" (too generic), "account holder" (ambiguous with bank account).

**Member**:
A Customer who has opted into a specific Program. One Member exists per `{customerId, programId}` pair. The Member owns enrollment date, opt-in/out status, current tier, current points balance, and loyalty-specific preferences. A Customer can be a Member of multiple Programs; a Member without a Customer is impossible.
_Avoid_: "loyalty customer", "subscriber", "participant".

**Target snapshot**:
The frozen program and member set, resolved tier multiplier, rule definitions and source caps for one earn event. On retry, Earning skips confirmed Programs and resends saved final requests. Only unresolved targets may need another membership lookup. No eligible membership and an eligible target with zero points are separate recorded outcomes.

**Bank order**:
A stable cashback instruction created before dispatch. Lookup reuses its ID. Approval credentials, account values and step-up proofs must stay out of logs and reports.
Before dispatch, a missing hold can be treated as cancelled only after Core records a durable exclusion for that order ID. The exclusion prevents a delayed reserve from placing a new hold. Once dispatch is claimed, recovery must look up the bank outcome.

**Payment refund**:
A reversal linked to the original event and a separate refund ID. Core calculates cumulative grant-by-grant clawback, including qualifying points, and records only the outstanding difference. Unclear evidence goes to review. By default the cap remains spent. With `restoreCap`, Earning restores only the amount recovered, once, against the original usage. A recovery floor can leave a recorded shortfall.

**Aggregate Root**:
The consistency boundary loaded, mutated, and saved as one unit inside a single transaction. **Member is the aggregate root of the points-posting boundary**: it owns its `redeemable_balance` / `qualifying_balance` / `currentTierCode` projections and its open Point Cohorts, it is the only thing that produces new Point Ledger Entries (preserving invariant P5 and Ledger immutability), and it records Domain Events for the outbox rather than publishing them itself. The posting root holds *current state plus the entries appended in this transaction* — never the full Ledger history (which is unbounded; balance and cohorts are projections, not a replay). **Reservation is a separate aggregate** with its own lock and TTL. All writes that change points available to a Member share the Member lock. Commit and release lock the Reservation first and then the Member.
_Avoid_: treating a Reservation as part of the Member aggregate; loading the whole Point Ledger to mutate a Member.

**Opt-in**:
Explicit enrollment and acceptance of a Program's current terms. A bank profile evaluates membership at `occurredAt`. An earlier purchase normally earns zero. A pre-enrollment exception requires a deployment allowance and an approved policy covering the purchase. Missing history is an unresolved target. After closure, Core requires fresh identity evidence before a new opt-in.

**Eligibility Status**:
A per-Member-per-Program field reserved as an extension point for future BI-driven eligibility evaluation. Defaults to `ELIGIBLE` for all Members in v1. If BI integration is added later (v1.x+), the field will be driven by a batch-fed eligibility feed; ineligible Members may be restricted from earning new points by Program policy, but existing Redeemable Balance and Tier are never affected. Not active in v1.

**T&Cs Version**:
A monotonically-increasing version number on a Program's Terms & Conditions. Opt-in and re-acceptance require the exact current Program version. Core stores it as `tcs_version_accepted`. An invalid future value also requires re-acceptance. When the Program's `current_tcs_version` advances, Members are flagged for re-acceptance: a 30-day grace window during which they can still earn but cannot redeem; after grace, all features are restricted until re-acceptance.

**Point**:
The unit of loyalty value within a Program, denominated as an integer. A Member's Point holdings are determined by their entries in the Point Ledger. Points are *not* fungible across Programs.
_Avoid_: "reward currency", "loyalty token", "miles" (unless a future Program defines a Mile-based unit, in which case it gets its own term).

**Point Ledger**:
The append-only record of all Point movements for Members of a Program. Each Point Ledger Entry is immutable: corrections happen by appending a compensating entry, never by mutating an existing one. Source of truth for a Member's points balance.
_Avoid_: "points table", "transactions" (overloaded with banking transactions).

**Point Ledger Entry**:
One immutable row in the Point Ledger. Carries: `memberId`, `programId`, `qualifying_delta` (signed integer, contributes to tier qualification), `redeemable_delta` (signed integer, contributes to spendable balance), `entryType` (e.g. `Earned`, `Redeemed`, `Expired`, `Reversed`, `Adjusted`), `sourceRef` (idempotency key tying the entry back to its originating real-world event), `reason`, `createdAt`. The pair `(sourceRef, entryType)` is unique — replays are silently no-ops. Standard entry-type effects: `Earned`(+N,+N), `Redeemed`(0,−N), `Expired`(−N,−N), `Reversed`(−N,−N), `Adjusted`(configurable per entry).

**Redeemable Balance**:
The sum of posted redeemable deltas on one member’s ledger. The effective spendable balance subtracts active reservations and the unprotected remainder of due cohorts awaiting an expiry posting. A point held past its cohort expiry counts only once.

**Qualifying Balance**:
A Member's tier progress under the Program's qualifying metric. Core projects it from qualifying deltas. A reversal or expiry uses the original award's qualifying window. A tier boost can add qualifying points in the redemption transaction.

**Tier**:
A level reached by meeting a qualifying threshold. The local `RDB_REWARDS` ladder contains Bronze, Silver and Gold. A bank profile supplies the Program registry. Core owns tier thresholds and multipliers.
_Avoid_: "level", "rank", "status" (last one is overloaded with member opt-in status).

**Qualifying Metric**:
The Program's qualifying window. Core supports `LIFETIME`, `ROLLING_12_MONTHS` (the local seed) and `CALENDAR_YEAR`. A membership return triggers tier reassessment.

**Tier Ladder**:
The ordered tiers, thresholds and benefits for a program. Apply a reviewed Core migration when changing the ladder. The Admin API has no tier-edit workflow.

**Reward**:
A Program-scoped configurable item that a Member can exchange Points for, authored in BEP. Carries: reward type, point cost, fulfillment parameters (e.g. cashback amount + currency, voucher template, partner SKU), eligibility (Tier-gated, segment-gated, tenure-gated, currency-gated, per-Member cap), inventory (optional cap), validity window. The platform ships with a fixed catalog of Reward Types; specific Rewards are admin-created instances of those types.
_Avoid_: "offer" (overloaded with marketing offers), "perk", "benefit" (Tier benefits ≠ Rewards).

**Reward Type**:
A catalogue code bound to a fulfillment adapter. The working flows use `CASHBACK`, `BILL_PAYMENT_VOUCHER`, `THIRD_PARTY_VOUCHER`, `SWEEPSTAKES` and `TIER_BOOST`. `MATERIAL_GOODS` and `CHARITY_DONATION` are registered but return provider unavailable. Fee waivers and pay-with-points are outside the build.

**Reward revision**:
The quoted terms for a Reward. The customer confirms `pointCost` and sends `rewardRevision` when ordering. A changed quote requires fresh confirmation. A previously accepted order retains its price even if a successor is approved.

**Fulfillment Adapter**:
The component that submits a fulfillment instruction or processes an outcome. Cashback also needs stable order lookup after a missing response. Core owns the associated point hold.

**Redemption**:
A member exchanges spendable points for a reward. Reserve first. Commit when fulfilled or release on confirmed failure. A missing cashback response is an unknown outcome.

**Reservation**:
A hold in Core reserves live points in FIFO order by `earned_at` then `cohort_id`. Commit consumes only the original allocation, even if a cohort has since expired. Credits from adjustments can fund a hold without a cohort. A normal `HELD` reservation stops protecting points at `held_until`. A protected `RECONCILING` hold remains active until the bank outcome and Core settlement are established. Release posts any due expiry in the same transaction. Redemption owns the associated inventory.

**Drawing**:
A time-bounded random-selection event used by `SWEEPSTAKES` Rewards. A Drawing accepts Entries from the same Program. Each Entry starts pending and counts against the limits until cancelled. Selection waits for all pending outcomes and uses only Entries with confirmed settlement. Belongs to the Campaign subsystem.

**Expiry**:
The policy by which earned Points lose their value if not redeemed within a Program-defined duration. The platform uses **fixed expiry from earn date with FIFO consumption**: each `Earned` Ledger Entry carries `expires_at = earned_at + programExpiryMonths`, and the value is *snapshotted at earn time* (a program change applies prospectively, and a grant may pin its own term). Shortening an old cohort requires an independent proposal, checker approval, delivery evidence and calendar grace. Exactly at `expires_at`, unreserved points stop being spendable. The nightly job posts `Expired` entries only for amounts that are due and unprotected. Later releases can cause another expiry posting for the same cohort. Re-enrollment processes due expiry under the member lock before returning the balance. An expiry of an earn outside the tier window cannot lower the current window's qualifying total. Default `programExpiryMonths` for the v1 seed Program = 24.

**Tier Expiry Override**:
A duration set by a Core migration. The local ladder gives Bronze the Program default of 24 months, Silver 36 and Gold 60. A policy may specify an expiry for a new grant.

**Point Cohort**:
The set of Points originating from a single `Earned` Ledger Entry, tracked by an auxiliary `point_cohort` projection used by the FIFO consumption algorithm. Each Cohort tracks `entryId`, `original_amount`, `consumed_amount`, `expires_at`, `expired_amount`. Preserve the per-reservation allocations in `reservation_cohort` alongside this projection. The Ledger alone records only the total redemption.

**Maker-Checker** (4-eyes):
One person proposes a change, another decides it. Core verifies the proof in protected deployments and stores the decision. Adjustments, rule activations, reward activations, shared fact upgrades and cohort expiry changes have distinct approval types. A rule activation also pins the reviewed content and approval requirements.

**Rule workflow**:
An optional per-Program link between a `RULE_ACTIVATION` case in Core and a provider instance. `OFF` uses Core alone. `OBSERVE` reconciles in the background. `COORDINATE` requires a verified WAIT before the first decision. `PAUSED` blocks new submissions. Existing cases retain their provider and definition version.

**Voucher workflow**:
A linked third-party voucher order uses `loyalty-voucher`. Redemption persists the request before reserving points and records callback evidence even when the provider reference arrives later. A released hold cannot authorize provisioning. A confirmed delivery after release goes to review. Rochallor Engine selects a commit or release task for the Redemption worker. Core can expire the hold independently. The ledger and the order remain authoritative.

**Manual Adjustment**:
An `Adjusted` entry posted after an independent approval. Core links the entry to the request, actors and reason. Include the relevant service case in the reason.

**Negative Redeemable Balance**:
A Member's `redeemable_balance` falling below zero, occurring when an upstream reversal (e.g. `PaymentReversed`) claws back points the Member has already spent. The Member's account remains active but cannot redeem until balance ≥ 0 again (either by earning, or by a goodwill `Adjusted` entry through Maker-Checker). The Ledger invariant `balance = sum(deltas)` is preserved — going negative is explicitly allowed.

**Service Audit Log**:
A per-service `<service>_audit_log` table recording every administrative write performed via BEP: `{actor_iam_id, action, entity_type, entity_id, before_json, after_json, occurred_at}`. Distinct from the customer-facing Point Ledger; this is for operational governance of admin actions. Retention ≥ 7 years (or as required by the Central Bank, whichever is longer).

## Bounded contexts and services

Loyalty is organized into 8 bounded contexts deployed as 7 services (hybrid grouping):

| Service | Bounded contexts hosted |
|---|---|
| `loyalty-core` | Membership + Ledger (share DB transaction boundary) |
| `loyalty-earning` | Earning (Earn Source registry, Rule Engine, DSL eval) |
| `loyalty-redemption` | Reward catalog + Fulfillment Adapters (plug-in style) |
| `loyalty-campaign` | Campaign + Drawing |
| `loyalty-integration-bridge` | Kafka consumer/producer translation layer |
| `loyalty-mobile-bff` | Mobile-facing read/write APIs for the Mobile Banking App |
| `loyalty-admin-bff` | Program-scoped staff operations, draft rules and rewards, campaigns, approval requests, fraud and audit reads |

Reused from the Host Bank Platform (NOT built by Loyalty): Authentication Service, notification service, Customer profile / PII (Core Banking Adapter), Payment Hub, Core Banking Adapter, BI/analytics tooling, regulatory reporting tooling.

**Domain Event**:
A versioned business fact such as a settled payment or a member status change. Bank adapters translate native events into the Loyalty ingress contract. Services emit their own events for downstream consumers.
_Avoid_: "CDC event" (different pattern — see below), "message", "kafka event" (mechanism, not domain concept).

**Bank-specific Producer Event**:
A Domain Event on a bank-owned stream. The bank adapter resolves the customer reference, identifies the settled event and preserves trace context. See the [ingress contract](docs/asyncapi/INGRESS-CONTRACT.md) and the [reference adapters](https://github.com/batnam/rochallor-loyalty/tree/main/adapters).
_Avoid_: treating a bank's native topic/vocabulary as something Loyalty parses — it is the adapter's concern, never Loyalty's.

**Loyalty Integration Contract**:
The **Loyalty-authored, versioned set of inbound channels** (`loyalty.ingress.*`) plus their JSON Schemas that every Host Bank deployment must produce to in order to integrate (spec at `docs/asyncapi/loyalty-ingress.yaml`). It is the inversion of the older "producer owns the schema" stance: portability across banks comes from every bank speaking *this* contract, not from Loyalty absorbing each bank's native shape.
_Avoid_: "external-consumed contract" (that file is now only per-deployment documentation of a bank's native stream).

**Ingress Event**:
A customer-scoped message. The five v1 channels carry numeric customer IDs. The v2 envelope carries a source, exact external identifier, channel and nested event. Monetary amounts in v2 use integer minor units. Bridge resolves the identity and translates the event. Earning resolves memberships.
_Avoid_: putting `memberId`/`programId` on an Ingress Event — member and program resolution is `loyalty-earning`'s job.

**Canonical Loyalty Event**:
A Domain Event whose **schema, channel name, and enum vocabulary are owned by Loyalty** (e.g. `loyalty.earn.translated.v1`, `loyalty.member.lifecycle.v1`, `loyalty.payment.reversed.v1`). Produced by `loyalty-integration-bridge` after **validating an Ingress Event and stamping the canonical `source`**, or by Loyalty services directly. The set of acceptable values for each canonical field (`source`, `paymentType`, `lifecycleType`, etc.) is the **canonical vocabulary** the Rule Engine, DSL, BEP UI, and reporting all share. The customer→`earn_source_code` step is Loyalty-owned and bank-uniform; it is no longer a per-bank `*.mapping.yaml` seam (that translation moved bank-side).
_Avoid_: introducing canonical event names with a producer brand in them.

**Earn Event**:
A translated activity evaluated for eligible Programs. Its `eventId` identifies the source activity. Each grant has a scoped `sourceRef`, so one activity can produce several entries without granting twice on replay.

**Earn Source**:
One of five seeded event sources, `CARD_SPEND`, `BILL_PAYMENT`, `FUND_TRANSFER`, `TOPUP` or `TERM_DEPOSIT_OPENED`. Bridge routes P2P and QR payments to `FUND_TRANSFER` and preserves `paymentType` for decisions. The fallback label `PAYMENT_COMPLETED` has no seeded rule source. Adjustments use the approval flow.
_Avoid_: "earning channel", "source type" (too generic), "event source" (overloads with event-sourcing).

**Earning Rule**:
A Program-scoped configuration row authored in BEP that says: "for events from this Earn Source matching these conditions, award Points via this formula, capped by these limits, during this effective period." Stored as JSON (constrained DSL) plus metadata. Authoring UX is a decision-table editor backed by the same DSL. Multiple Earning Rules per Earn Source per Program are allowed (e.g. base rate + partner-merchant bonus).

**Rule Engine**:
Earning evaluates v1 decision tables and [typed v2 policies](docs/dsl/business-policies.md). An approved v2 revision owns one program and source. Comparison mode reads available source capacity, records a prediction and leaves v1 in charge. Changing a usage window requires an approved reset. The service retains decision inputs, original grant terms and per-program pending work. Core owns the ledger and confirms each posted receipt.

**Rule Conflict**:
V1 sums matched rules after caps. V2 resolves each group by stacking, highest payable value, priority or exclusivity, then allocates the shared cap. The scoped reference is `eventId:programId.memberId.ruleId` with a zero-based `.index` suffix for a multi-benefit policy. A partial receipt can only grow until final. Legacy single-program references remain readable.

**Source-Aggregate Cap**:
An optional cap defined at the Earn Source level (per Program) that limits the total Points awardable across *all* Earning Rules for that source over a window (e.g. `dailyCap: 1000 points` on `CARD_SPEND` regardless of how many rules fire). Distinct from a Rule Cap which limits a single rule. When both are configured, the more restrictive applies.

**DSL** (in this project specifically):
Version 1 retains the original table and cap grammar. Version 2 adds typed, bounded formulas and versioned facts from approved sources. A numeric observation retains its original unit. The release check rejects unproven exclusivity and overrides of locked fields. Expressions cannot perform I/O. Missing evidence can hold one benefit group while independent groups settle. A shared cap or direct competition keeps dependent grants together.

**Policy decision**:
Earning's record for one source event and Program. It retains the selected revision, facts, award calculation and delivery progress. A decision can still be waiting for an Observation after Core confirms every available grant. A supplement preserves settled groups, including zero awards. Each acknowledgement applies only to the matching outstanding request. Core's receipt establishes what reached the Ledger.

**Observation**:
A typed fact from an authorized source, matched to the purchase time. Retries and historical simulations use the latest eligible Observation in the purchase window unless the saved Observation still matches the definition, Program grant, type, unit and reference requirements.

**Bank module**:
A versioned, digest-identified WebAssembly package. The [extension lab](docs/supporting-artifacts/extension-lab.md) accepts one merchant category classifier for `CARD_SPEND`. Package approval, Program grant and rule activation are separate decisions. A revoked grant stops execution while recorded results remain readable.

## Invariants

- **Ledger immutability**: no UPDATE or DELETE on Point Ledger Entries, ever. Corrections = new compensating entry.
- **Idempotency-key required**: every Point Ledger Entry carries a `sourceRef`. The `(sourceRef, entryType)` tuple is unique. Earning attempts without a stable source ID are rejected.
- **Single writer**. Core updates `member.redeemable_balance` and `member.qualifying_balance` in the same transaction as the ledger movement. A pending hold reduces available points separately.

## Account closure

Core marks each affected membership `CLOSED` and records the closure time when supplied. An `Earned` posting whose event time falls between the effective closure and its recording creates one `CLOSURE_REVIEW`, regardless of arrival order. Closure leaves the balance unchanged. A correction requires a separate `ADJUSTMENT` linked to that review and an independent checker. Returning members need fresh verification. Core expires due cohorts before reactivating the same membership and recalculating its tier.
