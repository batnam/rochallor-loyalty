# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-admin-bff`

| Field | Value |
|---|---|
| Version | 0.1 — Initial Draft |
| Status | DRAFT |
| Last updated | 2026-12-19 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.3 |
| Preceding view | [`level-2-containers.md`](level-2-containers.md) |
| Sibling views | [`level-3-loyalty-mobile-bff.md`](level-3-loyalty-mobile-bff.md), [`level-3-loyalty-integration-bridge.md`](level-3-loyalty-integration-bridge.md) |
| Service guide | [`src/loyalty-admin-bff/DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-admin-bff/DETAILED-DESIGN.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **[Policy controls](../dsl/business-policies.md).** Policy Studio uses the same program-scoped APIs from a standalone page or a BEP frame. Core verifies approval evidence. Earning checks the submitted revision and impact limits before release.

> **Implemented lab behavior.** With bank IAM configured, verify an employee bearer, derive roles and program grants and refuse `userId` or `roles` overrides. Resolve the target program before mutation. Unscoped reads can be denied, and approval queues are filtered. The unprotected fixture accepts injected identity for local testing. Bank IAM and the workflow proof service in the lab are simulators. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 3 — Component** view for the `loyalty-admin-bff` service. Its single job is to answer:

> **What components live inside `loyalty-admin-bff`, how are employee identity and Loyalty roles derived and enforced, and how does the BFF aggregate five backend services into the Bank Employee Portal (BEP) contract?**

It zooms inside the single `loyalty-admin-bff` rectangle drawn at [L2 §3.1](level-2-containers.md#31-static-topology). The service is an **aggregation-only** edge: it owns **no datastore** and produces/consumes **no Kafka**. Beyond the BFF concerns shared with the mobile edge, it adds two things: **per-operation role gating** and **`X-Actor` propagation** so each owning service's hash-chained audit records who acted.

> **Note on the L3 set.** Earlier drafts deliberately omitted an L3 for the BFFs. Now that the admin BFF is implemented with a role-gating identity seam, per-tag controllers, six per-upstream ACL clients, and an upstream-error translator, an L3 component view earns its place.

**In scope:**

- The application-level components inside `loyalty-admin-bff`.
- The gateway-injected `userId` + `roles` query-param identity seam and `requireAnyRole(...)` gating.
- The six Anti-Corruption clients and the five upstreams they front.
- The approval lifecycle (raise → BEP decides → apply-on-confirm in core) and the upstream activation gate.

**Out of scope (deliberately):**

- The internals of the five upstream services — those are their own L3 views.
- The bank’s employee role administration, limits and approval routing.
- Bank issuance of employee credentials and gateway TLS termination.

---

## 2. Reading the Diagrams

`loyalty-admin-bff` has exactly one execution mode: **request-driven**. We use **three sub-views**:

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All components + six upstream clients + external neighbours | *What lives inside `loyalty-admin-bff` and how is the fan-out wired?* |
| **§3.2 Role-Gated Request** | Gateway → identity + role gate → controller → upstream (with `X-Actor`) | *How is a BEP action authorised and attributed?* |
| **§3.3 Approval Lifecycle** | Request, decision, application and review | *How does Core recover after a lost activation response?* |

**Common legend** is identical to [`level-3-loyalty-redemption.md` §2](level-3-loyalty-redemption.md#2-reading-the-diagrams). Conventions specific to this service:

- A **green box** marks an **Anti-Corruption client** — the BFF's only point of contact with one upstream service.
- There is **no data tier**. The approval-request store lives in `loyalty-core`; the BFF forwards.

---

## 3. The Diagrams

### 3.1 Static Topology

<p align="center">
  <img src="../images/level-3-loyalty-admin-bff.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-admin-bff
title C4 Level 3 — loyalty-admin-bff — Static Topology

skinparam shadowing false
skinparam defaultTextAlignment center
skinparam nodesep 24
skinparam ranksep 45

skinparam rectangle {
    roundCorner<<svc>>           20
    BorderStyle<<svc>>           dashed
    BackgroundColor<<svc>>       #f0f7ff
    BorderColor<<svc>>           #0b4884

    BackgroundColor<<component>> #0b4884
    FontColor<<component>>       #ffffff
    BorderColor<<component>>     #073661

    BackgroundColor<<acl>>       #00897b
    FontColor<<acl>>             #ffffff
    BorderColor<<acl>>           #00695c

    BackgroundColor<<ext>>       #b0bec5
    FontColor<<ext>>             #000000
    BorderColor<<ext>>           #78909c
}

skinparam package {
    BackgroundColor #fafafa
    BorderColor     #9e9e9e
    FontStyle       italic
}

' External neighbours
rectangle "Bank Employee Portal" <<ext>> as bep
rectangle "AWS API Gateway\n+ Authentication Service (Lambda)" <<ext>> as gw
rectangle "BEP Approval Workflow" <<ext>> as wf
rectangle "loyalty-core"         <<ext>> as core
rectangle "loyalty-earning"      <<ext>> as earn
rectangle "loyalty-redemption"   <<ext>> as redm
rectangle "loyalty-campaign"     <<ext>> as camp


rectangle "**loyalty-admin-bff**" <<svc>> {

  package "Edge / Identity" {
    rectangle "Employee Identity Resolver\n(bank context or local fixture)" <<component>> as res
    rectangle "Role Gate\n(requireAnyRole)" <<component>> as gate
    rectangle "Problem Advice\n(RFC-7807)"  <<component>> as prob
  }

  package "API Layer" {
    rectangle "Member Controller"     <<component>> as mctl
    rectangle "Approval Controller"   <<component>> as actl
    rectangle "Earning Rule Controller" <<component>> as ectl
    rectangle "Reward Controller"     <<component>> as wctl
    rectangle "Campaign Controller"   <<component>> as cctl
    rectangle "Fraud Controller"      <<component>> as fctl
  }

  package "Anti-Corruption Clients" {
    rectangle "Member Client"    <<acl>> as mcl
    rectangle "Approval Client"  <<acl>> as acl
    rectangle "Earning Client"   <<acl>> as ecl
    rectangle "Reward Client"    <<acl>> as wcl
    rectangle "Campaign Client"  <<acl>> as ccl
    rectangle "Fraud Client"     <<acl>> as fcl
    rectangle "Upstream Error Handler" <<component>> as err
  }
}

' Inbound
bep --> gw  : HTTPS + employee token
gw  --> res : REST + employee bearer
res --> gate : Employee, roles and programs

' Gate feeds controllers
gate --> mctl
gate --> actl
gate --> ectl
gate --> wctl
gate --> cctl
gate --> fctl

' Controllers -> clients (X-Actor forwarded on writes)
mctl --> mcl
actl --> acl
ectl --> ecl
wctl --> wcl
cctl --> ccl
fctl --> fcl

' Clients -> upstreams
mcl --> core   : members / ledger
acl --> core   : approval-requests (store + confirm)
ecl --> earn   : earn-sources / rules
wcl --> redm   : reward-types / rewards
ccl --> camp   : campaigns / drawings / winners
fcl --> core : fraud alerts by program

' Approval apply-on-confirm
wf  --> actl   : confirm (mTLS + BEP assertion)

' Cross-cutting
mcl ..> err
acl ..> err
ecl ..> err
wcl ..> err
ccl ..> err
fcl ..> err
err ..> prob   : translated status + code
prob --> bep   : RFC-7807 Problem

note bottom of err
  No data tier, no Kafka.
  Approval store lives in loyalty-core.
end note

@enduml
```

### 3.2 Role-Gated Request

Resolve the actor from IAM in a protected deployment. Check the role and resource program before contacting the owning service. An unverified actor cannot select privileges through query parameters.

<p align="center">
  <img src="../images/level-3-loyalty-admin-bff-rolegate.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-admin-bff-rolegate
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

**Why this design:**

- **Role and program checks.** Resolve a target’s program on routes addressed by resource ID. Reject unauthorized programs before a write.
- **Role grants.** A role which permits an action still needs access to the target program.
- **Audit.** Forward the verified actor identity to the owning service.
- **Compatibility.** Query identity is restricted to the fixture without IAM.

### 3.3 Approval Lifecycle

A request to activate a draft rule or reward returns HTTP 202 and a pending request. A separate checker confirms or rejects the request. Core records the decision evidence and coordinates activation with the owning service. A manual adjustment posts locally in Core.

<p align="center">
  <img src="../images/level-3-loyalty-admin-bff-approval.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-admin-bff-approval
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

**Why this design:**

- **Separation of duties.** Core rejects the maker as checker and validates bound bank evidence in protected mode.
- **Apply-on-confirm lives in core, not the BFF** — keeps the BFF stateless and puts the atomic ledger write next to the ledger.
- **The activation gate is enforced upstream** — the owning service rejects an un-approved economic change, so the gate can't be bypassed by calling the BFF directly.

---

## 4. Component Inventory

| # | Component | Concern | Writes | Reads | Triggered by |
|---|---|---|---|---|---|
| 1 | **Employee Identity Resolver** | Identity | — | — | IAM context, or local identity parameters in the compatibility fixture |
| 2 | **Role Gate** | AuthZ | — | — | Each controller method (`requireAnyRole`) |
| 3 | **Member Controller** | API (Members) | — | — | HTTPS via API Gateway |
| 4 | **Approval Controller** | API (Approvals) | — | — | HTTPS via API Gateway; confirm via BEP Approval Workflow |
| 5 | **Earning Rule Controller** | API (Earning Rules) | — | — | HTTPS via API Gateway |
| 6 | **Reward Controller** | API (Rewards) | — | — | HTTPS via API Gateway |
| 7 | **Campaign Controller** | API (Campaigns) | — | — | HTTPS via API Gateway |
| 8 | **Fraud Controller** | API (Fraud) | — | — | HTTPS via API Gateway |
| 9 | **Member Client** | ACL (→ `loyalty-core`) | — | — | Member Controller |
| 10 | **Approval Client** | ACL (→ `loyalty-core`) | — | — | Approval Controller |
| 11 | **Earning Client** | ACL (→ `loyalty-earning`) | — | — | Earning Rule Controller |
| 12 | **Reward Client** | ACL (→ `loyalty-redemption`) | — | — | Reward Controller |
| 13 | **Campaign Client** | ACL (→ `loyalty-campaign`) | — | — | Campaign Controller |
| 14 | **Fraud Client** | ACL (→ `loyalty-core`) | — | — | Fraud Controller |
| 15 | **Upstream Error Handler** | Cross-cutting | — | — | Any `RestClient` 4xx/5xx |
| 16 | **Problem Advice** | Cross-cutting | — | — | Any `BffException` |

All components are **stateless**; none owns a table or a topic.

---

## 5. No Data Tier

`loyalty-admin-bff` owns **no database and no Kafka topic**:

- **The approval-request store lives in `loyalty-core`** — the BFF forwards raise/list/confirm. This keeps the BFF stateless and puts the apply-on-confirm ledger write next to the ledger.
- **Audit trails live in the owning services** — each backend hash-chains its own BEP-originated writes, attributed by the forwarded `X-Actor`.
- **Fraud alerts.** Bridge detects a spike and publishes the event. Core stores its per-member projection and serves scoped reads.

---

## 6. External Edges Re-exposed from L2

| Direction | Counterparty | Mechanism | Triggers which component |
|---|---|---|---|
| Sync inbound | Employee portal | REST/JSON and employee bearer in bank mode | Identity resolver and program checks |
| Sync inbound | Authorized checker | Decision and bank approval proof | Approval Controller (`confirm`) |
| Sync outbound | `loyalty-core` | REST/JSON via mTLS | Member Client, Approval Client |
| Sync outbound | `loyalty-earning` | REST/JSON via mTLS | Earning Client |
| Sync outbound | `loyalty-redemption` | REST/JSON via mTLS | Reward Client |
| Sync outbound | `loyalty-campaign` | REST/JSON via mTLS | Campaign Client |
| Sync outbound | `loyalty-core` | REST/JSON | Fraud Client |

---

## 7. Invariants & Cross-References

- **Aggregation.** Core persists approvals and fraud alerts. The owning services retain their audit events.
- **Access.** Derive roles and program grants from verified identity. Fraud operations require an explicit program.
- **Approval.** Reuse the same checker and evidence to recover an interrupted activation. Only a public `approval-<id>` reference is exposed.
- **`X-Actor` carries operator identity for audit** — every write is attributable in the owning service's hash-chained log.
- **Upstream errors are translated, not leaked** — same status + RFC-7807 `code` (e.g. `MISSING_APPROVAL`, `DSL_INVALID`, `CAP_EXCEEDED`).

**Bank rollout.** Connect production IAM and approval verification, isolate internal services and configure authenticated transport.

> The BFF never consumes Kafka. Core handles confirmation and provides the approval queue and fraud alert read model.

This is the last of the C4 Level 3 component views. See [`docs/enterprise-architect.md` §10.3](../enterprise-architect.md#103-c4-level-3-component-diagrams-delivered) for the index.

---

*End of document.*
