# loyalty-core

The **Membership + Ledger shared kernel** — the hot critical path of the Loyalty platform
([C4 L3 `loyalty-core`](../../docs/c4/level-3-loyalty-core.md)).

It co-locates two bounded contexts in one JVM / one Postgres transaction so that a Ledger insert and
everything it implies — balance projection, FIFO cohort consumption, Tier re-evaluation, Reservation
transition, and the outbox enqueue — **commit or roll back together**. It is the single source of
truth for a Member's points; `loyalty-earning` writes earn entries to it, `loyalty-redemption`
reserves against it, both BFFs read balance/tier/ledger from it, and it consumes the
`loyalty.member.lifecycle.v1` events `loyalty-integration-bridge` produces.

> **New here?** Read [`DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/DETAILED-DESIGN.md) — a self-contained design + user
> guide (concepts, the commit write-path, per-flow walkthroughs, data/config reference, run &
> operate). You should not need to read the code to understand the service.

## Invariants it upholds

- **Append-only Ledger** — `point_ledger` is never UPDATEd/DELETEd (`@Immutable` entity **and** a
  Postgres trigger that rejects mutation).
- **Idempotency** — `(sourceRef, entryType)` is unique; replays are silent no-ops.
- **Single writer per table / per column** — exactly one component mutates each table (the L3
  "Writes" column); balance/tier/lifecycle columns of `member` have distinct writers.
- **Two-phase redemption** — `reserve → commit | release`; reservations are mutable rows, never
  Ledger entries; only `commit` writes a `Redeemed` entry.
- **Transactional outbox** — `loyalty.ledger.*` / `loyalty.member.*` events are staged in the same
  transaction as the business write and relayed to MSK separately (at-least-once; dedup by `eventId`).

## Upgrading Core to V27

Drain Core writers before running Flyway and resume with the upgraded version. V26 records FIFO
allocations in `reservation_cohort`. For live legacy holds it reconstructs allocations in reservation
ID order from remaining credits already posted and eligible at hold creation. V25 did not preserve
the exact split. Reconcile outstanding holds against the ledger before resuming settlements.
Keep the allocation table when restoring Core. Old writers cannot maintain it.

V27 opens a `CLOSURE_REVIEW` for each affected historical or incoming award. Check the
[approval queue](../../docs/USER-GUIDE.md) after upgrading. Backfill leaves balances unchanged.
Closure receipts deduplicate incoming events by ID. For older closures Core can also identify
a repeated effective timestamp recorded for the same member.

## Payment reversals

V9 added the legacy lookup index. Drain legacy writers before accepting amount-bearing refunds.
An event ID identifies one source event across its targets. Earning submits grants after caps to `POST /ledger/earn-events`.
A final receipt proves the evaluation finished, even for zero grants. A partial receipt
can only gain additional grants. An incoming refund covers posted grants immediately.
Core applies the cumulative refund to any later supplements in the posting transaction. The older single-entry
API remains available for existing callers. It cannot establish the original payment amount.
When legacy grants exist without a complete receipt, Core rejects a new evaluation with
`EARN_CONFLICT`, including a changed rule set or an empty result. Keep the pending request
for reconciliation against the old event and granted entries. Never bypass this check by
changing the event ID. Plan the V9 ledger index build during the writer drain.

Core serializes grants and refunds by event ID. For each original rule grant, it calculates the
floor of the refunded fraction times the actual grant, separately for each balance. It posts only
the difference from the previous target and links the compensating entry to the original entry and
refund ID. The original cohort and qualifying window apply. Spent points may produce debt.
By default the cap stays spent. With `restoreCap`, Earning receives a deduplicated release
for the recovered amount. Optional recovery floors protect held points and record shortfalls.
See [policy settings and recovery](../../docs/dsl/business-policies.md).

Operations can page through `GET /reconciliation/refunds?after=0` by ID. Investigate old `WAITING`
cases against ingress using the original event ID. Check `REJECTED` reasons and conflicting replays
against the bank statement. `REVIEW` covers partial refunds with missing evidence, fixed awards
or amount thresholds, refunds involving expired points, and refunds overlapping a closure debit. Preserve the original rows.
Do not send an amountless reversal to clear a disputed partial refund.

## Rule approval and coordination

V23–V25 add submission keys, frozen rule requirements and the workflow outbox.
A keyed retry resolves the original case within the bank. Reusing the key for another
actor, rule or expected revision returns `409 SUBMISSION_CONFLICT`. Core checks the
approved revision and content, then matches Earning's receipt to the rule, program
and approval request before marking it `APPLIED`.

[Rochallor Engine](../../docs/guides/workflow-engine.md) observes `RULE_ACTIVATION`
for Program 1 in base Compose. Bank profiles require explicit routing. Core uses
`WorkflowEngine` and its REST adapter for instance operations. Compare
the Core decision with the separate workflow state. Pause new proposals on ambiguous
history. Keep open cases with their original owner across cutovers and restarts.

## Slice status

| Slice | Status |
|---|---|
| Ledger earn write path (`POST /ledger/earn`) → balance + cohort + tier + outbox | Implemented |
| Two-phase reservation (`POST /reservations`, `/commit`, `/release`) + FIFO cohort consume | Implemented |
| Member projection read (`GET /members/{id}/programs/{pid}/projection`) | Implemented |
| Membership opt-in / opt-out + Member-Lifecycle Consumer (`loyalty.member.lifecycle.v1` → close) | Implemented |
| Tier Projection (recompute on `qualifyingDelta ≠ 0`) | Implemented |
| Outbox Relay (`@Scheduled` drain → MSK) | Implemented |
| Expiry Job (nightly with ShedLock and program lock, on re-enrollment with member lock) | Implemented |
| Reservation TTL Sweeper (60s, ShedLock) | Implemented |
| Approval requests, independent checker verification, owner receipts and audit trail | Implemented |

## Bank deployments

Core registers an exact external identity pair and uses a separate member ID per program.
The deployment pins identity source, format, zone and program registry. Terms, tiers and
expiry live here. On a bank profile, `GET /members/earn-targets` returns the programs
active at `occurredAt`. Missing pre-migration history returns a conflict by default.
With `includeGaps=true`, only the affected program returns `HISTORY_UNKNOWN`.
A closed identity requires fresh bank evidence at `POST /members/reverification` followed
by explicit enrollment. Rejoining processes overdue cohorts and reevaluates the tier under the member lock.
An event with no eligible membership gets a durable no-target receipt. A later enrollment
cannot make it eligible on replay. An approved pre-enrollment exception must be eligible at the time of purchase and allowed by the bank.

Protected cashback holds remain in available-balance calculations beyond the normal TTL.
Only the matching order can settle them. Check the independent bank outcome before release.

Redemption uses `POST /reservations/cashback/{orderId}/fence` for an order awaiting its
first reservation. Core serializes the check with reserve. An existing hold is returned
unchanged. If none exists, V28 stores the order key and later reserve calls return
`409 CASHBACK_FENCED`. Retain those keys across restores. Drain all pre-V28 Core instances
and in-flight reservation calls before enabling Redemption V12. Older Core binaries can
create holds for orders already cancelled by the new recovery worker.

Core stores the maker, checker and protected proof fingerprint, locks the approved target
revision and resumes interrupted activations by checking the owner's receipt. Cluster mTLS
and external audit archival remain deployment responsibilities.

## Build & run

Stack: **Java 25** · **Spring Boot 4.x** · **Spring Data JPA + PostgreSQL** · **Flyway** · **ShedLock**
· **Spring Kafka** · **Gradle (Kotlin DSL)** — synced with `loyalty-integration-bridge`.

```bash
./gradlew test          # end-to-end IT against Testcontainers Postgres + Kafka (skipped if Docker absent)
./gradlew bootRun       # needs Postgres ($DB_URL) + a Kafka broker ($KAFKA_BOOTSTRAP_SERVERS)
```

> Requires a **JDK 25** toolchain (the build pins `languageVersion = 25`). Flyway owns the schema;
> Hibernate runs `ddl-auto: validate`.
