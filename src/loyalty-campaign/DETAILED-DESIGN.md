# loyalty-campaign — Detailed Design & User Guide

> **[Policy controls](../../docs/dsl/business-policies.md).** Drawing creation accepts `entryBudget` and `entriesPerMember`. Disabling `allowMultipleEntries` sets the latter to one. EntryService locks the drawing, recognizes replays and checks both budgets before inserting a new entry.

## Profile behavior

The deployment's default program code and ID are supplied through the bank profile.
The profile-only migration disables untouched demo fixtures on a fresh catalogue.
Preserve populated campaign data during upgrades. The Admin BFF resolves a drawing's
campaign to enforce program scope on winner reads. Bank IAM and role checks happen at
the edge. The direct campaign transition gate is distinct from Core's approval and
activation receipt workflow for earning rules and rewards.


A self-contained companion to [C4 L3 `loyalty-campaign`](../../docs/c4/level-3-loyalty-campaign.md),
the internal API ([`loyalty-campaign.yaml`](../../docs/openapi/internal/loyalty-campaign.yaml)) and
the domain events ([`asyncapi/loyalty-campaign.yaml`](../../docs/asyncapi/loyalty-campaign.yaml)).

---

## 0. What this service is

Two co-deployed bounded contexts:

- **Campaign** stores the program, dates and optional multiplier metadata. Earning evaluates its own rules.
- **Drawing** accepts entries, selects winners, persists the audit record and publishes outcomes. Automatic prize delivery remains outside the service.

---

## 1. Bounded context & neighbours

- **Inbound:** `loyalty-mobile-bff` (list active), `loyalty-admin-bff` (Campaign + Drawing CRUD),
  `loyalty-redemption` (the T-13 entry surface).
- **Outbound:** none synchronous — campaign only *emits* `loyalty.campaign.*` through the transactional
  outbox.
- **Owns:** `loyalty-campaign RDS` (campaign / drawing / entry / winner) and the `loyalty.campaign.*` topics.

---

## 2. The two state machines

```mermaid
stateDiagram-v2
    state Campaign {
        DRAFT --> SCHEDULED
        DRAFT --> LIVE
        DRAFT --> ARCHIVED
        SCHEDULED --> ARCHIVED
        SCHEDULED --> LIVE
        SCHEDULED --> ENDED : Close before launch
        LIVE --> ENDED
        ENDED --> ARCHIVED
    }
    state Drawing {
        OPEN --> CLOSED : Winners selected
        OPEN --> VOID : No entries
    }
```

`ARCHIVED` (Campaign) and `CLOSED`/`VOID` (Drawing) are terminal — every further transition is rejected.
The LIVE transition is **approval-gated** when the Campaign is economic; the close/void transition is the
only writer of a Drawing's terminal state and is guarded by a pessimistic row lock.

---

## 3. Winner Selection (the auditable heart) — L3 §3.3

Pure function `WinnerSelection.select(drawingId, drawAt, hmacSecret, entries, strategy, winnersCount)`:

1. `K = min(winnersCount, N)`; `N=0` → no winners (Drawing closes VOID).
2. **Seed** (`SEEDED_RNG`/`WEIGHTED`): `seedHex = HMAC-SHA256(secret, "drawingId|drawAt")`. The secret is
   the only non-public input — with it plus the immutable `entry_id` order and frozen per-entry weights, an
   auditor reproduces the exact winners. A `java.util.Random` is seeded from the HMAC's leading 8 bytes;
   the PRNG is deterministic (replay needs that) — unpredictability comes from the secret, not the PRNG.
3. **Draw without replacement:** uniform (partial Fisher–Yates) for `SEEDED_RNG`, cumulative-weight for
   `WEIGHTED`. `FIRST_N` takes the first K by arrival with **no seed** (`seedHex = null`).
4. Each winner carries `winnerIndex` = its position in the `entry_id`-ordered set, so K winners hold K
   distinct indices (`UNIQUE(drawing_id, winner_index)` holds by construction).

`winner_record` rows are insert-only (DB trigger + `@Immutable`); `GET /drawings/{id}/winners` is the audit
view.

---

## 4. The entry path (T-13) — L3 §3.2

