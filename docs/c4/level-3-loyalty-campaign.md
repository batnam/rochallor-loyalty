# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-campaign`

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference design and lab implementation |
| Last updated | 2026-12-20 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.3 |
| Preceding view | [`level-2-containers.md`](level-2-containers.md) |
| Sibling views | [`level-3-loyalty-core.md`](level-3-loyalty-core.md), [`level-3-loyalty-redemption.md`](level-3-loyalty-redemption.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **[Policy controls](../dsl/business-policies.md).** EntryService serializes budget checks by drawing. The drawing and member limits count entries. Weights affect selection only.

> **Implemented lab behavior.** Campaign and drawing records belong to a program. Use the program-scoped reward and membership when recording a drawing entry. Bank profiles supply the business calendar. The test deployments use synthetic data and the local audit infrastructure. External archive and production scheduler requirements below describe the target environment. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 3 — Component** view for the `loyalty-campaign` service. Its single job is to answer:

> **What components live inside `loyalty-campaign`, how do they author and schedule Drawings, and how are winners selected fairly and auditably?**

The [Campaign container](level-2-containers.md#31-static-topology) stores campaign metadata and owns the drawing lifecycle. Redemption submits entries. Campaign records winners and publishes the outcome. Earning owns the rules that award campaign points.

**In scope:**

- The application-level components inside `loyalty-campaign`.
- Campaign + Drawing aggregates, their lifecycle, and the Entry ledger.
- The Winner Selection algorithm and its audit trail.
- Redemption calls Campaign to record a sweepstakes entry. Selection and publication complete the Campaign flow.

**Out of scope (deliberately):**

- How `loyalty-earning` applies a Campaign multiplier — that lives in the DSL Interpreter inside [`loyalty-earning`](level-3-loyalty-earning.md). `loyalty-campaign` only *exposes* active multipliers; it does not evaluate them.
- Reward fulfilment internals — Drawings reuse the same Cashback / Voucher pipeline owned by [`loyalty-redemption`](level-3-loyalty-redemption.md).

---

## 2. Reading the Diagrams

`loyalty-campaign` has three execution modes: **request-driven** (BEP authors Campaigns / Drawings, Mobile BFF lists active ones), **entry-driven** (`loyalty-redemption` records a Sweepstakes entry via the SweepstakesAdapter), and **scheduled** (Drawing Scheduler fires Winner Selection at the configured close time). We use **three sub-views**:

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All components + tables + structural relationships | *What lives inside `loyalty-campaign`?* |
| **§3.2 Entry & Authoring Path** | Member entry recording + BEP authoring | *How do entries land and how are Drawings configured?* |
| **§3.3 Winner Selection** | Scheduler, selection, immutable winner rows and outbox | What evidence supports the draw? |

**Common legend** is identical to [`level-3-loyalty-core.md` §2](level-3-loyalty-core.md#2-reading-the-diagrams).

---

## 3. The Diagrams

The static view shows the reference topology. See the [service guide](../services/loyalty-campaign.md) and the component inventory in §4 for the current implementation.


### 3.1 Static Topology

```mermaid
flowchart TB
    n_mbff["loyalty-mobile-bff"]
    n_abff["loyalty-admin-bff"]
    n_redm["loyalty-redemption"]
    n_msk["Shared MSK Kafka"]
    n_cron["Spring @Scheduled<br/>(in-pod, ShedLock-guarded)<br/>polls drawing.draw_at every 1 min"]
    subgraph section1["loyalty-campaign"]
        subgraph section2["Inbound"]
            n_api["REST API Layer"]
        end
        subgraph section3["Campaign Context"]
            n_camp["Campaign Aggregate"]
        end
        subgraph section4["Drawing Context"]
            n_draw["Drawing Aggregate"]
            n_entry["Entry Service"]
            n_sched["Drawing Scheduler"]
            n_winner["Winner Selection"]
        end
        subgraph section5["Cross-cutting"]
            n_audit["Audit Log Writer"]
            n_relay["Outbox Relay"]
        end
        subgraph section6["Data Tier (loyalty-campaign RDS)"]
            n_t_camp[("campaign")]
            n_t_draw[("drawing")]
            n_t_entry[("drawing_entry")]
            n_t_winner[("winner_record")]
            n_t_audit[("campaign_audit_log")]
            n_t_outbox[("outbox")]
        end
    end
    n_mbff -->|"list active campaigns,<br/>list active drawings"| n_api
    n_abff -->|"CRUD"| n_api
    n_redm -->|"Drawing.recordEntry() (T-13<br/>entry)"| n_api
    n_api --> n_camp
    n_api --> n_draw
    n_api --> n_entry
    n_api --> n_audit
    n_cron -->|"trigger at draw close time"| n_sched
    n_sched -->|"selectWinner(drawingId)"| n_winner
    n_winner -->|"closeDrawing(winnerId)"| n_draw
    n_winner -->|"enqueueEvent(WinnerSelected)"| n_relay
    n_camp --> n_t_camp
    n_draw --> n_t_draw
    n_entry --> n_t_entry
    n_winner --> n_t_winner
    n_audit --> n_t_audit
    n_relay --> n_t_outbox
    n_relay -->|"loyalty.campaign.*"| n_msk
    n_msk -.- info7["Drawing and winner events describe the<br/>outcome. Automatic prize delivery is outside<br/>this build."]
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_mbff,n_abff,n_redm,n_msk external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_api,n_camp,n_draw,n_entry,n_sched,n_winner,n_audit,n_relay service
    classDef storage fill:#26084720,stroke:#9271C6,stroke-width:2px
    class n_t_camp,n_t_draw,n_t_entry,n_t_winner,n_t_audit,n_t_outbox storage
```

### 3.2 Entry & Authoring Path

Two flows on the same surface. The hot flow is **entry recording** — a Member redeems an "Enter Drawing" Reward via Mobile BFF → `loyalty-redemption`'s SweepstakesAdapter → calls back into `loyalty-campaign`'s `Drawing.recordEntry`. The cool flow is BEP authoring.

```mermaid
sequenceDiagram
    actor cm as Campaign Manager
    participant abff as loyalty-admin-bff
    participant api as REST API Layer
    participant camp as Campaign Aggregate
    participant draw as Drawing Aggregate
    participant entry as Entry Service
    participant db as campaign<br/>drawing<br/>drawing_entry
    participant audit as Audit Log Writer
    Note over cm,audit: Authoring: Campaign
    cm->>abff: Create Campaign<br/>{programId, name,<br/>starts_at, ends_at,<br/>multiplier_rule}
    abff->>api: POST /campaigns
    api->>camp: create(campaignDsl)
    camp->>db: INSERT campaign<br/>(status=DRAFT)
    api->>audit: log(CampaignCreated)
    cm->>abff: Activate
    abff->>api: PATCH /campaigns/{id}<br/>{status=ACTIVE}
    api->>camp: activate(id)
    camp->>db: UPDATE status=ACTIVE
    api->>audit: log(CampaignActivated)
    Note over cm,audit: Authoring: Drawing
    cm->>abff: Create Drawing<br/>{programId, prize,<br/>entry_window, draw_at}
    abff->>api: POST /drawings
    api->>draw: create(drawingDsl)
    draw->>db: INSERT drawing<br/>(status=OPEN, draw_at)
    Note over cm,db: Entry recording (hot, called from SweepstakesAdapter)
    Note over abff,api: This is the T-13 surface — called by<br/>loyalty-redemption.SweepstakesAdapter inside<br/>the Member's redemption Saga.
    participant redm as loyalty-redemption
    redm->>api: POST /drawings/{id}/entries<br/>{memberId, sagaId,<br/>idempotencyKey}
    api->>entry: recordEntry(drawingId, memberId, idempKey)
    entry->>db: Lock drawing and find idempotency key
    alt Key exists
        entry->>entry: Check drawing, member, saga and weight
        entry-->>api: Existing entry or IDEMPOTENCY_CONFLICT
        api-->>redm: 200 or 409
    else New entry
        entry->>db: Check drawing budget and member limit
        entry->>db: Conditional insert if OPEN and in window
        entry-->>api: Entry or limit / window failure
        api-->>redm: 201 or 409
    end
```

**Notes on entries:**

- Matching replays return the stored entry even when a drawing has reached capacity.
- V4 limits count entries. `entryBudget` applies to the drawing and `entriesPerMember` to an individual. `allowMultipleEntries=false` imposes one entry per member. Weight is used in selection only.

### 3.3 Winner Selection and Publication (T-13)

The scheduler locks each due drawing. A nonempty drawing closes with immutable
winner rows and outbox events. An empty drawing becomes `VOID`. The implementation
stops at outcome publication. Automatic prize fulfillment is a future integration.

```mermaid
sequenceDiagram
    participant cron as Spring @Scheduled<br/>(every 1 min, ShedLock)
    participant sched as Drawing Scheduler
    participant winner as Winner Selection
    participant db as drawing<br/>drawing_entry<br/>winner_record
    participant relay as Outbox Relay
    participant msk as loyalty.campaign.*
    cron->>sched: trigger(drawingId, scheduled_at)
    sched->>winner: selectWinner(drawingId)
    winner->>db: SELECT … FROM drawing<br/>WHERE id=:id AND status=OPEN<br/>FOR UPDATE
    Note right of db: Pessimistic lock — only one pod may select a<br/>winner per drawing. Defensive against<br/>duplicated fires from drift / clock skew.
    winner->>db: SELECT count(*) FROM drawing_entry<br/>WHERE drawing_id=:id
    Note right of db: N = total entries. If N=0 → no winner,<br/>Drawing closes as VOID.
    alt N exceeds 0
        winner->>winner: K = min(winners_count, N)
        winner->>winner: seed = sha256(<br/>drawingId ∣∣ draw_at ∣∣<br/>HMAC_secret)
        Note right of winner: SEEDED_RNG/WEIGHTED replay from seed +<br/>immutable entry order (+ frozen weights).<br/>FIRST_N uses entry_id order, no seed. HMAC<br/>secret rotated annually.
        winner->>winner: pick K distinct winners per<br/>selection_strategy (no replacement)
        winner->>db: SELECT entries<br/>FROM drawing_entry<br/>ORDER BY entry_id<br/>(weight for WEIGHTED)
        winner->>db: INSERT K winner_record rows<br/>(drawingId, memberId,<br/>seed_hex, winner_index, drawn_at)
        winner->>db: UPDATE drawing SET status=CLOSED
        winner->>relay: enqueueEvent(DrawingCompleted{winnerMemberIds})<br/>+ K x WinnerSelected{memberId, winnerIndex}
    else N = 0
        winner->>db: UPDATE drawing SET status=VOID
        winner->>relay: enqueueEvent(DrawingVoid)
    end
    Note over cron,relay: Publish results
    relay->>msk: DrawingCompleted and WinnerSelected, or DrawingVoid
    Note right of msk: No automatic prize order
```

**Why this design:**

- **Seeded-RNG, not "live randomness"** — for `SEEDED_RNG`/`WEIGHTED` the seed is derived deterministically from `(drawingId, draw_at, HMAC_secret)`. The HMAC secret is the only non-public input; with it — plus the immutable `entry_id` order and **frozen** per-entry weights — an auditor reproduces the selection. Without it, an attacker watching public state can't predict the winners. `FIRST_N` uses no seed: winners are the first K by `entry_id`, fair by arrival transparency.
- **K winners without replacement** — `K = min(winners_count, N)`; one `DrawingCompleted` summary + K `winner_record` rows / `WinnerSelected` events. `UNIQUE(drawing_id, winner_index)` blocks duplicate selection. `WEIGHTED` weights are frozen in `drawing_entry.weight` at entry time so a later tier change can't break replay.
- **Pessimistic lock on `drawing` during selection** — belt-and-braces against duplicated fires (ShedLock guarantees one Pod per tick at the application level; the `SELECT … FOR UPDATE` + `status=OPEN` predicate adds a second line of defence at the row level).
- **Prize verification.** Check the immutable winner record and reconcile any external delivery separately.
- **VOID outcome** — Drawings with zero entries close as VOID and emit a distinct event, so BEP can review and (if desired) re-run with extended dates.

---

## 4. Component Inventory

| # | Component | Bounded context | Writes | Reads | Triggered by |
|---|---|---|---|---|---|
| 1 | **REST API Layer** | (Cross-cutting) | — | — | HTTPS / mTLS from BFFs and `loyalty-redemption` |
| 2 | **Campaign Aggregate** | Campaign | `campaign` | `campaign` | API: Campaign CRUD + activation |
| 3 | **Drawing Aggregate** | Drawing | `drawing` | `drawing` | API: Drawing CRUD + activation; Winner Selection: close |
| 4 | **Entry Service** | Drawing | `drawing_entry` | `drawing`, `drawing_entry` | API: `Drawing.recordEntry` (T-13 inbound) |
| 5 | **Drawing Scheduler** | Drawing | — | `drawing` | Spring `@Scheduled` in-pod every 1 min, ShedLock-guarded; polls for Drawings with `status=OPEN AND draw_at <= now()` |
| 6 | **Winner Selection** | Drawing | `winner_record`, `drawing` (status close) | `drawing`, `drawing_entry` | Drawing Scheduler |
| 7 | **Audit Log Writer** | (Cross-cutting) | `campaign_audit_log` | — | Every admin write via API (interceptor) |
| 8 | **Outbox Relay** | (Cross-cutting) | `outbox` | `outbox` | Internal scheduler (1s tick) |

---

## 5. Loyalty-Owned Tables in `loyalty-campaign RDS`

| Table | Purpose | Notes |
|---|---|---|
| **`campaign`** | Per-Program Campaign definitions (multiplier rule, validity window). | Authored in BEP; status `DRAFT → SCHEDULED → LIVE → ENDED → ARCHIVED`. |
| **`drawing`** | Per-Program Drawing (sweepstakes) definitions: prize, entry window, draw time. | Status `OPEN → CLOSED` or `OPEN → VOID`. |
| **`drawing_entry`** | One row per Member entry per Drawing. | `idempotency_key` unique; `(drawing_id, member_id)` non-unique if Drawing allows multiple entries. |
| **`winner_record`** | One immutable row **per winner** (K per drawing): `{drawingId, memberId, seed_hex, winnerIndex, drawn_at}`. | Audit-replayable for `SEEDED_RNG`/`WEIGHTED` (row + HMAC secret + frozen entries/weights); `seed_hex` NULL for `FIRST_N`. |
| **`campaign_audit_log`** | Per-service audit trail for every BEP-originated Campaign / Drawing write. | PostgreSQL enforces insert-only audit rows with hash links. Independent WORM archival and retention require deployment controls. |
| **`outbox`** | Transactional-outbox staging for `loyalty.campaign.*`. | Drained by Outbox Relay. |
| **`shedlock`** | ShedLock distributed-lock table for in-pod `@Scheduled` methods. | Required because `loyalty-campaign` runs multi-Pod. |

---

## 6. External Edges Re-exposed from L2

| Direction | Counterparty | Mechanism | Triggers which component |
|---|---|---|---|
| Sync inbound | `loyalty-mobile-bff` | REST/JSON via mTLS | REST API Layer → Campaign / Drawing list |
| Sync inbound | `loyalty-admin-bff` | REST/JSON via mTLS | REST API Layer → Campaign / Drawing CRUD |
| Sync inbound | `loyalty-redemption` | REST/JSON via mTLS | REST API Layer → Entry Service (T-13) |
| Async outbound | Shared MSK Kafka — `loyalty.campaign.*` | Kafka producer (Outbox Relay) | Outbox Relay |
| JDBC | `loyalty-campaign RDS` | JDBC (HikariCP) | All components owning a table |

---

## 7. Invariants & Cross-References

- **Winner selection** — K winners without replacement via `selection_strategy` (`SEEDED_RNG`/`WEIGHTED` are seed-replayable; `FIRST_N` is arrival-deterministic). HMAC secret rotation is owned by the platform SRE; `winner_record` retains the seed hex (NULL for `FIRST_N`) plus the frozen entry order/weights so any past selection can be verified.
- **`drawing_entry.idempotency_key` is unique** — Saga replays cannot enter a Member twice.
- **Window enforcement at the DB level** — entries are gated by a single conditional INSERT; no SELECT-then-INSERT race.
- **Entry and outcome.** The original order buys an entry. Winning does not create another redemption.
- **No PII inside `loyalty-campaign`** — entries reference `memberId` only; display-name lookups happen at the BFF, never persisted.

Next L3 view: [`level-3-loyalty-integration-bridge.md`](level-3-loyalty-integration-bridge.md) — per-topic consumers, schema translation, velocity anomaly.

---

*End of document.*
