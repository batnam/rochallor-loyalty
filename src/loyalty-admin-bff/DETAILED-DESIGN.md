# loyalty-admin-bff — Detailed Design & User Guide

A self-contained companion to [C4 L2 BFFs](../../docs/c4/level-2-containers.md) and the BEP edge
contract ([`loyalty-admin-bff.yaml`](../../docs/openapi/loyalty-admin-bff.yaml)).

---

> **[Policy controls](../../docs/dsl/business-policies.md).** The BFF serves Policy Studio at `/policy-studio/index.html`. It scopes simulations, decisions, limits, pending work and fact upgrades to a program. A fact upgrade changes drafts. A separate activation request governs release.

## 0. What this service is

The **Bank Employee Portal (BEP) edge API**. Behind AWS API Gateway (route `/api/loyalty/admin/*`) it is
an **aggregation-only** service — it owns **no datastore** and produces/consumes **no Kafka**. Each
request is a role-gated fan-out to one of five backend services:

| Upstream | Surface |
|---|---|
| `loyalty-core` | member lookup/detail, ledger audit view, the **approval-request store** |
| `loyalty-earning` | earn-source registry, Earning Rule authoring + dry-run + activation |
| `loyalty-redemption` | Reward Type catalogue, per-Program Reward authoring |
| `loyalty-campaign` | campaign + drawing CRUD, lifecycle transitions, winner records |
| `loyalty-core` | velocity-anomaly fraud alerts (Fraud-Ops) |

Its job is **identity + role gating + aggregation + translation**, plus forwarding the operator identity
as `X-Actor` so each owning service's hash-chained audit records *who* acted.

---

## 1. Bounded context & neighbours

- **Inbound.** Employee requests use the Admin BFF. The protected profile resolves a
  Bearer credential through bank IAM. The local compatibility profile accepts injected
  actor and role query parameters. Never expose the latter on an untrusted network.
- **Outbound:** the five services above — REST only, each behind an Anti-Corruption `RestClient` pinned
  to HTTP/1.1. mTLS is provided by cluster infra.
- **Owns:** nothing durable. No tables, no topics.

---

## 2. Identity & role gating

In the protected profile, `BankAccess` calls `POST /context` for the employee. Reject
missing or unverified credentials with 401 and query attempts to override identity with
403. The verified actor, roles and allowed programs are request attributes. Resolve the
program from the route or owning service for a rule, reward, campaign, drawing or approval.
A dry-run must match both rule owner and route. Filter the approval queue by payload
program. Fraud queries require one program. A role does not bypass program authorization.

The local compatibility resolver accepts `userId` and `roles` fixtures. The authoring
examples in this document that use query parameters are specific to this mode.

<p align="center">
  <img src="images/admin-bff-dd-seq-rolegate.svg" alt="Role gating and member/ledger read sequence">
</p>

```plantuml
@startuml admin-bff-dd-seq-rolegate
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
title Employee authorization in the protected profile
actor Employee
participant "Admin BFF" as Admin
participant "Bank IAM" as IAM
participant "Resource owner" as Owner
Employee -> Admin : Bearer credential and resource ID
Admin -> IAM : Verify employee context
IAM --> Admin : Actor, roles, allowed programs
Admin -> Admin : Reject userId and roles overrides
opt Resource route without a program path
  Admin -> Owner : Resolve program from target
end
alt Role and program allowed
  Admin -> Owner : Forward authorized operation and actor
  Owner --> Admin : Scoped response
  Admin --> Employee : Result
else Invalid identity or scope
  Admin --> Employee : 401 or 403
end
@enduml
```

---

## 3. Approvals — Loyalty raises, BEP decides, the owning service applies

The bank routes work to a checker. Core locks the target revision, verifies proof
in the IAM profile and rejects a maker acting as checker. An activation request returns
202. An adjustment posts locally. Activation crosses a transaction boundary and may
stay in `APPLYING` after an interrupted call. Submit the same proof as the same checker
to recover from the owner's receipt. An incompatible target goes to `REVIEW`. A
read-only employee sees the public request reference. Do not use it as a credential.

<p align="center">
  <img src="images/admin-bff-dd-seq-approval.svg" alt="Approval lifecycle and upstream activation-gate translation sequence">
</p>

