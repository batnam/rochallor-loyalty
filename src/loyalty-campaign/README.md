# loyalty-campaign

Campaigns + Drawings (sweepstakes) service — C4 L3 [`loyalty-campaign`](../../docs/c4/level-3-loyalty-campaign.md).
Internal API: [`loyalty-campaign.yaml`](../../docs/openapi/internal/loyalty-campaign.yaml) ·
events: [`asyncapi/loyalty-campaign.yaml`](../../docs/asyncapi/loyalty-campaign.yaml).

Co-locates two bounded contexts:

- **Campaign** stores the program, dates and optional targeting metadata. Admin BFF
  forwards status changes. An internal campaign carrying `multiplierRule` needs a
  nonblank `bepApprovalRef` to go LIVE. The public Admin DTOs omit both fields.
  Publish the actual bonus through an approved rule in Earning.
- **Drawing** — sweepstakes. Members enter via `loyalty-redemption`'s SweepstakesAdapter (the **T-13**
  surface). Both entry creation and settlement require the Drawing's program. Open entries
  predating V5 need [settlement review](../../docs/guides/maintainer.md) before selection.
  At `draw_at` the **Drawing Scheduler** waits for pending entries to settle. **Winner
  Selection** picks K winners from committed entries without replacement, records immutable winner rows, and emits
  `loyalty.campaign.*`. Selection records winners. Automatic prize redemption is outside this build.

## Bank profiles

The profile supplies the default program ID and code. The extra profile migration archives
unchanged sample campaigns and voids the empty sample draw on a fresh deployment. Check
existing entries before switching profiles. Drawing queries are scoped through the Admin
BFF, including winner lookup by drawing ID. The lab checks denied cross-program access
and scheduled winner selection. Rule and reward activation receipts do not extend to a
separate campaign approval workflow.

## Invariants

- **Auditable winner selection** — `SEEDED_RNG`/`WEIGHTED` derive the seed from `HMAC-SHA256(secret,
  drawingId|drawAt)`; the seed hex + the immutable `entry_id` order + frozen weights reproduce any draw.
  `FIRST_N` is arrival-deterministic (no seed). `winner_record` is insert-only; `UNIQUE(drawing_id,
  winner_index)` blocks duplicate slots.
- **Window-gated, idempotent entries** — lock the drawing before checking `entryBudget`
  and `entriesPerMember`. Set `allowMultipleEntries=false` to limit each member to one entry.
  The conditional insert enforces the open window. Matching replays use the original entry
  even at capacity. Reusing the key with a different payload returns a conflict.
- **Single-writer Drawing state** — `OPEN → CLOSED | VOID`; terminal states reject re-selection (a
  duplicated scheduler fire is a no-op), backed by a pessimistic `SELECT … FOR UPDATE`.
- **Tamper-evident audit** — every BEP write is SHA-256 hash-chained + DB-immutable.
- **No PII** — entries reference `memberId` only.

## Verification

Unit tests cover campaign and drawing transitions, winner selection and the economic
campaign gate. `CampaignIntegrationTest` exercises the V4 limits, replay conflicts,
concurrent entries, scheduled selection, outbox and audit against PostgreSQL and Kafka.
Campaign has no synchronous downstream service dependency.

## Build & run

```bash
./gradlew test          # unit and Testcontainers integration tests (Postgres + Kafka)
./gradlew bootRun       # needs Postgres + Kafka
```

Requires a **JDK 25** toolchain. Flyway owns the schema (`ddl-auto: validate`). The Outbox Relay and the
Drawing Scheduler run in-pod under ShedLock (one pod per tick). See
[`DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-campaign/DETAILED-DESIGN.md) for the state machines, the selection algorithm, the T-13
surface, and documented divergences.