```mermaid
sequenceDiagram
    participant orch as RedemptionOrchestrator
    participant adp as SweepstakesAdapter
    participant client as CampaignClient
    participant api as EntryController
    participant svc as EntryService
    participant db as campaign RDS (1 txn)
    orch->>adp: fulfil(SagaContext)
    adp->>adp: drawingId = ctx.param('drawingId')<br/>idempotencyKey = 'saga-{sagaId}-drawing-{drawingId}'
    adp->>client: recordEntry(drawingId, memberId, sagaId, key,<br/>weight?)
    client->>api: POST /drawings/{id}/entries<br/>{memberId, sagaId, idempotencyKey, weight?}
    Note over orch,api: campaign side (1 txn)
    api->>api: memberId & idempotencyKey present?<br/>(else 400 BAD_ENTRY)
    api->>svc: recordEntry(drawingId, memberId, sagaId, key,<br/>weight)
    svc->>db: Lock drawing and find existing entry by key
    alt Key already present
        svc->>svc: Compare drawing, member, saga and weight
        svc-->>api: Matching entry or IDEMPOTENCY_CONFLICT
        api-->>client: 200 replay or 409 conflict
    else New key
        svc->>db: Check entryBudget and entriesPerMember
        svc->>db: Conditional insert while OPEN and within window
        svc-->>api: New entry or limit / window conflict
        api-->>client: 201 created or 409 conflict
    end
    Note over orch,client: redemption maps the response onto the Saga
    alt 2xx (201 new OR 200 replay — both carry entryId)
        client-->>adp: entryId (String ref, CampaignClient ignores 201 vs<br/>200)
        adp-->>orch: FulfilmentResult.SUCCESS(entryRef)
    else 4xx/5xx (e.g. 409 DRAWING_CLOSED, or entryId null)
        client-->>adp: RuntimeException
        adp-->>orch: FulfilmentResult.FAILURE('campaign error: …')<br/>→ Saga compensates (release reservation, restore<br/>inventory)
    end
```

`POST /drawings/{id}/entries {memberId, sagaId, idempotencyKey, weight?}`, called by
`loyalty-redemption`'s SweepstakesAdapter inside a Member's Saga:

`EntryService` locks the drawing. Existing keys skip the capacity checks. A matching
entry returns 200 even after the budget is exhausted. A different drawing, member,
saga or weight returns `409 IDEMPOTENCY_CONFLICT`. New entries must pass the total
and per-member limits and the open-window insert. Weight affects selection only.

---

## 5. Winner selection and outcome events

```mermaid
sequenceDiagram
    participant sch as DrawingScheduler<br/>(@Scheduled, ShedLock)
    participant sel as WinnerSelectionService
    participant algo as WinnerSelection (pure fn)
    participant relay as OutboxRelay
    participant msk as loyalty.campaign.* (MSK)
    participant db as campaign RDS
    sch->>db: find OPEN drawings, draw_at ≤ now()
    loop each due drawing (own txn — one failure can't block the rest)
        sch->>sel: selectWinner(drawingId)
        sel->>db: SELECT … FOR UPDATE (pessimistic lock)
        alt status terminal (duplicated fire)
            sel-->>sch: no-op
        else OPEN
            sel->>db: entries ORDER BY entry_id (immutable order)
            alt N = 0
                sel->>db: drawing.markVoid() (status=VOID)
                sel->>relay: enqueue DrawingVoid (key=drawingId)
            else N exceeds 0
                sel->>algo: select(drawingId, drawAt, hmacSecret, entries,<br/>strategy, K=min(winnersCount,N))
                algo-->>sel: K winners {memberId, winnerIndex, seedHex}
                sel->>db: INSERT K winner_record rows (insert-only)
                sel->>db: drawing.close() (status=CLOSED)
                sel->>relay: enqueue 1× DrawingCompleted (key=drawingId)
                sel->>relay: enqueue K× WinnerSelected (key=memberId)
            end
        end
    end
    Note over sch,relay: Outbox relay drains async (PT1S tick, ShedLock)
    relay->>msk: publish PENDING rows
    Note right of msk: Outcome events record selection only.
```

```mermaid
flowchart TD
    A["ShedLock scheduler finds due OPEN drawings"] --> B["Select and lock one drawing per transaction"]
    B --> C{"Still OPEN?"}
    C -->|No| D["Skip duplicate execution"]
    C -->|Yes| E["Read entries by entry ID"]
    E --> F{"Any entries?"}
    F -->|No| G["Mark VOID and enqueue DrawingVoid"]
    F -->|Yes| H["Store K winners and close the drawing"]
    H --> I["Enqueue DrawingCompleted by drawing ID<br/>and WinnerSelected for each member"]
```

---

## 6. Authoring & the approval gate — L3 §3.2

