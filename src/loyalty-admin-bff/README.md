# loyalty-admin-bff

The **Bank Employee Portal (BEP) edge API** — turns BEP operator actions into role-gated reads/writes
across the loyalty backend ([C4 L2 BFFs](../../docs/c4/level-2-containers.md);
[`loyalty-admin-bff.yaml`](../../docs/openapi/loyalty-admin-bff.yaml)).

Compose exposes the API directly on port 8091. A bank gateway can mount it under
`/api/loyalty/admin`. The BFF owns no database or Kafka topics. It calls these services over REST.

| Upstream | What the BFF uses it for |
|---|---|
| `loyalty-core` | identity, ledger audit, approvals, expiry conversions, workflow routes and velocity alerts |
| `loyalty-earning` | source registry, policies, simulations, decision evidence, fact upgrades and module grants |
| `loyalty-redemption` | Reward Type catalogue, per-Program Reward authoring |
| `loyalty-campaign` | campaign + drawing CRUD, lifecycle transitions, winner records |

> **New here?** Read [`DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-admin-bff/DETAILED-DESIGN.md) — a self-contained design + user guide
> (identity + role gating, the approval lifecycle, authoring fan-out with `X-Actor` audit, fraud reads,
> error translation) with sequence diagrams.

## Policy Studio

Open `/policy-studio/index.html` for [policy authoring](../../docs/dsl/business-policies.md),
sample and historical simulation, dependency lookup and submission. The same Admin BFF
checks roles and program scope for standalone and embedded access. Release requires
an independent checker and BEP evidence. See `e2e/policy_studio.cjs` for the browser check.

For a rule proposal send `PATCH /rules/{ruleId}` with `status=ACTIVE`,
`expectedVersion` and a stable `Idempotency-Key`. Studio keeps the key in the tab until
the response arrives. Check the returned status even on HTTP 202. A replay may return
a completed case. See the [operator workflow](../../docs/USER-GUIDE.md#3-the-approval-workflow-how-economic-changes-get-applied).

The [extension lab](../../docs/supporting-artifacts/extension-lab.md) requires an IAM
program grant and separate service credentials. Module review and access go to Earning.
Workflow configuration and inspection go to Core. Neither provider receives the employee bearer.

## Invariants it upholds

- **Identity.** The default local stack accepts `userId` and comma-separated `roles`
  fixtures. When bank IAM is configured, send a Bearer credential. `BankAccess` calls
  the provider for actor, roles and allowed programs and rejects identity query overrides.
- **Scope.** Check role and program before calling the owner. Resolve the program for
  resource-only routes, including approval requests, rules, rewards and drawing winners.
  A privileged role does not grant access to another program. Use an explicit program
  filter for fraud alerts. Approval lists are filtered to the caller's programs.
  Unscoped member lookup, member detail and the global reward type list return 403 with IAM.
- **Approvals.** A CS maker can request an adjustment. When a campaign manager requests
  activation of a draft rule or reward, the BFF returns HTTP 202 with a pending request.
  A different user with the checker role submits the BEP decision and approval reference.
  Core records the actors and applies approved adjustments or calls the owning service.
- **Thin aggregation, Anti-Corruption clients.** Each controller method delegates to a per-upstream
  `RestClient`; the operator user id is forwarded as `X-Actor-Id` for Core and Earning or `X-Actor` for other services so the owning service's hash-chained audit
  records who acted. Pinned to HTTP/1.1.
- **Upstream errors are translated, not leaked.** `UpstreamErrorHandler` maps an upstream 4xx/5xx into the
  same status + RFC-7807 `code` (e.g. `MISSING_APPROVAL`, `DSL_INVALID`, `CAP_EXCEEDED`) at the edge.

## Slice status

| Slice | Status |
|---|---|
| Bank IAM employee context, role and program checks, local identity fixtures | Implemented |
| Members (local lookup and detail, program-scoped ledger audit) → Core | Implemented |
| Approvals (adjustments, rule and reward activation, shared facts, cohort expiry) → core | Implemented |
| Earning Rules (earn sources, rule CRUD, dry-run, activate/archive) → earning | Implemented |
| Rewards (reward types, reward authoring + status) → redemption | Implemented |
| Campaigns (campaign/drawing CRUD, transitions, winners) → campaign | Implemented |
| Fraud alerts (Fraud-Ops) → core | Implemented |
| Upstream-error translation → RFC-7807 Problem at the edge | Implemented |

When Core returns `APPLYING`, retry the original checker's decision using the same proof
and request ID. Only the public `approval-<id>` reference is exposed. Investigate `REVIEW`
before asking for another approval. The synthetic IAM service illustrates the bank interface.
A deployment needs its own protected service links and trusted identity provider.

The Bridge detects spikes and publishes `loyalty.fraud.alert.v1`. Core stores a row for each
matching membership and deduplicates by event and member. Fraud Ops can filter by program.

## Build & run

Stack: **Java 25** · **Spring Boot 4.x** · **Spring MVC (RestClient)** · **Gradle (Kotlin DSL)** —
synced with the backend services. No JPA / Flyway / Kafka (aggregation only).

```bash
./gradlew test     # WireMock-backed integration tests (all four upstreams stubbed) — no Docker needed
./gradlew bootRun  # needs core / earning / redemption / campaign base-URLs (see application.yml)
```

> Requires a **JDK 25** toolchain. The IT stubs all four upstreams with a single WireMock server, so no
> sibling service is needed to run it.
