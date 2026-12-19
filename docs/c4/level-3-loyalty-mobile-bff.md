# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-mobile-bff`

| Field | Value |
|---|---|
| Version | 0.1 — Initial Draft |
| Status | DRAFT |
| Last updated | 2026-12-19 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.3 |
| Preceding view | [`level-2-containers.md`](level-2-containers.md) |
| Sibling views | [`level-3-loyalty-admin-bff.md`](level-3-loyalty-admin-bff.md), [`level-3-loyalty-redemption.md`](level-3-loyalty-redemption.md) |
| Service guide | [`src/loyalty-mobile-bff/DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-mobile-bff/DETAILED-DESIGN.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **Implemented lab behavior.** With bank IAM configured, only the five customer v2 operations and health checks are available. Verify the bearer through the IAM context endpoint, match exactly one `X-Identity-Source` and `X-External-Customer-Id` pair, then resolve membership in the requested program. The unprotected local fixture retains the v1 CIF endpoints. Treat those as trusted test inputs. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 3 — Component** view for the `loyalty-mobile-bff` service. Its single job is to answer:

> **How does Mobile verify customer identity, select the requested membership and protect redemption status?**

This view expands the Mobile BFF in [Level 2](level-2-containers.md). Mobile owns no ledger or membership data.

> **Note on the L3 set.** Earlier drafts deliberately omitted an L3 for the BFFs (pure aggregation, no internal bounded context). Now that the BFF is implemented as a Spring service with per-tag controllers, per-upstream ACL clients, and an upstream-error translator, an L3 component view earns its place — it is the smallest accurate picture of *how a request becomes a fan-out*.

**In scope:**

- The application-level components inside `loyalty-mobile-bff`.
- How Mobile matches the verified identity and program to a Core member.
- The three Anti-Corruption clients and the upstreams they front.
- The sync/async redemption status mirror and the upstream-error → RFC-7807 translation.

**Out of scope (deliberately):**

- The internals of `loyalty-core` / `loyalty-redemption` / `loyalty-campaign` — those are their own L3 views.
- Bank issuance of credentials, rate limiting and gateway TLS termination.
- The ElastiCache Redis read-through cache, Customer-Service display-name fetch, and Keycloak step-up challenge — wired-through / deferred (see §7).

---

## 2. Reading the Diagrams

`loyalty-mobile-bff` has exactly one execution mode: **request-driven**. There is no scheduled or async path (no datastore, no Kafka). We use **three sub-views**:

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All components + the three upstream clients + external neighbours | *What lives inside `loyalty-mobile-bff` and how is the fan-out wired?* |
| **§3.2 Aggregated Read Path** | Verify identity, resolve program membership and read | *Which member can the caller see?* |
| **§3.3 Redemption Path** | `POST /redemptions` → redemption client → sync 200 / async 202 + poll | *How does the BFF mirror the two-phase Saga to the app?* |

**Common legend** is identical to [`level-3-loyalty-redemption.md` §2](level-3-loyalty-redemption.md#2-reading-the-diagrams). Conventions specific to this service:

- A **green box** marks an **Anti-Corruption client** — a thin `RestClient` wrapper that is the BFF's only point of contact with one upstream service. The BFF is a *client* of these services, never a sharer of their data.
- There is **no data tier**. State lives entirely in the upstreams; the BFF can be rebuilt or rescaled with zero data migration.

---

## 3. The Diagrams

### 3.1 Static Topology

<p align="center">
  <img src="../images/level-3-loyalty-mobile-bff.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-mobile-bff
title C4 Level 3 — loyalty-mobile-bff — Static Topology

skinparam shadowing false
skinparam defaultTextAlignment center
skinparam nodesep 28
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
rectangle "RDB Mobile App"      <<ext>> as app
rectangle "AWS API Gateway\n+ Authentication Service" <<ext>> as gw
rectangle "loyalty-core"        <<ext>> as core
rectangle "loyalty-redemption"  <<ext>> as redm
rectangle "loyalty-campaign"    <<ext>> as camp

rectangle "**loyalty-mobile-bff**" <<svc>> {

  package "API Layer" {
    rectangle "Program Controller"   <<component>> as pctl
    rectangle "Reward Controller"    <<component>> as rctl
    rectangle "Campaign Controller"  <<component>> as cctl
  }

  package "Anti-Corruption Clients" {
    rectangle "Core Client"          <<acl>> as ccl
    rectangle "Redemption Client"    <<acl>> as rcl
    rectangle "Campaign Client"      <<acl>> as cacl
    rectangle "Upstream Error Handler" <<component>> as err
  }

  rectangle "Problem Advice\n(RFC-7807)"  <<component>> as prob
}

' Inbound
app --> gw   : HTTPS + customer token
gw  --> pctl : v2 identity and program
gw  --> rctl : redemption and status
gw  --> cctl : legacy campaign reads

' Controllers use Core for membership
pctl --> ccl  : programs / balance / tier / history
rctl --> rcl  : rewards / redeem / poll
cctl --> cacl : campaigns / drawing entries

' Clients -> upstreams
ccl  --> core : REST (resolve identity and program)
rcl  --> redm : REST (member, account, key and proof)
cacl --> camp : REST (status=LIVE)

' Cross-cutting
ccl  ..> err  : 4xx/5xx -> BffException
rcl  ..> err
cacl ..> err
err  ..> prob : translated status + code
prob --> app  : RFC-7807 Problem

note bottom of err
  No data tier, no Kafka.
  State lives entirely in the upstreams.
end note

@enduml
```

### 3.2 Aggregated Read Path

The protected flow resolves customer context before returning a program balance. A deployment without bank IAM is a compatibility fixture.

<p align="center">
  <img src="../images/level-3-loyalty-mobile-bff-read.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-mobile-bff-read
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
title Customer identity and program-scoped balance
actor Customer
participant "Mobile BFF" as Mobile
participant "Bank IAM" as IAM
participant Core
Customer -> Mobile : GET /v2/me/programs/{programId}/balance
Mobile -> IAM : Check bearer credential in protected mode
IAM --> Mobile : Customer pair and allowed programs
Mobile -> Mobile : Verify both headers and program
Mobile -> Core : Look up source and external ID
Core --> Mobile : Internal customer key
Mobile -> Core : Resolve program membership
Core --> Mobile : Member ID
Mobile -> Core : Read member projection for program
Core --> Mobile : Booked points, available points and tier
Mobile --> Customer : Balance for authorized program
@enduml
```

**Why this design:**

- **Authorization.** Match the verified identity to the supplied headers and refuse duplicate or conflicting identifiers.
- **Membership.** Core resolves a member for each customer and program. A CIF cannot substitute for the internal member ID.
- **Ownership.** A status lookup must match both the member and the program.

### 3.3 Redemption Path

Use v2 opt-in for consent. A separate redemption request carries the reward and account plus an idempotency key. Protected cashback also needs step-up proof. Save the order ID and query the same program for its status.

<p align="center">
  <img src="../images/level-3-loyalty-mobile-bff-redeem.svg" alt="">
</p>

```plantuml
@startuml level-3-loyalty-mobile-bff-redeem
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
title Submit a protected redemption and check status
actor Customer
participant "Mobile BFF" as Mobile
participant Core
participant Redemption
Customer -> Mobile : POST /v2/redemptions with key and proof
Mobile -> Mobile : Match identity and program
Mobile -> Core : Resolve customer and member keys
Mobile -> Redemption : Submit with original idempotency key
alt Synchronous commitment
  Redemption --> Mobile : COMMITTED
  Mobile --> Customer : 200 COMPLETED
else Bank result still unknown
  Redemption --> Mobile : RECONCILING
  Mobile --> Customer : 202 PENDING
  Customer -> Mobile : GET /v2/me/programs/{programId}/redemptions/{id}
  Mobile -> Redemption : Read status
  Mobile -> Mobile : Check membership and ownership
  Mobile --> Customer : Current customer-visible result
else Voucher awaiting partner
  Redemption --> Mobile : FULFILLING
  Mobile --> Customer : 202 FULFILLING
end
@enduml
```

**Why this design:**

- **The BFF mirrors, it does not orchestrate** — the two-phase Saga lives entirely in `loyalty-redemption`. The BFF's only domain logic is the status enum mapping, which is unit-tested independent of HTTP.
- **Idempotency-Key and step-up token are forwarded, not interpreted** — the BFF re-tries safely and lets redemption own reservation idempotency and step-up enforcement.
- **Errors keep their meaning** — a `409 INSUFFICIENT_BALANCE` from redemption surfaces unchanged at the edge, never a blanket `500`.

---

## 4. Component Inventory

| # | Component | Concern | Writes | Reads | Triggered by |
|---|---|---|---|---|---|
| 1 | **Program Controller** | Opt-in and program reads | — | — | Verified v2 identity or legacy fixture |
| 2 | **Reward Controller** | Redemption and status | — | — | Verified program member or legacy fixture |
| 3 | **Campaign Controller** | Campaign reads | — | — | Legacy fixture |
| 4 | **Core Client** | Anti-corruption (→ `loyalty-core`); uses the resolved program member | — | — | Program Controller |
| 5 | **Redemption Client** | Anti-corruption (→ `loyalty-redemption`); uses the resolved program member | — | — | Reward Controller |
| 6 | **Campaign Client** | Anti-corruption (→ `loyalty-campaign`); uses the resolved program member | — | — | Campaign Controller |
| 7 | **Upstream Error Handler** | Cross-cutting | — | — | Any `RestClient` 4xx/5xx (`defaultStatusHandler`) |
| 8 | **Problem Advice** | Cross-cutting | — | — | Any `BffException` thrown in a controller |

All components are **stateless**; none owns a table or a topic.

---

## 5. No Data Tier

`loyalty-mobile-bff` owns **no database and no Kafka topic**. This is the defining property of the container:

- **Balance / tier / catalogue** are read live from `loyalty-core` / `loyalty-redemption`. The L2 design allows an ElastiCache Redis read-through cache in front of these projections; v1 reads straight through (see §7).
- **No outbox, no audit table** — admin writes (and their hash-chained audit) live in the owning backend services, reached via `loyalty-admin-bff`, not here.
- **Redeploy/rescale is free** — there is no schema, no migration, no consumer offset to manage.

---

## 6. External Edges Re-exposed from L2

| Direction | Counterparty | Mechanism | Triggers which component |
|---|---|---|---|
| Sync inbound | Mobile client | REST/JSON | Verified customer v2 endpoints in bank IAM mode |
| Sync outbound | `loyalty-core` | REST/JSON via mTLS | Core Client (programs / balance / tier / history) |
| Sync outbound | `loyalty-redemption` | REST/JSON via mTLS | Redemption Client (catalogue / redeem / poll) |
| Sync outbound | `loyalty-campaign` | REST/JSON via mTLS | Campaign Client (live campaigns / drawing entries) |

---

## 7. Invariants & Cross-References

- **Aggregation only — no datastore, no Kafka.** Every piece of state lives in an upstream; the BFF is a stateless composer.
- **Customer identity.** A configured IAM endpoint is mandatory for protected requests. Failed verification cannot fall back to the compatibility path.
- **Member identity.** Resolve each program separately. A customer can have multiple memberships.
- **Response mapping.** Preserve the upstream HTTP 200 or 202. An unsettled bank payout appears as `PENDING`.
- **Upstream errors are translated, not leaked** — same status + RFC-7807 `code`, never a blanket 500.

**Bank rollout.** Replace the IAM simulator and validate the bank’s credential lifecycle, account checks and step-up proof service.

> Core provides identity lookup and balances. Redemption owns orders, settlement and status.

Next L3 view: [`level-3-loyalty-admin-bff.md`](level-3-loyalty-admin-bff.md) — employee identity + role gating, the approval lifecycle, authoring fan-out.

---

*End of document.*
