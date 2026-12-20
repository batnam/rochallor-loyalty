# loyalty-admin-bff — Detailed Design & User Guide

A self-contained companion to [C4 L2 BFFs](../../docs/c4/level-2-containers.md) and the BEP edge
contract ([`loyalty-admin-bff.yaml`](../../docs/openapi/loyalty-admin-bff.yaml)).

---

> **[Policy controls](../../docs/dsl/business-policies.md).** The BFF serves Policy Studio at `/policy-studio/index.html`. It scopes simulations, decisions, limits, pending work and fact upgrades to a program. A fact upgrade changes drafts. A separate activation request governs release.

## 0. What this service is

The **Bank Employee Portal (BEP) edge API**. Behind AWS API Gateway (route `/api/loyalty/admin/*`) it is
an **aggregation-only** service — it owns **no datastore** and produces/consumes **no Kafka**. Each
request is a role-gated fan-out to one or more of four backend services:

| Upstream | Surface |
|---|---|
| `loyalty-core` | member and ledger reads, fraud alerts, approvals, expiry and rule workflows |
| `loyalty-earning` | rule authoring, simulations, decision evidence, fact upgrades and bank modules |
| `loyalty-redemption` | Reward Type catalogue, per-Program Reward authoring |
| `loyalty-campaign` | campaign + drawing CRUD, lifecycle transitions, winner records |

Its job is **identity + role gating + aggregation + translation**, plus forwarding the operator identity
as `X-Actor-Id` to Core and Earning and `X-Actor` to Redemption and Campaign for audit.

---

## 1. Bounded context & neighbours

- **Inbound.** Employee requests use the Admin BFF. The protected profile resolves a
  Bearer credential through bank IAM. The local compatibility profile accepts injected
  actor and role query parameters. Never expose the latter on an untrusted network.
- **Outbound:** the four services above — REST only, each behind an Anti-Corruption `RestClient` pinned
  to HTTP/1.1. The target deployment must supply authenticated service transport.
- **Owns:** nothing durable. No tables, no topics.

---

## 2. Identity & role gating

In the protected profile, `BankAccess` calls `POST /context` for the employee. Reject
missing or unverified credentials with 401 and query attempts to override identity with
403. The verified actor, roles and allowed programs are request attributes. Resolve the
program from the route or owning service for a rule, reward, campaign, drawing or approval.
A dry-run must match both rule owner and route. Filter the approval queue by payload
program. Fraud queries require one program. A role does not bypass program authorization.

The three Studio assets load without an employee context. API calls still require
authorization. With IAM, unscoped searches, external customer lookup, global member
detail and `GET /reward-types` return 403. Use program-scoped ledger and catalogue reads.

The local compatibility resolver accepts `userId` and `roles` fixtures. The authoring
examples in this document that use query parameters are specific to this mode.

```mermaid
sequenceDiagram
    actor Employee as Employee
    participant Admin as Admin BFF
    participant IAM as Bank IAM
    participant Owner as Resource owner
    Employee->>Admin: Bearer credential and resource ID
    Admin->>IAM: Verify employee context
    IAM-->>Admin: Actor, roles, allowed programs
    Admin->>Admin: Reject userId and roles overrides
    opt Resource route without a program path
        Admin->>Owner: Resolve program from target
    end
    alt Role and program allowed
        Admin->>Owner: Forward authorized operation and actor
        Owner-->>Admin: Scoped response
        Admin-->>Employee: Result
    else Invalid identity or scope
        Admin-->>Employee: 401 or 403
    end
```

---

## 3. Approvals — Loyalty raises, BEP decides, the owning service applies

The bank routes work to a checker. Core locks the target revision, verifies proof
in the IAM profile and rejects a maker acting as checker. An activation request returns
202. An adjustment posts locally. Activation crosses a transaction boundary and may
stay in `APPLYING` after an interrupted call. Submit the same proof as the same checker
to recover from the owner's receipt. An incompatible target goes to `REVIEW`. A
read-only employee sees the public request reference. Do not use it as a credential.

```mermaid
sequenceDiagram
    actor Maker as Maker
    participant Admin as Admin
    participant Core as Core
    participant IAM as Bank IAM
    actor Checker as Checker
    participant Owner as Draft owner
    Maker->>Admin: Request draft activation
    Admin->>Core: Authenticated actor and target
    Core->>Owner: Read draft, program and revision
    Core->>Core: Store PENDING request
    Core-->>Admin: Request ID
    Admin-->>Maker: 202 pending
    Checker->>Admin: Decision and bank proof
    Admin->>Core: Verify program and checker role
    Core->>Core: Reject self-approval or changed revision
    Core->>IAM: Validate bound proof when configured
    alt Approved activation
        Core->>Core: Commit APPLYING with proof fingerprint
        Core->>Owner: Check activation receipt
        opt No receipt and revision still current
            Core->>Owner: Activate with request ID and expected version
        end
        Core->>Core: Record APPLIED or REVIEW after conflict
    else Rejected
        Core->>Core: Record REJECTED and audit
    end
    Core-->>Admin: State and public reference
```

---

### Rule submissions from Policy Studio

Policy Studio tracks the current request for each simulation, module comparison,
dependency lookup and fact upgrade preview in memory. Editing the relevant inputs
or switching Program or token invalidates pending previews. A late result or error
cannot replace the current preview or enable submission of a superseded upgrade.