```mermaid
sequenceDiagram
    participant abff as loyalty-admin-bff
    participant capi as CampaignController
    participant csvc as CampaignService
    participant dapi as DrawingController
    participant dsvc as DrawingService
    participant audit as AuditLogWriter
    participant db as campaign RDS (1 txn)
    Note over abff,db: Create campaign (always DRAFT)
    abff->>capi: POST /programs/{id}/campaigns<br/>{name, startsAt, endsAt, targetSegment?} (X-Actor)
    capi->>csvc: create(actor, programId, …)
    csvc->>db: INSERT campaign (status=DRAFT,<br/>multiplierRule/targetSegment stored as JSON)
    csvc->>audit: record(actor, CREATE, Campaign, id, before=null,<br/>after)
    audit->>db: prevHash = last row hash,<br/>rowHash = SHA-256(prev ‖ actor ‖ action ‖ … ‖<br/>after),<br/>INSERT campaign_audit_log
    capi-->>abff: 201 Created {status=DRAFT}
    Note over abff,abff: Transition campaign (approval-gated when economic)
    abff->>capi: PATCH /campaigns/{id} {status}
    capi->>csvc: transition(actor, id, target, bepApprovalRef)
    csvc->>db: load campaign
    Note right of csvc: !canTransitionTo(target) → 409<br/>ILLEGAL_TRANSITION target=LIVE &&<br/>isEconomic() && blank bepApprovalRef → 409<br/>MISSING_APPROVAL
    csvc->>db: UPDATE campaign status
    csvc->>audit: record(actor, TRANSITION, Campaign, id, before,<br/>after)
    audit->>db: append hash-chained row (insert-only trigger)
    capi-->>abff: 200 OK {new status}
    Note over abff,abff: Add a Drawing (OPEN, inherits programId)
    abff->>dapi: POST /campaigns/{id}/drawings<br/>{prize, entryWindowStart, entryWindowEnd,<br/>scheduledAt, selectionStrategy, winnersCount,<br/>limits}
    dapi->>dsvc: create(actor, campaignId, …)
    dsvc->>db: load campaign (404 if absent)
    dsvc->>db: INSERT drawing (status=OPEN, inherits programId)
    dsvc->>audit: record(actor, CREATE, Drawing, id, before=null,<br/>after)
    dapi-->>abff: 201 Created {status=OPEN}
```

- `POST /programs/{id}/campaigns` creates a Campaign as **DRAFT**.
- `PATCH /campaigns/{id}` transitions it. An illegal move is `409 ILLEGAL_TRANSITION`; a **LIVE** transition
  on an **economic** Campaign (one with a `multiplierRule`) without a `bepApprovalRef` is
  `409 MISSING_APPROVAL`. The internal service checks for a nonblank reference.
  The Admin BFF sends only `status` and creates campaigns without `multiplierRule`.
  The independent Earning rule activation controls actual point awards.
- `POST /campaigns/{id}/drawings` adds an OPEN Drawing (inheriting the Campaign's `programId`).
- Every admin write is recorded in `campaign_audit_log` — SHA-256 hash-chained + DB-immutable.

---

## 7. Data & config reference

**Tables** (`loyalty-campaign RDS`): `campaign`, `drawing`, `drawing_entry`, `winner_record` (insert-only),
`campaign_audit_log` (insert-only), `outbox`, `shedlock`. V1–V3 create the schema and align the sample program. V4 adds entry limits.

**Config** (`campaign.*`): `topics.{drawing-completed,winner-selected,drawing-void}`, `default-program-id`,
`default-program-code`, `selection.hmac-secret`, `scheduler.poll-cron`, `outbox.relay-batch-size`.

---

## 8. Implementation notes & divergences

- **Campaign status enum** — follows the OpenAPI contract (`DRAFT/SCHEDULED/LIVE/ENDED/ARCHIVED`), which is
  the authoritative wire interface. The C4 prose still names the older `DRAFT/ACTIVE/ARCHIVED`; the OpenAPI
  supersedes it.
- **`DrawingVoid` event** — the C4 §3.3 designs a distinct event for zero-entry drawings. We emit
  `DrawingVoid` on a distinct configurable topic (`loyalty.campaign.drawing_void.v1`) rather than overload
  `DrawingCompleted` with an empty winner set. Now catalogued in the `asyncapi` (and `event-catalogue.md`),
  partitioned by `drawingId`.
- **T-13 seam — now wired.** campaign's entry contract is `{memberId, sagaId, idempotencyKey, weight?}` →
  `DrawingEntry`. `loyalty-redemption`'s `CampaignClient`/`SweepstakesAdapter` now send the full contract —
  the `idempotencyKey` is derived from the Saga key (`saga-{sagaId}-drawing-{drawingId}`) so a Saga retry
  replays the same entry rather than duplicating — and read back `entryId` as the adapter's external ref.
  Pinned on the redemption side by `CampaignClientTest`.
- `WinnerSelected.prizeRewardId` is null. The drawing stores the prize JSON. Campaign makes no outbound redemption call and Redemption has no winner consumer.
- **Jackson 2/3 split** — Spring Boot 4's web layer is Jackson 3; the platform pins Jackson 2. Open-JSON DTO
  fields (`multiplierRule`, `targetSegment`, `prize`) are typed `Object` (Map/List trees), not tree nodes —
  the same approach redemption uses.
- **No outbound HTTP** — campaign serves REST and emits events only; the IT needs just Postgres + Kafka.

---

## 9. Run & operate

```bash
./gradlew test          # unit and Testcontainers integration tests (Postgres + Kafka)
./gradlew bootRun       # needs Postgres + Kafka
```

Requires a **JDK 25** toolchain. Flyway owns the schema (`ddl-auto: validate`). The Outbox Relay drains on a
1s ShedLock-guarded tick; the Drawing Scheduler polls per `scheduler.poll-cron` (default every minute),
ShedLock-guarded. The HMAC selection secret is rotated annually by platform SRE; `winner_record` retains the
seed hex so any past draw stays re-verifiable.
