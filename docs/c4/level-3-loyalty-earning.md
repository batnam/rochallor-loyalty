# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-earning`

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference design and lab implementation |
| Last updated | 2026-12-20 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.3 |
| Preceding view | [`level-2-containers.md`](level-2-containers.md) |
| Sibling views | [`level-3-loyalty-core.md`](level-3-loyalty-core.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **[Policy controls](../dsl/business-policies.md).** PolicyPreview evaluates isolated samples and history. PolicyDelivery tracks each target's pending requests and confirmed grants. It stages the aggregate result when Core confirms a nonempty final request.

> **Implemented lab behavior.** The bank profile uses the transaction timestamp (`occurredAt`) to find eligible memberships. By default yesterday’s purchase cannot earn on a program joined today. A preapproved v2 exception may open a limited enrollment window. V1 selects active rules whose validity covers the event. V2 selects the published revision at event time. Freeze the original target set, rule definitions and source caps. Prepare and acknowledge each program independently so that retries cannot consume a second cap or pick up a new program. The compatibility profile retains the default program path. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 3 — Component** view for the `loyalty-earning` service. Its single job is to answer:

> **What components live inside `loyalty-earning`, how do they evaluate Earning Rules against translated Earn Events, and how do they decide how many Points to award?**

Earning persists source events, target snapshots and per-program delivery progress. The same service runs v1 decision tables and [typed v2 policies](../dsl/business-policies.md).

**In scope:**

- The application-level components inside `loyalty-earning` (Java 25 + Spring Boot 4 modules / packages).
- The tables in `loyalty-earning RDS` that each component owns or projects.
- The Rule Engine pipeline: translated `EarnEvent` → matching Rules → DSL evaluation → Cap check → Ledger write request.
- The transactional-outbox pattern used to publish `loyalty.earning.points_earned.v1`.

**Out of scope (deliberately):**

- Grammar and authoring are covered by [Policy Studio](../dsl/business-policies.md) and the [v1 examples](../supporting-artifacts/sample-dsl-library.md).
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

The static view shows the reference topology. See the [service guide](../services/loyalty-earning.md) and the component inventory in §4 for the current implementation.


### 3.1 Static Topology

```mermaid
flowchart TB
    n_abff["loyalty-admin-bff"]
    n_core["loyalty-core"]
    n_msk["Shared MSK Kafka"]
    n_runner["Private Wasm runner"]
    subgraph section1["loyalty-earning"]
        subgraph section2["Inbound"]
            n_api["REST API Layer"]
            n_consumer["Earn Event Consumer"]
        end
        subgraph section3["Application Components"]
            n_registry["Earn Source Registry"]
            n_engine["Rule Engine"]
            n_delivery["Policy Delivery"]
            n_dsl["DSL v1 and typed v2 policies"]
            n_modules["Bank Modules"]
            n_caps["Cap Counter"]
            n_audit["Audit Log Writer"]
        end
        subgraph section4["Outbound"]
            n_ledger["Ledger Client"]
            n_relay["Outbox Relay"]
        end
        subgraph section5["Data Tier (loyalty-earning RDS)"]
            n_t_src[("earn_source")]
            n_t_rule[("earning_rule")]
            n_t_cap[("cap_counter, cap_history<br/>cap_release")]
            n_t_modules[("bank_module<br/>module_access")]
            n_t_policy[("policy_decision<br/>policy_fact")]
            n_t_idem[("idempotency_key")]
            n_t_audit[("earning_audit_log")]
            n_t_outbox[("outbox")]
        end
    end
    n_abff --> n_api
    n_msk -->|"translated earn"| n_consumer
    n_msk -->|"cap release"| n_caps
    n_api --> n_registry
    n_api -->|"(CRUD + dry-run)"| n_engine
    n_api --> n_audit
    n_api -->|"decisions and queue"| n_delivery
    n_consumer --> n_engine
    n_engine -->|"load active Rules"| n_registry
    n_engine -->|"evaluate(rule, event)"| n_dsl
    n_engine -->|"check & decrement"| n_caps
    n_engine -->|"prepared grants"| n_ledger
    n_dsl -->|"optional classifier"| n_modules
    n_modules -->|"MCC"| n_runner
    n_modules --> n_t_modules
    n_dsl --> n_t_policy
    n_engine -->|"prepare and confirm"| n_delivery
    n_delivery -->|"partial"| n_t_policy
    n_delivery -->|"final"| n_t_idem
    n_delivery -->|"PointsEarned"| n_relay
    n_registry --> n_t_src
    n_registry --> n_t_rule
    n_caps --> n_t_cap
    n_engine -->|"(eventId, programId)"| n_t_idem
    n_audit --> n_t_audit
    n_relay --> n_t_outbox
    n_ledger -->|"POST /ledger/earn-events"| n_core
    n_relay -->|"loyalty.earning.points_earned.v1"| n_msk
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_abff,n_core,n_msk,n_runner external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_api,n_consumer,n_registry,n_engine,n_delivery,n_dsl,n_modules,n_caps,n_audit,n_ledger,n_relay service
    classDef storage fill:#26084720,stroke:#9271C6,stroke-width:2px
    class n_t_src,n_t_rule,n_t_cap,n_t_modules,n_t_policy,n_t_idem,n_t_audit,n_t_outbox storage
```

### 3.2 Event-Driven Earn Path

The consumer records a source event, prepares each target in a local transaction and sends the available grants to Core outside that transaction. Core records the result before Earning acknowledges delivery.

```mermaid
sequenceDiagram
    participant Bridge as Bridge
    participant Earning as Earning
    participant db as Earning DB
    participant Core as Core
    participant Kafka as Kafka
    Bridge->>Kafka: Canonical event and original time
    Kafka->>Earning: Deliver event
    Earning->>db: Record and compare source ID and payload
    alt No saved snapshot
        Earning->>Core: Resolve memberships at occurredAt
        Core-->>Earning: Eligible targets and tier multipliers
        Earning->>db: Freeze targets, rules and source caps
    else Snapshot exists
        Earning->>db: Read frozen targets and per-program progress
    end
    alt No eligible program
        Earning->>Core: Record no-target receipt
    else Eligible programs
        loop Each incomplete program
            alt Final request already saved
                Earning->>Earning: Reuse request without a membership lookup
            else Further evaluation needed
                Earning->>db: Commit cap use and available grants
            end
            Earning->>Core: POST /ledger/earn-events
            Core->>Core: Post grants, persist receipt and check refunds
            Core-->>Earning: Entry IDs or empty receipt
            Earning->>db: Confirm only the matching pending request
            Note right of Earning: Stage PointsEarned only on the first nonempty<br/>final acknowledgement.
        end
    end
    Earning->>Kafka: Publish outbox and await broker acknowledgment
```

**Why these design choices:**

- **Replay.** Compare the source and original facts, then resume only incomplete program deliveries.
- **Caps.** V1 per-member rule windows require the full award to fit. V2 can share a limit by priority or proportion. The source cap can reduce it. Save the final amount and cap usage with the pending request.
- **Multiple matches.** V1 sums grants. V2 combines benefits according to group mode and keeps a ledger entry per posted benefit. Each posted target has a stable publication ID and carries the original `sourceEventId`.
- **Ledger delivery.** Submit each target via `POST /ledger/earn-events` and keep zero-grant receipts. Independent groups may deliver in stages. A purchase with no eligible memberships gets a distinct no-target receipt.

### 3.3 Authoring & Dry-Run Paths

BEP operators (Program Managers) author Earning Rules in the JSON DSL via `loyalty-admin-bff`. Before publishing a Rule, they can run a **dry-run evaluator** that replays historical EarnEvents against the candidate Rule without writing Ledger entries.

```mermaid
sequenceDiagram
    actor pm as Program Manager
    participant abff as loyalty-admin-bff
    participant api as REST API Layer
    participant registry as Earn Source Registry
    participant engine as Rule Engine
    participant dsl as DSL Interpreter
    participant rules_db as earn_source<br/>earning_rule
    participant audit as Audit Log Writer
    Note over pm,audit: CRUD
    pm->>abff: Author rule JSON in BEP<br/>for earnSource=CARD_SPEND
    abff->>api: POST /programs/{id}/rules<br/>{ruleDsl, programId, earnSourceId}
    api->>registry: validateSchema(ruleDsl)
    registry->>dsl: validateGrammar(ruleDsl)
    dsl-->>registry: OK ∣ list of syntax errors
    registry->>rules_db: INSERT earning_rule<br/>(status=DRAFT)
    api->>audit: log(action=RuleCreated,<br/>actor=pm.keycloakId,<br/>before=null, after=ruleDsl)
    Note over pm,audit: Dry-run
    pm->>abff: Run dry-run<br/>over last 30 days of events
    abff->>api: POST /rules/{id}/dry-run<br/>{eventReplayWindow}
    api->>engine: dryRun(ruleId, window)
    Note right of engine: Engine pulls historical EarnEvents from a<br/>sampled read-side (or from an audit log of<br/>consumed offsets) — does NOT call<br/>loyalty-core. No Ledger entries written.
    engine->>dsl: eval(rule, event) × N
    engine-->>api: DryRunReport<br/>{n_events, n_matched,<br/>total_points_would_be_awarded,<br/>top_10_examples}
    api-->>abff: DryRunReport
    abff-->>pm: Render dry-run preview
    Note over pm,pm: Draft activation
    participant approvals as Core approvals
    abff->>approvals: Request activation of draft
    approvals->>api: Read draft program and revision
    approvals-->>abff: Pending request for independent checker
    abff->>approvals: Confirm with checker and bank evidence
    approvals->>approvals: Validate decision and persist APPLYING
    approvals->>api: GET /rules/{ruleId} and check activation receipt
    opt No receipt, expected version unchanged
        approvals->>api: PATCH /rules/{ruleId} with approved reference,<br/>request ID and version
        api->>rules_db: Persist ACTIVE and activation request ID
        api->>audit: Record activation
        api-->>approvals: Activated revision
    end
    approvals-->>abff: APPLIED or REVIEW
```

**Notes on authoring:**

- **DRAFT → ACTIVE transition is auditable** — every status change writes an `earning_audit_log` entry with the operator's `keycloak_id`, the before/after JSON, and timestamp. ≥ 7-year retention per [§7.4](../enterprise-architect.md#74-fraud-audit).
- **Simulation.** Evaluate without live grants or counter changes. The transaction may take a shared lock on a module grant. Actual membership, limits and evidence can change before release.
- **Dry-run event source is the EarnEvent replay log**, not raw producer events. This means dry-run respects whatever translation rules the Bridge applied (e.g. PAN-stripped, currency-normalised) — same input the live engine would see.

---

## 4. Component Inventory

| # | Component | Bounded context | Writes | Reads | Triggered by |
|---|---|---|---|---|---|
| 1 | **REST API Layer** | (Cross-cutting) | — | — | HTTPS / mTLS from `loyalty-admin-bff` |
| 2 | **Earn Event Consumer** | Earning | — | — | MSK topic `loyalty.earn.translated.v1` |
| 3 | **Earn Source Registry** | Earning | `earn_source`, `earning_rule` | `earn_source`, `earning_rule` | API: Earn Source / Rule CRUD; Engine: cache load |
| 4 | **Rule Engine** | Earning | Target snapshot and resolution in `earn_event_log` | `earning_rule`, `earn_source`, `idempotency_key` | Earn Event Consumer and delivery retries |
| 5 | **DSL Interpreter** | Earning | — (pure function) | — | Rule Engine (live + dry-run); Earn Source Registry (validate) |
| 6 | **Cap Counter** | Earning | `cap_counter` | `cap_counter` | Rule Engine (every potential fire) |
| 7 | **Audit Log Writer** | (Cross-cutting) | `earning_audit_log` | — | Every admin write via API (interceptor) |
| 8 | **Ledger Client** | (Anti-corruption) | — | — | Rule Engine (per prepared batch) |
| 9 | **Outbox Relay** | (Cross-cutting) | `outbox` (status transitions) | `outbox` | Internal scheduler (1s tick); publishes to MSK |
| 10 | **PolicyEvaluator and PolicyPreview** | Typed policies | Live decision records | Versions, caps and facts | Earn consumer or simulation |
| 11 | **PolicyFacts and FactUpgrades** | Observations and dependencies | `policy_fact`, `fact_upgrade` | Policy source permissions | Connector or approved upgrade |
| 12 | **BankModules and ModuleRunner** | Classifier | `bank_module`, `module_access`, review audit | Bank, program, digest | Package review, rule authoring and evaluation |
| 13 | **CapReleases** | Refund recovery | `cap_release` and returned usage | `returnable_grant` | Core cap release |
| 14 | **PolicyDelivery** | Earning | Partial and final progress, final outbox event | `policy_decision`, `idempotency_key`, source log and rule | Rule Engine, decision lookup, queue and historical simulation |

**Notes:**

- **Recovery.** A scheduled worker retries pending deliveries after consumer interruption. Acknowledging the receipt and staging any earned event share an Earning transaction.
- **DSL Interpreter is a pure function** — it takes `(rule, event, memberContext)` and returns `{points, qualifying, redeemable}`. No I/O, no side effects. This is what makes dry-run cheap and what lets us unit-test the rule semantics in isolation.
- **No `Rule Aggregate` per se** — Rules are configuration data, not domain entities with their own lifecycle behaviour. They live in `earning_rule` with a simple `status` column and a `dsl_json` blob. The Engine and Interpreter together provide the behaviour.

---

## 5. Loyalty-Owned Tables in `loyalty-earning RDS`

The [full inventory](../supporting-artifacts/data-catalogue.md#4-loyalty-earning)
covers V1–V16. Program grants are independent from package registration. A retired
grant blocks new references. Revocation preserves prior classifications and holds
affected work. Restoring a saved observation rechecks its source, type, unit and
required source reference. Use stored decisions for historical queries.


| Table | Purpose | Notes |
|---|---|---|
| **`earn_source`** | Catalogue of accepted Earn Source codes (e.g. `CARD_SPEND`, `TERM_DEPOSIT_OPENED`). | Tied to upstream producer topics; new Earn Source = new translation in the Bridge. |
| **`earning_rule`** | Per-Program Rules in the JSON DSL. Columns: `dsl_json`, `status`, `earn_source_id`, `program_id`, validity window. | DRAFT → ACTIVE → ARCHIVED. Never deleted (audit). |
| **`cap_counter`** | Per-`(programId, ruleId, memberId, window)` counters for daily / per-Member / per-Source caps. | Window-keyed; nightly job archives expired counters. |
| **`idempotency_key`** | Original compatibility keys and per-program pending or acknowledged deliveries. | Reuse the prepared payload on retry. |
| **`policy_decision`**, **`policy_fact`** | Frozen evidence, scoped observations, partial delivery and retention. | Investigate holds using the saved decision. |
| **`bank_module`**, **`module_access`** | Immutable packages and program authorization. | Review version and digest before use. |
| **`cap_history`**, **`returnable_grant`**, **`cap_release`** | Archived counters, original terms and restored points. | Recover only actual eligible reversals. |
| **`earn_event_log`** | Original event and frozen evaluation inputs. | Never expand the target set on replay. |
| **`earning_audit_log`** | Per-service audit trail for every BEP-originated Rule write. | `{actor_keycloak_id, action, entity_type, entity_id, before_json, after_json, occurred_at, prev_hash, row_hash}`. PostgreSQL enforces insert-only audit rows with hash links. Independent WORM archival and retention require deployment controls. |
| **`outbox`** | Transactional-outbox staging for `loyalty.earning.points_earned.v1`. | Staged on final acknowledgment of a nonempty grant set. |

---

## 6. External Edges Re-exposed from L2

| Direction | Counterparty | Mechanism | Triggers which component |
|---|---|---|---|
| Sync inbound | `loyalty-admin-bff` | REST/JSON via mTLS | REST API Layer → Earn Source Registry, Rule Engine (dry-run) |
| Sync outbound | `loyalty-core` | REST/JSON via mTLS | Ledger Client (per prepared batch) |
| Sync outbound | Private runner | HTTP, service key | [Bank Module SDK](../supporting-artifacts/extension-lab.md) validation and classification |
| Async inbound | `loyalty.ledger.cap_released.v1` | Kafka | Restore eligible usage once |
| Async inbound | Shared MSK Kafka — `loyalty.earn.translated.v1` (from `loyalty-integration-bridge`) | Kafka consumer | Earn Event Consumer → Rule Engine |
| Async outbound | Shared MSK Kafka — `loyalty.earning.points_earned.v1` | Kafka producer (Outbox Relay) | Outbox Relay |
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