The browser saves a UUID in tab session storage for the program, rule and version until
the activation response arrives. `EarningRuleController` forwards `Idempotency-Key`
and translates `expectedVersion` to Core's `X-Expected-Version`. A replay can return an
already resolved request with HTTP 202. Display the returned status. Never infer a fresh
pending request from HTTP status alone.

`PolicyController` uses Earning for previews and decisions. Only the plan maker can submit
a fact upgrade. `ExpiryConversionController` sends cohort changes to Core. The two
[extension controllers](../../docs/supporting-artifacts/extension-lab.md) require verified
program scope. `ModuleController` uses `bank.modules.key` for Earning and `WorkflowController`
uses `bank.workflow.key` for Core. The module catalogue returns an empty list without
the service key or IAM scope.

## 4. Authoring & fraud — operator audit

Authoring requires `loyalty-campaign-manager` within the selected program. Core handles
activation proposals. Earning handles simulations and draft changes. Campaign checks
transitions locally. Fraud Ops reads Core's projection of Bridge alerts.

```mermaid
sequenceDiagram
    actor mgr as BEP (campaign-manager)
    actor fops as BEP (fraud-ops)
    participant rctl as EarningRuleController
    participant fctl as FraudController
    participant ecl as EarningClient
    participant fcl as FraudClient
    participant earn as loyalty-earning
    participant core as loyalty-core
    Note over mgr,core: Author a rule (DRAFT)
    mgr->>rctl: POST /programs/{id}/rules?userId&roles<br/>{earnSourceId, dslJson}<br/>(local fixture identity)
    rctl->>rctl: requireAnyRole(campaign-manager)
    rctl->>ecl: createRule(actor=userId, programId, req)
    ecl->>earn: POST /programs/{id}/rules (X-Actor-Id=userId)
    earn->>earn: validate DSL, INSERT rule (DRAFT), audit
    earn-->>ecl: 201 EarningRule {status=DRAFT}
    ecl-->>rctl: EarningRule
    rctl-->>mgr: 201 Created {status=DRAFT}
    Note over mgr,mgr: Dry-run (no side effects)
    mgr->>rctl: POST /programs/{id}/rules/{ruleId}/dry-run<br/>{eventReplayWindow}
    rctl->>ecl: dryRun(programId, ruleId, req)
    ecl->>earn: POST /programs/{id}/rules/{ruleId}/dry-run
    earn-->>ecl: {matchedEvents, totalQualifying, totalRedeemable}
    ecl-->>rctl: DryRunResult
    rctl-->>mgr: 200 OK DryRunResult
    Note right of earn: same interpreter as production,<br/>safe — the DSL has no side effects
    Note over mgr,mgr: Fraud alerts (Fraud-Ops)
    fops->>fctl: GET /fraud/alerts?programId&userId&roles<br/>(local fixture identity)
    fctl->>fctl: requireAnyRole(fraud-ops)
    fctl->>fcl: listAlerts(programId, cursor, limit)
    fcl->>core: GET /fraud/alerts?programId&cursor&limit
    core-->>fcl: {items:[FraudAlert], nextCursor}
    fcl-->>fctl: FraudAlertPage
    fctl-->>fops: 200 OK FraudAlertPage
```

---

## 5. Error translation

Every outbound `RestClient` registers
[`UpstreamErrorHandler`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-admin-bff/src/main/java/io/github/batnam/loyalty/adminbff/client/UpstreamErrorHandler.java) via
`defaultStatusHandler(HttpStatusCode::isError, …)`. An upstream `4xx/5xx` is lifted to a `BffException`
carrying the **same status** + RFC-7807 `code` (e.g. `MISSING_APPROVAL`, `DSL_INVALID`, `CAP_EXCEEDED`),
so the BEP sees the real cause instead of a `500`. A missing `userId` request parameter (`401`) and a
failed `requireAnyRole(...)` (`403`) are raised directly. `ProblemAdvice` renders the final Problem.

---

## 6. Implementation notes

- **Jackson 2/3 split:** open-JSON DTO fields (`payload`, `dslJson`, `fulfillmentParams`,
  `parameterSchema`, `eligibility`, `targetSegment`, `prize`) are typed `Object` (Map/List trees), not
  Jackson tree nodes — Spring Boot 4's web layer is Jackson 3 while the platform pins Jackson 2. (See
  [[spring-boot4-jackson2-3-split]].)
- **RestClients pinned to HTTP/1.1** — avoids flaky HTTP/2 negotiation against the WireMock stubs.
- **No datastore, no Kafka** — the build omits JPA / Flyway / Kafka / ShedLock / Postgres; the only test
  dependency beyond `spring-boot-starter-test` is WireMock.

---

## 7. Upstream dependency notes

Two design seams the BFF defines and stubs in the IT:

- **Approval store + apply-on-confirm lives in `loyalty-core`** (§3) so the BFF stays aggregation-only.
- Core consumes the Bridge's `loyalty.fraud.alert.v1` stream and serves the member-scoped alert list.

---

## 8. Run & operate

```bash
./gradlew test     # WireMock integration tests plus identity and role checks
./gradlew bootRun  # needs core / earning / redemption / campaign base-URLs (see application.yml)
```

Requires a **JDK 25** toolchain. The IT stubs all four service upstreams with one WireMock server, so the suite
runs with no sibling service and **no Docker**.