```plantuml
@startuml admin-bff-dd-seq-approval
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
title Independent approval and recovery
actor Maker
participant Admin
participant Core
participant "Bank IAM" as IAM
actor Checker
participant "Draft owner" as Owner
Maker -> Admin : Request draft activation
Admin -> Core : Authenticated actor and target
Core -> Owner : Read draft, program and revision
Core -> Core : Store PENDING request
Core --> Admin : Request ID
Admin --> Maker : 202 pending
Checker -> Admin : Decision and bank proof
Admin -> Core : Verify program and checker role
Core -> Core : Reject self-approval or changed revision
Core -> IAM : Validate bound proof when configured
alt Approved activation
  Core -> Core : Commit APPLYING with proof fingerprint
  Core -> Owner : Check activation receipt
  opt No receipt and revision still current
    Core -> Owner : Activate with request ID and expected version
  end
  Core -> Core : Record APPLIED or REVIEW after conflict
else Rejected
  Core -> Core : Record REJECTED and audit
end
Core --> Admin : State and public reference
@enduml
```

---

## 4. Authoring & fraud — fan-out with `X-Actor` audit

The authoring surfaces (Earning Rules, Rewards, Campaigns) follow one shape: gate on
`loyalty-campaign-manager`, forward the body to the owning service with the operator id as `X-Actor`
(for the owning service's hash-chained audit), and return its response. **Activation** (→ ACTIVE) is
approval-gated upstream (§3); **drafting**, **dry-run**, **archive**, and **campaign transitions** apply
directly. Fraud alerts are read from Core,
gated on `loyalty-fraud-ops`.

<p align="center">
  <img src="images/admin-bff-dd-seq-authoring.svg" alt="Authoring fan-out, dry-run and fraud read sequence">
</p>

```plantuml
@startuml admin-bff-dd-seq-authoring
title loyalty-admin-bff — Authoring, dry-run & fraud read

actor       mgr    as "BEP (campaign-manager)"
actor       fops   as "BEP (fraud-ops)"
participant rctl   as "EarningRuleController"
participant fctl   as "FraudController"
participant ecl    as "EarningClient"
participant fcl    as "FraudClient"
participant earn   as "loyalty-earning"
participant core as "loyalty-core"

== Author a rule (DRAFT) ==
mgr -> rctl : POST /programs/{id}/rules?userId&roles {earnSourceId, dslJson}\n(identity injected as query params by the gateway Auth Service)
activate rctl
rctl -> rctl : requireAnyRole(campaign-manager)
rctl -> ecl : createRule(actor=userId, programId, req)
ecl -> earn : POST /programs/{id}/rules  (X-Actor=userId)
earn -> earn : validate DSL; INSERT rule (DRAFT); audit
earn --> ecl : 201 EarningRule {status=DRAFT}
ecl --> rctl : EarningRule
rctl --> mgr : 201 Created {status=DRAFT}
deactivate rctl

== Dry-run (no side effects) ==
mgr -> rctl : POST /programs/{id}/rules/{ruleId}/dry-run {eventReplayWindow}
rctl -> ecl : dryRun(programId, ruleId, req)
ecl -> earn : POST /programs/{id}/rules/{ruleId}/dry-run
earn --> ecl : {matchedEvents, totalQualifying, totalRedeemable}
ecl --> rctl : DryRunResult
rctl --> mgr : 200 OK DryRunResult
note right of earn : same interpreter as production;\n safe — the DSL has no side effects

== Fraud alerts (Fraud-Ops) ==
fops -> fctl : GET /fraud/alerts?programId&userId&roles\n(identity injected as query params by the gateway Auth Service)
activate fctl
fctl -> fctl : requireAnyRole(fraud-ops)
fctl -> fcl : listAlerts(programId, cursor, limit)
fcl -> core : GET /fraud/alerts?programId&cursor&limit
core --> fcl : {items:[FraudAlert], nextCursor}
fcl --> fctl : FraudAlertPage
fctl --> fops : 200 OK FraudAlertPage
deactivate fctl
@enduml
```

---

## 5. Error translation

Every outbound `RestClient` registers
[`UpstreamErrorHandler`](src/main/java/io/github/batnam/loyalty/adminbff/client/UpstreamErrorHandler.java) via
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

Requires a **JDK 25** toolchain. The IT stubs all five upstreams with one WireMock server, so the suite
runs with no sibling service and **no Docker**.
