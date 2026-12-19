# loyalty-earning

The **event-driven Rule Engine** — turns translated Earn Events into `Earned` Ledger entries
([C4 L3 `loyalty-earning`](../../docs/c4/level-3-loyalty-earning.md)).

Earning consumes `loyalty.earn.translated.v1` from Bridge. Bank profiles enable historical
target selection. The service freezes eligible members, rule definitions and source caps,
then delivers grants per program to Core. Independent v2 groups may post early. A supplement
must preserve every posted grant. A final receipt can have zero entries.
Only posted entries generate `loyalty.earning.points_earned.v1`. The default compatibility
stack resolves the current member for the configured default program.

> **New here?** Read [`DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/DETAILED-DESIGN.md) — a self-contained design + user guide
> (the DSL, the hot-path flow, authoring/dry-run, data/config reference, run & operate).

## Invariants it upholds

- **Idempotency.** Store one source event and an independent delivery key per program.
  Reject reuse with different customer, payload, source or transaction time.
- **Summation.** Each posted rule grant has its own reference. The scoped format is
  `eventId:programId.memberId.ruleId` with an additional `.index` for multiple benefits. Legacy references remain readable.
- **Caps.** An award must fit the applicable rule windows. A source limit can then reduce the
  award and return unused rule capacity. The pending request and cap change commit together.
- **DSL is constrained, not Turing-complete** — a small audited decision-table grammar, schema-validated
  at save; the interpreter is a **pure function** shared by the hot path and dry-run.
- **No direct Ledger writes** — earning is a *client* of core's Ledger API; it never touches `point_ledger`.
- **Transactional outbox** — `loyalty.earning.points_earned.v1` is staged in the engine's transaction and
  relayed to MSK separately (at-least-once; dedup downstream by `eventId`).

## Interrupted earn delivery

The Earning V4 migration preserves existing event keys. A new key stores the complete grant request
in the same transaction that consumes the cap. A delivery retry reuses that request even when tiers or
rules change. Core receives it with no Earning transaction open. Acknowledgement clears the pending
request. Only the final acknowledgement stages `PointsEarned` for the complete set.
A scheduled worker retries unresolved events and pending requests. Under `earning.recovery`,
`batch-size` defaults to 20 and `retry-seconds` to 60. Investigate persistent conflicts by
event ID and compare against the Core receipt before making any cap adjustments.

## Slice status

| Slice | Status |
|---|---|
| DSL Interpreter (pure: predicates, FIRST/COLLECT, RATE/FIXED, tier multiplier, rounding, perEventMax, balances) | Implemented |
| DSL Validator (networknt schema gate against `earning-rule.schema.json`) | Implemented |
| Cap Counter (window-key derivation + atomic conditional decrement) | Implemented |
| Rule Engine (idempotency → resolve → eval → cap → ledger → outbox → idempotency) | Implemented |
| Earn Event Consumer (`loyalty.earn.translated.v1`) + Member Resolver (REST → core) | Implemented |
| Ledger Client (REST → core `POST /ledger/earn-events`) + Outbox Relay + PointsEarned event | Implemented |
| Earn Source / Rule CRUD + dry-run + approval-gated status, hash-chained audit | Implemented |
| Dry-run evaluator over the EarnEvent replay store (side-effect-free) | Implemented |
| Cap Purge Job (nightly, ShedLock) | Implemented |

## Deployment behavior

Bank profiles use the member multiplier returned by Core, calendar windows in the bank
zone, and a 12-second Kafka session timeout. The unconfigured stack retains Kafka's default.
A submitted draft captures its revision. Core verifies the decision and the activation
endpoint records its request ID so a lost response can be checked. The V14 migration chain supports archived usage, partial delivery, source units and a minimum
retention period for policy decisions. Changing the cap window requires an approved reset. [DSL v2](../../docs/dsl/business-policies.md) selects a published version at event time
in bank mode. Keep v1 active for shadow comparison. Additional source families need a translation
and supported inputs.

## Build & run

Stack: **Java 25** · **Spring Boot 4.x** · **Spring Data JPA + PostgreSQL** · **Flyway** · **ShedLock**
· **Spring Kafka** · **networknt json-schema-validator** · **Gradle (Kotlin DSL)** — synced with
`loyalty-core` / `loyalty-integration-bridge`.

```bash
./gradlew test          # fast unit suite (DSL/caps/engine) + Testcontainers IT (Postgres + Kafka + WireMock-stubbed core)
./gradlew bootRun       # needs Postgres ($DB_URL), a Kafka broker ($KAFKA_BOOTSTRAP_SERVERS), and core ($CORE_BASE_URL)
```

> Requires a **JDK 25** toolchain. Flyway owns the schema; Hibernate runs `ddl-auto: validate`. The IT
> stubs core's Ledger API + member lookup with WireMock, so no sibling service is needed to run it.
