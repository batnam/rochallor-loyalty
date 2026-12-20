# Rochallor Loyalty Platform — Test Pyramid Plan

The [policy regression suite](../dsl/business-policies.md) exercises real services in `e2e/test_policy.py`. It checks source caps against preview, replay, shadow cutback, refunds, expiry proposal rejection and independent fact-upgrade approval. Browser coverage in `e2e/policy_studio.cjs` checks the expression round trip, read-only restrictions and narrow screens. Core and Earning integration tests use real PostgreSQL for concurrent updates, missing history, partial receipts and recovery.

## Workflow regression checks

The default E2E stack waits for `workflow-init` to succeed. Verify the Core observation reaches `MATCHED` after approval. For vouchers, compare the completed Engine steps with the saga, reservation and inventory. A decline must release once despite duplicate callbacks. Expiry must finish without a settlement job. Verify that Engine variables contain only the reference and result. Replay and conflicting job tests run in Redemption.

The [Engine runbook](../guides/workflow-engine.md) covers definition checks, recovery and the separate workflow database. The recorded results below describe the earlier baseline.

## Executed lab checks

The [19 December 2026 extension report](extension-verification.md) records the later run on seven pinned service images. The following results belong to that run. Regenerate evidence when changing a contract, SDK package, profile or service image.

| Suite | Result | Scope |
|---|---|---|
| Java | 369 passed | Core 115, Earning 94, Redemption 70, Campaign 37, Admin 16, Mobile 12, Bridge 25 |
| Tooling | 35 passed | 13 contract, 15 deployment and 7 simulator checks |
| Extracted Integration SDK | 68 passed, 16 skipped | A, B and C with profile-specific capabilities |
| Extracted Bank Module SDK | 3 passed | Package contract, samples and rejected functions |
| Default E2E | 60 passed | Seven services, PostgreSQL, Kafka, two matching reconciliations and a separate four-database restore |
| Profile and SDK | 6 passed | Identity, currency, mapping and capabilities |
| Bank journeys | 12 passed | Kafka, HTTP, SOAP, SFTP, up to three programs, quote changes, recovery, refunds and cutover |
| Protected controls | 15 passed | Authorization, approval races and recovery, step-up, re-enrollment and Chrome on A, B and C |
| Bank B operations | 1 passed | Two workers, 212 source events and 318 grants with worker interruption and broker recovery |
| Extension lab | 108 passed | 36 per bank, including embedded Studio, module execution and workflow recovery |

All three bank journeys deliver a pre-enrollment purchase late, replay it and reverse it. The default policy yields zero points and `NO_POINTS` on the refund. In B and C an interrupted second program resumes against the original grant set. The restore drill excludes ShedLock, Kafka offsets and live cutover.

The earlier policy run at `fe42f2d` recorded 360 Java tests and a 58-table restore. For the current migration and table inventory see the [data catalogue](data-catalogue.md). The following criteria describe lab coverage and proposed production checks.

### Additional policy coverage

| Criteria | Regression and expected outcome |
|---|---|
| BR-T03, BR-T08 | Earning distinguishes both occurrences of the same New York wall time. An unsupported node or a frozen revision mismatch stops only the affected program. |
| BR-T04, BR-T29 | Two makers compete for one successor. Only one applies. Chrome checks standalone and embedded drafts, read-only enforcement and program scope using lab IAM and a simulated embedding page. |
| BR-T07 | A price change from 300 to 450 leaves the accepted order at 300. A stale quote for a new order returns 409. The earlier approval remains independently retriable. |
| BR-T09, BR-T10, BR-T11 | Reject incompatible units, an unauthorized override and uncertain exclusive matches. Verify disjoint boundaries and replay after the last permitted use. |
| BR-T15 | Keep the same membership, one lifetime welcome award and only unexpired points. Verify the balance under a concurrent expiry, tier, waiting period and reverification after closure. |
| BR-T26 | After spending 800, a ceiling of 500 leaves zero. A ceiling of 1,500 leaves 700. Changing the accounting window requires an approved reset. |
| BR-T28, BR-T30 | P1 and P3 finish at 100 and 200. P2 accepts 150 once from the original feed window after outages. Ignore future, stale and incompatible observations. |
| BR-T36 | P1 earns 10, 20 and 10 through shadow, activation and rollback. Other programs remain at 10. Reverse-order replay preserves entry IDs. A stale shadow version leaves v1 operational. |
| BR-T37 | A 90-day decision hold blocks early deletion. Unsafe retention or token budgets leave the current revision effective. |

