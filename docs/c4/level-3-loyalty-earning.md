# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-earning`

| Field | Value |
|---|---|
| Version | 0.1 — Initial Draft |
| Status | DRAFT |
| Last updated | 2026-12-19 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §11.3 |
| Preceding view | [`level-2-containers.md`](level-2-containers.md) |
| Sibling views | [`level-3-loyalty-core.md`](level-3-loyalty-core.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **[Policy controls](../dsl/business-policies.md).** PolicyPreview evaluates isolated samples and history. RuleEngine keeps decisions per target and never replaces a posted grant. Only the final acknowledgement publishes the aggregate result.

> **Implemented lab behavior.** The bank profile uses the transaction timestamp (`occurredAt`) to find eligible memberships. By default yesterday’s purchase cannot earn on a program joined today. A preapproved v2 exception may open a limited enrollment window. V1 selects active rules whose validity covers the event. V2 selects the published revision at event time. Freeze the original target set, rule definitions and source caps. Prepare and acknowledge each program independently so that retries cannot consume a second cap or pick up a new program. The compatibility profile retains the default program path. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 3 — Component** view for the `loyalty-earning` service. Its single job is to answer:

> **What components live inside `loyalty-earning`, how do they evaluate Earning Rules against translated Earn Events, and how do they decide how many Points to award?**

It zooms inside the single `loyalty-earning` rectangle drawn at [L2 §3.1](level-2-containers.md#31-static-topology). `loyalty-earning` is **event-driven, stateless on the hot path**, and exists as its own deployable because its scaling profile is fundamentally different from the rest of the platform — it scales with **upstream event throughput** (card spends, account-state changes), not with mobile-app traffic.

**In scope:**

- The application-level components inside `loyalty-earning` (Java 21 + Spring Boot 4 modules / packages).
- The tables in `loyalty-earning RDS` that each component owns or projects.
- The Rule Engine pipeline: translated `EarnEvent` → matching Rules → DSL evaluation → Cap check → Ledger write request.
- The transactional-outbox pattern used to publish `loyalty.earning.PointsEarned`.

**Out of scope (deliberately):**

- The JSON DSL grammar / authoring UX. See the planned BEP wireframes ([§11.4](../enterprise-architect.md#104-supporting-artifacts-to-build)).
- Schema translation from producer schemas (Payment Hub, Core Banking Adapter) into the canonical `EarnEvent`. That lives in [`loyalty-integration-bridge`](level-3-loyalty-integration-bridge.md).
- Ledger write internals — `loyalty-earning` calls `loyalty-core`'s Ledger API; everything past that boundary is L3 of `loyalty-core`.
- Detailed DDL — column types, indexes, partitioning strategy.

---

## 2. Reading the Diagrams

`loyalty-earning` has two execution modes: **request-driven** (BEP CRUD via `loyalty-admin-bff`) and **event-driven** (consuming translated EarnEvents from MSK). The event path is the hot one. We use **three sub-views**:

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All components + tables + structural relationships only | *What lives inside `loyalty-earning` and which table each component writes?* |
| **§3.2 Event-Driven Earn Path** | The async flow from `loyalty.earn.translated.v1` → Rule match → Ledger write request | *How is an EarnEvent turned into a `Earned` Ledger entry?* |
| **§3.3 Authoring & Dry-Run Paths** | Rule CRUD from `loyalty-admin-bff`, plus the dry-run evaluator | *How do BEP operators author and test Rules before activating them?* |

**Common legend** is identical to [`level-3-loyalty-core.md` §2](level-3-loyalty-core.md#2-reading-the-diagrams). The most important convention here is:

- **`loyalty-earning` is the only component allowed to read active Earning Rules.** Other services may not interpret the DSL — they ask `loyalty-earning`. This is the Anti-Corruption Layer for the rule grammar.

---

## 3. The Diagrams

### 3.1 Static Topology

<p align="center">
  <img src="../images/level-3-loyalty-earning.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-earning
title C4 Level 3 — loyalty-earning — Static Topology

skinparam shadowing false
skinparam defaultTextAlignment center
skinparam nodesep 28
skinparam ranksep 45

skinparam rectangle {
    roundCorner<<svc>>           20
    BorderStyle<<svc>>           dashed
    BackgroundColor<<svc>>       #f0f7ff
    BorderColor<<svc>>           #0b4884

    BackgroundColor<<component>> #0b4884
    FontColor<<component>>       #ffffff
    BorderColor<<component>>     #073661

    BackgroundColor<<data>>      #5d7a99
    FontColor<<data>>            #ffffff
    BorderColor<<data>>          #3d5470

    BackgroundColor<<ext>>       #b0bec5
    FontColor<<ext>>             #000000
    BorderColor<<ext>>           #78909c
}

skinparam package {
    BackgroundColor #fafafa
    BorderColor     #9e9e9e
    FontStyle       italic
}

' External neighbours
rectangle "loyalty-admin-bff"  <<ext>> as abff
rectangle "loyalty-core"       <<ext>> as core
rectangle "Shared MSK Kafka"   <<ext>> as msk

rectangle "**loyalty-earning**" <<svc>> {

  package "Inbound" {
    rectangle "REST API Layer"            <<component>> as api
    rectangle "Earn Event Consumer"       <<component>> as consumer
  }

  package "Application Components" {
    rectangle "Earn Source Registry"      <<component>> as registry
    rectangle "Rule Engine"               <<component>> as engine
    rectangle "DSL Interpreter"           <<component>> as dsl
    rectangle "Cap Counter"               <<component>> as caps
    rectangle "Audit Log Writer"          <<component>> as audit
  }

  package "Outbound" {
    rectangle "Ledger Client"             <<component>> as ledger
    rectangle "Outbox Relay"              <<component>> as relay
  }

  package "Data Tier (loyalty-earning RDS)" {
    rectangle "earn_source"          <<data>> as t_src
    rectangle "earning_rule"         <<data>> as t_rule
    rectangle "cap_counter"          <<data>> as t_cap
    rectangle "idempotency_key"      <<data>> as t_idem
    rectangle "earning_audit_log"    <<data>> as t_audit
    rectangle "outbox"               <<data>> as t_outbox
  }
}

' Inbound edges
abff --> api
msk  --> consumer  : loyalty.earn.translated.*

' API → admin components
api --> registry
api --> engine    : (CRUD + dry-run)
api --> audit

' Hot path — consumer drives the engine
consumer --> engine
engine   --> registry  : load active Rules
engine   --> dsl       : evaluate(rule, event)
engine   --> caps      : check & decrement
engine   --> ledger    : appendEarned(...)
engine   --> relay     : enqueueEvent(PointsEarned)

' Table ownership
registry --> t_src
registry --> t_rule
caps     --> t_cap
engine   --> t_idem     : (sourceRef uniqueness)
audit    --> t_audit
relay    --> t_outbox

' Outbound
ledger --> core    : POST /ledger/earn-events
relay  --> msk     : loyalty.earning.PointsEarned

@enduml
```

### 3.2 Event-Driven Earn Path

The consumer records a source event, prepares each target in a local transaction and sends the available grants to Core outside that transaction. Core records the result before Earning acknowledges delivery.

<p align="center">
  <img src="../images/level-3-loyalty-earning-event-path.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-earning-event-path
hide footbox
skinparam backgroundColor white
skinparam shadowing false
skinparam defaultFontName SansSerif
skinparam defaultFontSize 13
skinparam titleFontSize 19
skinparam titleFontColor #102F47
skinparam sequence {
  ArrowColor #156A78
  LifeLineBorderColor #92A8B0
  ParticipantBackgroundColor #EDF7F6
  ParticipantBorderColor #337B7B
  ParticipantFontColor #15394C
  ParticipantFontStyle bold
  GroupHeaderFontColor #173450
  GroupBackgroundColor #F3F6FA
}
title Accrual by program at transaction time
participant Bridge
participant Earning
database "Earning DB" as db
participant Core
queue Kafka
Bridge -> Kafka : Canonical event and original time
Kafka -> Earning : Deliver event
Earning -> db : Record and compare source ID and payload
alt No saved snapshot
  Earning -> Core : Resolve memberships at occurredAt
  Core --> Earning : Eligible targets and tier multipliers
  Earning -> db : Freeze targets, rules and source caps
else Snapshot exists
  Earning -> db : Read original target set
end
alt No eligible program
  Earning -> Core : Record no-target receipt
else Eligible programs
  loop Each incomplete program
    Earning -> db : Commit cap use and pending grant set
    Earning -> Core : POST /ledger/earn-events
    Core -> Core : Post grants, persist receipt and check refunds
    Core --> Earning : Entry IDs or empty receipt
    Earning -> db : Acknowledge and stage event for posted grants
  end
end
Earning -> Kafka : Publish outbox and await broker acknowledgment
@enduml
```

**Why these design choices:**

- **Replay.** Compare the source and original facts, then resume only incomplete program deliveries.
- **Caps.** V1 per-member rule windows require the full award to fit. V2 can share a limit by priority or proportion. The source cap can reduce it. Save the final amount and cap usage with the pending request.
- **Multiple matches.** V1 sums grants. V2 combines benefits according to group mode and keeps a ledger entry per posted benefit. Each posted target has a stable publication ID and carries the original `sourceEventId`.
- **Ledger delivery.** Submit each target via `POST /ledger/earn-events` and keep zero-grant receipts. Independent groups may deliver in stages. A purchase with no eligible memberships gets a distinct no-target receipt.

### 3.3 Authoring & Dry-Run Paths

BEP operators (Program Managers) author Earning Rules in the JSON DSL via `loyalty-admin-bff`. Before publishing a Rule, they can run a **dry-run evaluator** that replays historical EarnEvents against the candidate Rule without writing Ledger entries.

<p align="center">
  <img src="../images/level-3-loyalty-earning-authoring.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-earning-authoring
title C4 Level 3 — loyalty-earning — Rule authoring & dry-run

actor "Program Manager"           as pm
participant "loyalty-admin-bff"    as abff
participant "REST API Layer"       as api
participant "Earn Source Registry" as registry
participant "Rule Engine"          as engine
participant "DSL Interpreter"      as dsl
database  "earn_source\nearning_rule" as rules_db
participant "Audit Log Writer"     as audit

== CRUD ==
pm -> abff : Author rule JSON in BEP\nfor earnSource=CARD_SPEND
abff -> api : POST /programs/{id}/rules\n{ruleDsl, programId, earnSourceId}
api  -> registry : validateSchema(ruleDsl)
registry -> dsl  : validateGrammar(ruleDsl)
dsl  --> registry : OK | List<SyntaxError>
registry -> rules_db : INSERT earning_rule\n(status=DRAFT)
api  -> audit  : log(action=RuleCreated,\n actor=pm.keycloakId,\n before=null, after=ruleDsl)

== Dry-run ==
pm   -> abff : Run dry-run\nover last 30 days of events
abff -> api  : POST /rules/{id}/dry-run\n{eventReplayWindow}
api  -> engine : dryRun(ruleId, window)
note right
  Engine pulls historical
  EarnEvents from a sampled
  read-side (or from an audit
  log of consumed offsets) —
  does NOT call loyalty-core.
  No Ledger entries written.
end note
engine -> dsl  : eval(rule, event) × N
engine --> api : DryRunReport\n{n_events, n_matched,\n total_points_would_be_awarded,\n top_10_examples}
api  --> abff : DryRunReport
abff --> pm   : Render dry-run preview

== Draft activation ==
participant "Core approvals" as approvals
abff -> approvals : Request activation of draft
approvals -> api : Read draft program and revision
approvals --> abff : Pending request for independent checker
abff -> approvals : Confirm with checker and bank evidence
approvals -> approvals : Validate decision and persist APPLYING
approvals -> api : GET /rules/{ruleId} and check activation receipt
opt No receipt, expected version unchanged
  approvals -> api : PATCH /rules/{ruleId} with approved reference, request ID and version
  api -> rules_db : Persist ACTIVE and activation request ID
  api -> audit : Record activation
  api --> approvals : Activated revision
end
approvals --> abff : APPLIED or REVIEW
@enduml
```

**Notes on authoring:**

- **DRAFT → ACTIVE transition is auditable** — every status change writes an `earning_audit_log` entry with the operator's `keycloak_id`, the before/after JSON, and timestamp. ≥ 7-year retention per [§7.4](../enterprise-architect.md#74-fraud-audit).
- **Dry-run is read-only and side-effect-free** — it reuses the same DSL Interpreter as the hot path, so what the operator sees in the preview is exactly what will happen on the next live fire. No cap counters are decremented; no Ledger entries are written.
- **Dry-run event source is the EarnEvent replay log**, not raw producer events. This means dry-run respects whatever translation rules the Bridge applied (e.g. PAN-stripped, currency-normalised) — same input the live engine would see.

---

## 4. Component Inventory

| # | Component | Bounded context | Writes | Reads | Triggered by |
|---|---|---|---|---|---|
| 1 | **REST API Layer** | (Cross-cutting) | — | — | HTTPS / mTLS from `loyalty-admin-bff` |
| 2 | **Earn Event Consumer** | Earning | — | — | MSK topic `loyalty.earn.translated.v1` |
| 3 | **Earn Source Registry** | Earning | `earn_source`, `earning_rule` | `earn_source`, `earning_rule` | API: Earn Source / Rule CRUD; Engine: cache load |
| 4 | **Rule Engine** | Earning | `idempotency_key` | `earning_rule`, `earn_source` | Earn Event Consumer (hot); API (dry-run) |
| 5 | **DSL Interpreter** | Earning | — (pure function) | — | Rule Engine (live + dry-run); Earn Source Registry (validate) |
| 6 | **Cap Counter** | Earning | `cap_counter` | `cap_counter` | Rule Engine (every potential fire) |
| 7 | **Audit Log Writer** | (Cross-cutting) | `earning_audit_log` | — | Every admin write via API (interceptor) |
| 8 | **Ledger Client** | (Anti-corruption) | — | — | Rule Engine (per matching rule fire) |
| 9 | **Outbox Relay** | (Cross-cutting) | `outbox` (status transitions) | `outbox` | Internal scheduler (1s tick); publishes to MSK |

**Notes:**

- **Recovery.** A scheduled worker retries pending deliveries after consumer interruption. Acknowledging the receipt and staging any earned event share an Earning transaction.
- **DSL Interpreter is a pure function** — it takes `(rule, event, memberContext)` and returns `{points, qualifying, redeemable}`. No I/O, no side effects. This is what makes dry-run cheap and what lets us unit-test the rule semantics in isolation.
- **No `Rule Aggregate` per se** — Rules are configuration data, not domain entities with their own lifecycle behaviour. They live in `earning_rule` with a simple `status` column and a `dsl_json` blob. The Engine and Interpreter together provide the behaviour.

---

## 5. Loyalty-Owned Tables in `loyalty-earning RDS`

| Table | Purpose | Notes |
|---|---|---|
| **`earn_source`** | Catalogue of accepted Earn Source codes (e.g. `CARD_SPEND`, `BALANCE_THRESHOLD`). | Tied to upstream producer topics; new Earn Source = new translation in the Bridge. |
| **`earning_rule`** | Per-Program Rules in the JSON DSL. Columns: `dsl_json`, `status`, `earn_source_id`, `program_id`, validity window. | DRAFT → ACTIVE → ARCHIVED. Never deleted (audit). |
| **`cap_counter`** | Per-`(programId, ruleId, memberId, window)` counters for daily / per-Member / per-Source caps. | Window-keyed; nightly job purges expired counters. |
| **`idempotency_key`** | Original compatibility keys and per-program pending or acknowledged deliveries. | Reuse the prepared payload on retry. |
| **`earn_event_log`** | Original event and frozen evaluation inputs. | Never expand the target set on replay. |
| **`earning_audit_log`** | Per-service audit trail for every BEP-originated Rule write. | `{actor_keycloak_id, action, entity_type, entity_id, before_json, after_json, occurred_at, prev_hash, row_hash}`. ≥ 7-year retention. **Tamper-evident**: hash-chained + DB-immutable, nightly-sealed to S3 Object Lock WORM. |
| **`outbox`** | Transactional-outbox staging for `loyalty.earning.PointsEarned`. | Drained by Outbox Relay; rows TTL-purged after `SENT + 7d`. |

---

## 6. External Edges Re-exposed from L2

| Direction | Counterparty | Mechanism | Triggers which component |
|---|---|---|---|
| Sync inbound | `loyalty-admin-bff` | REST/JSON via mTLS | REST API Layer → Earn Source Registry, Rule Engine (dry-run) |
| Sync outbound | `loyalty-core` | REST/JSON via mTLS | Ledger Client (per matching rule fire) |
| Async inbound | Shared MSK Kafka — `loyalty.earn.translated.v1` (from `loyalty-integration-bridge`) | Kafka consumer | Earn Event Consumer → Rule Engine |
| Async outbound | Shared MSK Kafka — `loyalty.earning.PointsEarned` | Kafka producer (Outbox Relay) | Outbox Relay |
| JDBC | `loyalty-earning RDS` | JDBC (HikariCP) | All components owning a table |

---

## 7. Invariants & Cross-References

- **DSL is constrained, not Turing-complete** — the DSL Interpreter has a small, audited surface; the alternative (full rules engine) was rejected because the trade-off between flexibility and safety/perf is wrong for a financial event path.
- **Conflict resolution.** Add independent rule grants under rule and source limits.
- **Idempotency.** Validate payload equality on replay. A partially processed source can finish the remaining programs.
- **Ledger authority.** Core alone commits the ledger, receipt and associated projections.
- **Durability.** Cap consumption and delivery preparation commit together. A replay reads the pending request.

Next L3 view: [`level-3-loyalty-redemption.md`](level-3-loyalty-redemption.md) — Reward Catalogue, Eligibility Engine, Redemption Orchestrator (saga), Fulfillment Adapter framework.

---

*End of document.*