The tests use a stored revision mismatch to simulate deployment skew. They do not exercise live mixed-version clusters or an actual bank portal.

To reproduce, use [the E2E guide](https://github.com/batnam/rochallor-loyalty/tree/main/e2e) and [deployment runbook](../deployments/README.md). Keep the commit, SDK checksum and seven image IDs consistent across reports. A short local run leaves the sustained load and 24–72 hour soak, standby failover, controlled rollback, live bank certification and operational sign-off open.


> **Artifact §10.4** of [`enterprise-architect.md`](../enterprise-architect.md#104-supporting-artifacts).
> The verification strategy across **unit / contract (OpenAPI + AsyncAPI) / integration / E2E / load**. It consumes the contracts in [`docs/openapi/`](https://github.com/batnam/rochallor-loyalty/tree/main/docs/openapi) and [`docs/asyncapi/`](https://github.com/batnam/rochallor-loyalty/tree/main/docs/asyncapi), the schema in [`data-catalogue.md` §10](data-catalogue.md#10-flyway-migrations), the critical flows in [§4.6](../enterprise-architect.md#46-critical-sequence-flows), and the abuse cases in [`docs/threat-model.md`](threat-model.md).

---

## 1. Principles

1. Verify `balance = Σ(deltas)` per member and program, including reversals, expiry and outstanding holds. Compare available points separately from posted points.
2. Prioritize replay, authorization and concurrency for earn, redeem, adjustment and clawback.
3. Exercise PostgreSQL constraints and migrations in integration tests. Use real Kafka for end-to-end delivery checks.
4. Validate the bank boundary against the SDK fixtures. Review other API and event changes using [§5](#5-schema-evolution-review).
5. Keep deterministic inputs for DSL evaluation and draw replay. The coverage matrix below is a test plan. The [CI inventory](#10-cicd-gates) lists automated jobs.

---

## 2. Layer 1 — Unit (pure logic)

Fast, no I/O. The highest-value targets are the pure, money-affecting algorithms:

| Component | Service | What to assert |
|---|---|---|
| **DSL interpreter** | earning | Each primitive (condition, earn-formula, cap) against golden in/out vectors; malformed DSL rejected at parse; no side effects |
| **Rule evaluation → deltas** | earning | Correct qualifying/redeemable deltas; multiplier/tier interaction; cap arithmetic |
| **Ingress translators** | Bridge | Verify the canonical source, amount normalization, customer key and reversal lineage for v1 and v2 |
| **FIFO cohort consumption** | core | Oldest cohort first; partial consumption; `consumed + expired ≤ original` |
| **Tier evaluation** | core | Threshold crossing up; no downgrade on redeem; qualifying-metric windows |
| **Saga state machine** | Redemption | Verify transitions from `RESERVED` through `FULFILLING` or `RECONCILING`. Terminal states are `COMMITTED`, `RELEASED` and `FAILED`. |
| **Seeded-RNG winner selection** | campaign | Deterministic given `(seed, ordered entries)`; reproduces `winner_record.winner_index` |
| **Expiry date snapshot** | core | `expires_at = earn_ts + program/tier expiry`; tier override |

---

## 3. Layer 2 — Contract

### 3.1 REST (OpenAPI)
Use the [API inventory](api-catalogue.md) to compare controller paths, headers, response codes and schemas. Check owner-scoped reads, wrong program grants, stale quotes and step-up proof binding in protected profiles. Add provider and consumer coverage as Mobile and BEP publish their expectations.

### 3.2 Async (AsyncAPI)

The [event catalogue](event-catalogue.md) distinguishes six ingress channels, internal publications and planned notifications. Run `python -m pytest sdk/contract-test-kit/test_contracts.py` for the bank contracts. Check the optional capabilities against the extracted SDK.

- Verify the provider job reference, canonical outcome and nested payload after a voucher callback.
- Test malformed input, unresolved v2 identity and dead-letter routing. Preserve the original source ID on replay.
- Check the per-entry ledger stream independently from the final earning summary. Reconcile cap recovery with incremental refund entries.

---

## 4. Layer 3 — Integration (Testcontainers: real PG + Kafka)

Per service, against its real RDS schema (apply the service's migration from [`data-catalogue.md` §10](data-catalogue.md#10-flyway-migrations)) and a real Kafka broker.

| Scenario | Service | Asserts |
|---|---|---|
| **Idempotent earn** | Core and Earning | Retry returns the original receipt. Conflicting reuse fails. A missing program delivery resumes once with its saved grants. |
| **Ledger immutability** | core | `UPDATE`/`DELETE` on `point_ledger` raises (`trg_ledger_append_only`) |
| **Approval-gated adjustment** | core | `Adjusted` entry only written via `confirm` on an `APPLIED` `approval_request`; entry carries `approval_request_id` + `bep_approval_ref` (4-eyes is BEP's) |
| **Two-phase redemption** | Core and Redemption | Ordinary expired holds release. Protected orders remain held across timeouts and settle once after bank lookup. |
| **Inventory atomicity** | redemption | Concurrent reserves on 1-stock reward → exactly one wins, no oversell |
| **Outbox relay** | Four stateful services | Commit business state and outbox together. Resume safely after a lost broker acknowledgement. |
| **Expiry job** | core | Past-expiry cohorts write `Expired` entries; advisory lock prevents double-fire |
| **ShedLock** | all w/ jobs | Multi-pod: exactly one pod runs a `@Scheduled` tick |
| **Balance projection** | core | Projection equals `Σ(deltas)` after a mixed sequence (earn/redeem/expire/reverse/adjust) — **property test** |
| **Negative balance** | core | Clawback drives `redeemable_balance < 0`; redemption then blocked |
| **Multi-program delivery** | Earning | Freeze eligible targets at event time. Preserve per-program caps and retry only the missing work. |

---

## 5. Schema evolution review

The SDK compares versioned integration contracts against its fixtures. The workflows in this repository do not run a general OpenAPI or AsyncAPI compatibility diff. Before changing a contract, compare it with the previous published version, replay saved examples and coordinate breaking changes with consumers. Verify both v1 and v2 ingress during migration.

---

## 6. Layer 4 — End-to-end

Run in an ephemeral environment (all 7 services + PG + Kafka, partner + Payment Hub stubbed). One scenario per [§4.6](../enterprise-architect.md#46-critical-sequence-flows) flow:

| E2E | Flow | Oracle |
|---|---|---|
| **E2E-1** | Earn happy path (§4.6.1) | `loyalty.ingress.card_spend.v1` in → `Earned` ledger entries + `loyalty.earning.points_earned.v1` out; balance increases |
| **E2E-2** | Cashback (§4.6.2) | HTTP 200 terminal or 202 pending. Check the same order after a lost reply, verify a single credit and reconcile the hold. |
| **E2E-3** | Third-party voucher (§4.6.3) | `202 FULFILLING`, signed callback, idempotent resume and review for late delivery after release. |
| **E2E-4** | Refund clawback (§4.6.4) | `loyalty.ingress.reversal.v1` → compensating `Reversed` entries; balance may go negative; redeem blocked |
| **E2E-5** | Sweepstakes (§4.6.5) | redeem entry → `drawing_entry`; scheduled draw → `winner_record` + `drawing_completed`; **re-verify winner from `seed_hex`** |
| **E2E-6** | Maker-checker (§4.6.6) | maker `POST /approval-requests` → PENDING; checker approve → `Adjusted` entry with both ids; checker==maker rejected |

---

## 7. Layer 5 — Load & performance (against the NFRs)

Recommended tool: **k6** or **Gatling**. Targets from §4.6 / §7.2:

| Test | Target SLA | Notes |
|---|---|---|
| **Earn throughput** | ~100 events/sec steady; ~150 rule-evals/sec at avg N=1.5 programs | Sustained + 5× spike |
| **Earn latency** | `CardSpendPosted` → `PointsEarned` **p95 < 10s, p99 < 30s** (§4.6.1) | Measured end-to-end through the Bridge |
| **Redeem sync latency** | reserve()+commit() **p95 < 1.5s** (§4.6.2) | Cashback adapter |
| **Consumer lag** | earn-consumer lag **< 60s** under load (§7.2) | Alert threshold = test threshold |
| **Fulfillment error budget** | adapter error rate **< 1% / 5 min** (§7.2) | Inject partner latency/failure |
| **Soak** | 99.95% availability profile (P9) | Multi-hour; watch projection drift |

---

## 8. Cross-cutting test types

- **Security / abuse tests (from [`threat-model.md`](threat-model.md)):** replayed earn event is a no-op (T-02); forged event to a topic the producer lacks ACL for is rejected (T-03/R6 cross-tenant isolation test in non-prod); step-up bypass blocked (T-10); a forged/replayed BEP `confirm` is rejected — mTLS + BEP assertion, idempotent (T-22); poison message → DLQ, consumer survives (T-20); duplicate sweepstakes entry capped (T-13).
- **Graceful degradation (P9):** with the Loyalty BFF down, the Mobile App shows cached balance + "last updated", suppresses Redeem CTA, and **never blocks a critical-path flow** — an integration test from the Mobile-team side, contract-enforced (R4).
- **Chaos:** kill a pod mid-`@Scheduled` run (graceful-shutdown ≥ longest job); broker partition; RDS failover.
- **DR drill:** quarterly restore-and-verify in `ap-southeast-2`; assert RPO ≤ 15 min, RTO ≤ 60 min (§7.3).

---

## 9. Per-service coverage matrix

| Service | Unit | Contract | Integration | E2E |
|---|---|---|---|---|
| **loyalty-core** | tier, FIFO, expiry, projection | core REST (reserve/commit/release, earn), confirm | ledger invariants, immutability, approval-gated adjustment, outbox, expiry | E2E-1/2/4/6 |
| **loyalty-earning** | DSL, rule deltas, caps | `points_earned`/`points_clawed_back` async; admin rule REST | idempotency, multi-program broadcast | E2E-1/4 |
| **loyalty-redemption** | saga FSM, eligibility | `redemption.*` async; mobile/admin REST | two-phase, inventory, resume | E2E-2/3/5 |
| **loyalty-campaign** | seeded-RNG, entry rules | `campaign.*` async; campaign REST | drawing scheduler, winner persistence | E2E-5 |
| **loyalty-integration-bridge** | translators (pure) | inbound external + canonical async; webhook | DLQ on bad schema, velocity rebuild | E2E-1/3/4 |
| **loyalty-mobile-bff** | aggregation logic | mobile OpenAPI provider + consumer-driven | auth/step-up/idempotency | E2E-2/3/5 |
| **loyalty-admin-bff** | role mapping | admin OpenAPI provider + consumer-driven | role/Program-scope authZ | E2E-6 |

---

## 10. CI/CD gates

The GitHub Actions workflows use branch and path filters. Use the checked-in definitions for the exact triggers.

| Workflow | Checks |
|---|---|
| [ci.yml](https://github.com/batnam/rochallor-loyalty/blob/main/.github/workflows/ci.yml) | Seven Gradle suites, deployment tests, contract fixtures and both extracted SDKs |
| [e2e.yml](https://github.com/batnam/rochallor-loyalty/blob/main/.github/workflows/e2e.yml) | Default E2E, repeated reconciliation, signals, restore, profiles with SDK, multiple programs, controls and release packaging with pinned images |
| [docs.yml](https://github.com/batnam/rochallor-loyalty/blob/main/.github/workflows/docs.yml) | Publish the MkDocs site on qualifying changes to main |

Browser checks in the controls suite require `E2E_POLICY_BROWSER=1`. The Bank B `--ops-smoke` and `--extensions` runs are separate. The latter requires Chrome and the pinned GHCR Engine image. Schedule sustained load, bank ACL isolation, standby failover and production recovery rehearsals separately.

---

## 11. Test data & environments

Use synthetic identities, profiles and payment references. The default stack seeds program 1, `RDB_REWARDS`. The [bank lab](../deployments/README.md) adds profile-specific fixtures, isolated databases and simulated bank providers. Reuse the same seven service image IDs across runs and keep the reports separate.

---

## 12. Open items

- **OI-1:** Choose one contract harness — **Microcks** (spec-driven, covers both OpenAPI+AsyncAPI) vs **Pact + Spring Cloud Contract** (consumer-driven, JVM-native). Recommend Microcks for breadth; revisit if consumer-driven workflow is preferred by the Mobile/BEP teams.
- **OI-2** — Add repository-wide compatibility checks for published API and event changes. Keep the SDK boundary tests in place.
- **OI-3:** Coverage *thresholds* (line/branch %) per service to be set with the build pipeline; this plan sets the *shape*, not numeric gates.

## Extension lab

Run the [isolated A/B/C matrix](extension-lab.md) after changing rule approval, policy execution or SDK contracts. Chrome and the released Engine image are required. The suite injects response loss, cancellation, outages and split restarts. It ends with a quarantined event. Keep the default release gate separate.
