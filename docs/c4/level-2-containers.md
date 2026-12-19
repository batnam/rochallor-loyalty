# Rochallor Loyalty Platform — C4 Level 2 — Containers

| Field | Value |
|---|---|
| Version | 0.1 — Initial Draft |
| Status | DRAFT |
| Last updated | 2026-12-19 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §11.2 |
| Preceding view | [`level-1-system-context.md`](level-1-system-context.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **Implemented lab behavior.** The lab runs seven Java services, four PostgreSQL databases and Kafka. External payment, identity, statement and transport dependencies are simulated. Cloud containers, mTLS and service levels describe the deployment target. Core owns program membership and receipts. Earning prepares one delivery per eligible program. Redemption tracks bank orders through settlement. Both BFFs can enforce bank IAM. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

This document is the **C4 Level 2 — Container** view of the Rochallor Loyalty Platform. Its single job is to answer:

> **What independently deployable units make up the Rochallor Loyalty Platform, what does each one own, and how do they talk — to each other and to the bank's wider ecosystem?**

It zooms inside the single "Rochallor Loyalty Platform" box drawn at [L1](level-1-system-context.md), decomposes it into the seven application services + the data containers Loyalty owns, and shows the mechanism — transport, topics, sync vs. async — that L1 deliberately omitted.

**In scope:**

- The 7 Loyalty application containers (`loyalty-mobile-bff`, `loyalty-admin-bff`, `loyalty-core`, `loyalty-earning`, `loyalty-redemption`, `loyalty-campaign`, `loyalty-integration-bridge`).
- The data containers Loyalty owns (4 per-service RDS instances, S3).
- The shared bank-infrastructure containers Loyalty depends on (AWS API Gateway, Authentication Service, Shared MSK Kafka, ElastiCache Redis).
- Mechanism: REST/JSON vs. Kafka topic vs. JDBC, including direction and the business intent of each edge.
- The same external systems already named at L1 (Payment Hub, Core Banking Adapter, Customer Service, the Host Bank Platform's `notification-service`, Authentication Service, 3rd-Party Voucher Provider) — now with the transport that L1 hid.

**Out of scope (deliberately):**

- Components *inside* a service — Membership Aggregate, Rule Engine, Reservation Manager, individual Fulfillment Adapters, Velocity Anomaly Consumer, etc. Those belong at [C4 Level 3](../enterprise-architect.md#103-c4-level-3-component-diagrams-delivered), one diagram per high-complexity service.
- Wire-format specifics: topic names, schema versions, REST URIs, payload field lists — those live in the OpenAPI / AsyncAPI catalogues per [`Digital-Loyalty-Arch.md`](../enterprise-architect.md) §11.4.
- Deployment topology: AZs, node groups, EKS clusters, DR region. See [`Digital-Loyalty-Arch.md`](../enterprise-architect.md) §6.2.
- The five distinct BEP-operator personas — collapsed here to one "BEP Operator" archetype. The operator-level distinction is preserved at L1 [§4](level-1-system-context.md#4-actors).
- The internal-only Sweepstakes Prize Fulfilment path (T-13) — drawn implicitly as `loyalty-redemption` → `loyalty-campaign`, no separate adapter container.

---

## 2. Reading the Diagrams

L2 has too many edges (~35) to fit in one frame without crossing. We use **three sub-views**, matching the "context map + sub-views" pattern already adopted in [`Digital-Loyalty-Arch.md`](../enterprise-architect.md) §4.2:

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All containers + boundaries + structural relationships only | *What deployables exist and what owns what?* |
| **§3.2 Synchronous Path** | REST / JDBC / OIDC edges with business-intent labels | *Who calls whom on the request-response path?* |
| **§3.3 Asynchronous Path** | MSK topics + producers / consumers + the Voucher webhook | *Who publishes / consumes which events?* |

**Common legend (applies to all three diagrams):**

| Shape | Meaning |
|---|---|
| Filled dark blue rectangle | **Loyalty application container** — independently deployable Java 21 / Spring Boot 4 service on `eks-loyalty-prod`. |
| Filled slate rectangle | **Loyalty-owned data container** — RDS Postgres or S3 bucket, scoped to a single service. |
| Filled light-grey rectangle | **Shared bank infrastructure** — API Gateway, Authentication Service, Shared MSK, ElastiCache Redis. |
| Filled mid-grey rectangle | **External system** — Host Bank Platform or partner. |
| Dashed rectangle (`Rochallor Loyalty Platform`) | The Loyalty system boundary. |

**Conventions:**

- All inter-service REST calls are mTLS-secured per [§7.1](../enterprise-architect.md#71-security-reference-architecture); mTLS is not redrawn on every edge.
- Topic names appear only on §3.3 async edges. Wire-format / schema-version detail lives in the AsyncAPI catalogue.
- Bidirectional flows (e.g. Loyalty ↔ 3rd-Party Voucher Provider) appear as two directed arrows with distinct verbs, because direction encodes who initiates the call.

---

## 3. The Diagrams

### 3.1 Static Topology

Inventory only — what exists, which cluster each container belongs to, and which service owns which data store. Mechanism is deliberately omitted: no REST, no Kafka, no externals (other than the ingress chain). Use [§3.2](#32-synchronous-path) and [§3.3](#33-asynchronous-path) for the verbs and the partner systems.

<p align="center">
  <img src="../images/level-2-containers.svg" alt="">
</p>

```plantuml
@startuml level-2-containers
title Rochallor Loyalty Platform — C4 Level 2 — Static Topology

skinparam shadowing false
skinparam defaultTextAlignment center
skinparam nodesep 30
skinparam ranksep 50

skinparam rectangle {
    roundCorner<<platform>>     20
    BorderStyle<<platform>>     dashed
    BackgroundColor<<platform>> #f0f7ff
    BorderColor<<platform>>     #0b4884

    BackgroundColor<<svc>>      #0b4884
    FontColor<<svc>>            #ffffff
    BorderColor<<svc>>          #073661

    BackgroundColor<<data>>     #5d7a99
    FontColor<<data>>           #ffffff
    BorderColor<<data>>         #3d5470

    BackgroundColor<<ext>>      #b0bec5
    BackgroundColor<<infra>>    #cfd8dc
}

skinparam package {
    BackgroundColor #fafafa
    BorderColor     #9e9e9e
    FontStyle       italic
}

actor "Member"       as member
actor "BEP Operator" as operator

' Channels
rectangle "Mobile Banking App" <<ext>> as mobile
rectangle "BEP"            <<ext>> as bep

' Edge
rectangle "AWS API Gateway" <<infra>> as apigw
rectangle "Authentication Service" <<ext>> as kc

' Loyalty platform — sub-packages cluster the 7 services and 5 data containers
rectangle "**Rochallor Loyalty Platform**" <<platform>> {

  package "BFFs" {
    rectangle "loyalty-mobile-bff" <<svc>> as mbff
    rectangle "loyalty-admin-bff"  <<svc>> as abff
  }

  package "Core Services" {
    rectangle "loyalty-core"       <<svc>> as core
    rectangle "loyalty-earning"    <<svc>> as earn
    rectangle "loyalty-redemption" <<svc>> as redm
    rectangle "loyalty-campaign"   <<svc>> as camp
  }

  package "Integration" {
    rectangle "loyalty-integration-bridge" <<svc>> as bridge
  }

  package "Data Tier (Loyalty-owned)" {
    rectangle "core RDS"       <<data>> as coredb
    rectangle "earning RDS"    <<data>> as earndb
    rectangle "redemption RDS" <<data>> as redmdb
    rectangle "campaign RDS"   <<data>> as campdb
    rectangle "S3"             <<data>> as s3
  }
}

' Shared bank infra (used by Loyalty, owned by the Host Bank Platform team)
package "Shared Bank Infra" {
  rectangle "Shared MSK Kafka"  <<infra>> as msk
  rectangle "ElastiCache Redis" <<infra>> as redis
}

' External systems (detail in §3.2 / §3.3)
package "Host Bank Platform" {
  rectangle "Payment Hub"                 <<ext>> as payhub
  rectangle "Core Banking Adapter"                 <<ext>> as t24
  rectangle "Customer Service"        <<ext>> as custsvc
  rectangle "notification-service"    <<ext>> as notif
}

rectangle "3rd-Party Voucher Provider" <<ext>> as voucher

' Ingress chain (only) — short, adjacent-tier edges
member   --> mobile
operator --> bep
mobile   --> apigw
bep      --> apigw
apigw    --> kc
apigw    --> mbff
apigw    --> abff

' Ownership — service → its own data store
core --> coredb
earn --> earndb
redm --> redmdb
camp --> campdb
redm --> s3

' Hidden alignment hints so PlantUML stacks clusters top-down
mbff   -[hidden]- core
abff   -[hidden]- earn
core   -[hidden]- bridge
bridge -[hidden]- msk
msk    -[hidden]- payhub
redis  -[hidden]- voucher

@enduml
```

### 3.2 Synchronous Path

REST / JDBC / OIDC only. No Kafka — see §3.3. Layout is layered top-down: personas → channels → edge → BFFs → core services → data tier; outbound sync targets sit to the side.

<p align="center">
  <img src="../images/level-2-sync.svg" alt="">
</p>

```plantuml
@startuml level-2-sync
title Rochallor Loyalty Platform — C4 Level 2 — Synchronous Path

skinparam rectangle {
    BackgroundColor<<svc>>   #0b4884
    FontColor<<svc>>         #ffffff
    BorderColor<<svc>>       #073661

    BackgroundColor<<data>>  #5d7a99
    FontColor<<data>>        #ffffff
    BorderColor<<data>>      #3d5470

    BackgroundColor<<ext>>   #b0bec5
    FontColor<<ext>>         #000000
    BorderColor<<ext>>       #78909c

    BackgroundColor<<infra>> #cfd8dc
    FontColor<<infra>>       #000000
    BorderColor<<infra>>     #90a4ae
}
skinparam shadowing false
skinparam defaultTextAlignment center
skinparam nodesep 30
skinparam ranksep 55

actor "Member"       as member
actor "BEP Operator" as operator

rectangle "Mobile Banking App" <<ext>>   as mobile
rectangle "BEP"            <<ext>>   as bep

rectangle "AWS API Gateway" <<infra>> as apigw
rectangle "Authentication Service" <<ext>> as kc

rectangle "loyalty-mobile-bff" <<svc>>  as mbff
rectangle "loyalty-admin-bff"  <<svc>>  as abff

rectangle "loyalty-core"       <<svc>>  as core
rectangle "loyalty-earning"    <<svc>>  as earn
rectangle "loyalty-redemption" <<svc>>  as redm
rectangle "loyalty-campaign"   <<svc>>  as camp

rectangle "core RDS"       <<data>> as coredb
rectangle "earning RDS"    <<data>> as earndb
rectangle "redemption RDS" <<data>> as redmdb
rectangle "campaign RDS"   <<data>> as campdb
rectangle "S3"             <<data>> as s3
rectangle "ElastiCache Redis" <<infra>> as redis

rectangle "Customer Service"         <<ext>> as custsvc
rectangle "Payment Hub"                  <<ext>> as payhub
rectangle "3rd-Party Voucher Provider"   <<ext>> as voucher

' Ingress
member   --> mobile
operator --> bep
mobile   --> apigw : HTTPS · JWT
bep      --> apigw : HTTPS · JWT
apigw    --> kc    : OIDC · validates JWT
apigw    --> mbff  : /api/loyalty/mobile/*
apigw    --> abff  : /api/loyalty/admin/*

' Mobile BFF
mbff --> core    : balance / tier / ledger
mbff --> redm    : browse / submit redemption
mbff --> camp    : active campaigns
mbff --> redis   : read-through cache
mbff --> custsvc : display-name fetch
mbff --> kc      : step-up auth (transaction PIN)

' Admin BFF
abff --> core : Members, approvals and alerts
core --> earn : Rule activation and receipt
core --> redm : Reward activation and receipt
abff --> earn : Rule drafts and dry runs
abff --> redm : Reward catalogue admin
abff --> camp : Campaign / Drawing admin

' Internal sync
earn --> core : Earn entries via Ledger API
redm --> core : reserve / commit / release
redm --> camp : Sweepstakes Entry

' Outbound fulfilment
redm --> payhub  : Cashback disbursement
redm --> voucher : voucher provisioning
redm --> s3      : voucher PDFs

' JDBC
core --> coredb
earn --> earndb
redm --> redmdb
camp --> campdb

@enduml
```

### 3.3 Asynchronous Path

All Kafka traffic over Shared MSK, plus the 3rd-Party Voucher webhook (which completes an async saga). MSK sits in the centre; producers on the left, consumers on the right.

<p align="center">
  <img src="../images/level-2-async.svg" alt="">
</p>

```plantuml
@startuml level-2-async
title Rochallor Loyalty Platform — C4 Level 2 — Asynchronous Path

skinparam rectangle {
    BackgroundColor<<svc>>   #0b4884
    FontColor<<svc>>         #ffffff
    BorderColor<<svc>>       #073661

    BackgroundColor<<ext>>   #b0bec5

    BackgroundColor<<infra>> #cfd8dc
}
skinparam shadowing false
skinparam defaultTextAlignment center
skinparam nodesep 20
skinparam ranksep 60

' Row 1 — inbound producers (Host Bank Platform)
together {
  rectangle "Payment Hub"          <<ext>> as payhub
  rectangle "Core Banking Adapter"          <<ext>> as t24
  rectangle "Customer Service" <<ext>> as custsvc
}

' Row 1 — internal publishers (4 core services)
together {
  rectangle "loyalty-earning"    <<svc>> as earn
  rectangle "loyalty-core"       <<svc>> as core
  rectangle "loyalty-redemption" <<svc>> as redm
  rectangle "loyalty-campaign"   <<svc>> as camp
}

' Row 2 — hub
rectangle "Shared MSK Kafka" <<infra>> as msk

' Row 3 — bridge + voucher partner (both interact with bridge)
together {
  rectangle "3rd-Party Voucher Provider" <<ext>> as voucher
  rectangle "loyalty-integration-bridge" <<svc>> as bridge
}

' Row 4 — downstream consumers
together {
  rectangle "loyalty-admin-bff"          <<svc>> as abff
  rectangle "notification-service"   <<ext>> as notif
}

' Inbound producers → MSK
payhub  --> msk : loyalty.ingress.* via adapter
t24     --> msk : loyalty.ingress.* via adapter
custsvc --> msk : loyalty.ingress.* via adapter

' Internal publishers → MSK
earn --> msk : loyalty.earning.*
core --> msk : loyalty.member.* /\nloyalty.ledger.*
redm --> msk : loyalty.redemption.*
camp --> msk : loyalty.campaign.*

' MSK → translated-event consumers (Bridge republishes to these)
msk --> earn : loyalty.earn.translated.*
msk --> core : member lifecycle, reversals, fraud alerts

' Bridge ↔ MSK (consume external + republish internal + velocity + fraud)
msk    --> bridge : loyalty.ingress.* / loyalty.earn.translated.v1
bridge --> msk    : translated events, reversals, lifecycle, alerts and voucher outcomes

' MSK → downstream consumers
abff --> core  : REST, program fraud alerts
msk --> notif : loyalty.*

' Partner webhook completing async saga (HTTP, but rendered here)
voucher --> bridge : webhook ·\nfulfilment completion

note bottom of notif
  Topic naming: <producer>.<event>.v<n>
  e.g. loyalty.ingress.card_spend.v1,
       loyalty.earning.points_earned.v1
  Serialized as JSON Schema; no registry —
  backward-compat enforced in CI.
end note

@enduml
```

---

## 4. Containers

### 4.1 Application Containers (7)

All services run on `eks-loyalty-prod` (Java 21 + Spring Boot 4, per [§6.1](../enterprise-architect.md#61-technology-stack-by-layer)). Each owns its own RDS (where it has one) — no cross-service DB access.

| Container | Bounded contexts inside | Owns RDS | Sync inbound from | Sync outbound to | Async role |
|---|---|---|---|---|---|
| **`loyalty-mobile-bff`** | (none — BFF aggregation only) | — | `apigw` | `core`, `redm`, `camp`, `redis`, `custsvc`, `kc` | — |
| **`loyalty-admin-bff`** | (none — BFF aggregation only) | — | `apigw` | `core`, `earn`, `redm`, `camp` | — |
| **`loyalty-core`** | Membership and Ledger | Core database | Mobile, Admin, Earning, Redemption | Earning and Redemption for activation | Member lifecycle, reversals and fraud consumed. Member and ledger events published. |
| **`loyalty-earning`** | Earning | Earning database | Admin and Core | Core for membership and grants | Consumes `loyalty.earn.translated.v1` and publishes `loyalty.earning.points_earned.v1` |
| **`loyalty-redemption`** | Reward + Fulfillment | ✅ `loyalty-redemption RDS` | `mbff`, `abff` | `core` (reserve/commit/release), `camp` (Sweepstakes Entry), `payhub`, `voucher`, `s3` | Publishes `loyalty.redemption.*`; receives partner webhook via Bridge |
| **`loyalty-campaign`** | Campaign | ✅ `loyalty-campaign RDS` | `mbff`, `abff`, `redm` | — | Publishes `loyalty.campaign.*` |
| **`loyalty-integration-bridge`** | Integration Bridge | — | Voucher webhook | — | Consumes ingress and translated events. Publishes canonical events, alerts and voucher outcomes. |

**Notes:**

- **The 8→7 collapse**: Membership and Ledger are 8 bounded contexts but co-deployed as `loyalty-core` because they need same-transaction guarantees (Shared Kernel). Reward + Fulfillment are also co-deployed as `loyalty-redemption` to keep the Saga in-process.
- **Fraud.** Bridge detects the event. Core persists it for the affected programs. Admin serves authorized fraud operations.
- **No `loyalty-notification` container** — Loyalty publishes domain events; the Host Bank Platform's `notification-service` is the consumer that fans out to channels ([§6.6 of L1](level-1-system-context.md#66-outbound-notifications)).

### 4.2 Loyalty-Owned Data Containers

| Container | Type | Owner service | Notes |
|---|---|---|---|
| **`loyalty-core RDS`** | PostgreSQL, Multi-AZ, primary + read-replica | `loyalty-core` | Hot path of the platform: Member, Point Ledger (append-only), Reservation Table, Point Cohort Projection, Tier Projection. |
| **`loyalty-earning RDS`** | PostgreSQL, Multi-AZ | `loyalty-earning` | Earn Source registry, Earning Rules (JSON DSL), Cap counters, Idempotency-key table. |
| **`loyalty-redemption RDS`** | PostgreSQL, Multi-AZ | `loyalty-redemption` | Reward catalogue, Inventory, per-Reward eligibility config, Redemption Saga state (`HELD` / `COMMITTED` / `RELEASED`). |
| **`loyalty-campaign RDS`** | PostgreSQL, Multi-AZ | `loyalty-campaign` | Campaign aggregate, Drawing schedule, Entry list, Winner selection record. |
| **S3** (`loyalty-vouchers-*` + `loyalty-audit-archive-*`) | Object storage | `loyalty-redemption` (vouchers); all services (audit archive) | Voucher PDFs; Service Audit Log **WORM archive** — S3 Object Lock, hash-chained source, 7-year retention. |

### 4.3 Shared Bank-Infrastructure Containers Loyalty Uses

These are **drawn outside** the Loyalty platform boundary because they are not owned by Loyalty, but they are part of the runtime.

| Container | Owner | Used for |
|---|---|---|
| **AWS API Gateway** | Host Bank Platform team | Ingress for both BFFs; rate limiting; JWT presence enforcement |
| **Authentication Service** (retail-banking + business-employee-portal realms) | Host Bank Platform team | JWT validation + step-up transaction-PIN re-auth (T-07) |
| **Shared MSK Kafka** | Host Bank Platform team | All async messaging — inbound producer topics + outbound `loyalty.*` topics. Per-topic ACLs enforce isolation. |
| **ElastiCache Redis** | Host Bank Platform team | Read-through cache for `loyalty-mobile-bff` only (balance / tier / catalogue projections). Never source of truth. |

---

## 5. External Systems Consumed

These are the same seven systems named at [L1 §5](level-1-system-context.md#5-external-systems) — now with the L2 mechanism made explicit. The "Touchpoint" column links back to the canonical register in [`Digital-Loyalty-Arch.md`](../enterprise-architect.md) §8.

| System | Mechanism (L2) | Initiated by | Touchpoint |
|---|---|---|---|
| **Mobile Banking App** | REST/JSON via API Gateway → `loyalty-mobile-bff` | Mobile App | [T-09](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **BEP** | REST/JSON via API Gateway → `loyalty-admin-bff` | BEP | [T-10](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Payment Hub** | (a) Kafka `paymenthub.card_spend.v1` + `paymenthub.payment_reversed.v1` → Bridge; (b) REST disbursement called by `loyalty-redemption` Cashback Adapter | (a) Payment Hub; (b) Loyalty | [T-01, T-02, T-03](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Core Banking Adapter** | Kafka `corebank.*` → Bridge | Core Banking Adapter | [T-04](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Customer Service** | (a) Kafka `customer.closed.v1` → Bridge → `loyalty-core`; (b) REST display-name fetch from BFF (T-06, short cache, no PII persisted) | (a) Customer Service; (b) Loyalty | [T-05, T-06](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Authentication Service** | (a) OIDC — JWT validation by API Gateway; (b) REST/JSON from `loyalty-mobile-bff` (transaction-PIN challenge + verify) for step-up re-auth | (a) API Gateway; (b) Loyalty | [T-07](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **the Host Bank Platform's `notification-service`** | Kafka — subscribes to `loyalty.*` topics on MSK | notification-service | [T-08](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **3rd-Party Voucher Provider** | (a) REST/JSON outbound from `loyalty-redemption` 3P-Voucher Adapter; (b) Webhook inbound to Bridge | (a) Loyalty; (b) Partner | [T-11](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |

---

## 6. Key Relationships

Each subsection names one end-to-end flow and walks the containers it traverses. Together they cover every edge on the diagram.

### 6.1 Edge & authentication

Mobile App and BEP both ingress through one **AWS API Gateway**, which calls the **Authentication Service** to validate the bearer JWT against the appropriate realm (`retail-banking` for Members, `business-employee-portal` for BEP operators) and then routes to one of the two BFFs based on path prefix. Per-service authorisation is enforced inside each BFF using JWT claims; service-to-service hops are mTLS (cert-manager rotation, [§6.3 row 10](../enterprise-architect.md#63-technology-decisions-summary)).

### 6.2 Member surface — `loyalty-mobile-bff`

The Mobile BFF is the sole sync entry point for Members. It:

- Reads balance / tier / recent Ledger from **`loyalty-core`**, with **Redis** as a read-through cache for the hot projections.
- Browses Rewards and submits redemptions to **`loyalty-redemption`**.
- Reads active Campaigns and Drawing entries from **`loyalty-campaign`**.
- Fetches display names on demand from **Customer Service** (T-06) — short TTL cache, no PII ever persisted in Loyalty.
- Issues a step-up transaction-PIN challenge to the **Authentication Service** (T-07) for redemptions above the high-value threshold, before calling `loyalty-redemption.commit`.

The Mobile BFF implements the graceful-degradation contract: when any Loyalty container is unhealthy, the Mobile App falls back to a "Loyalty temporarily unavailable" surface and the Member's bank functions continue normally.

### 6.3 Admin surface — `loyalty-admin-bff`

The Admin BFF is the sole sync entry point for BEP. It fans out to all four core services because each admin screen targets a distinct context:

- **Program / Rule authoring** → `loyalty-earning` (CRUD on Earn Sources + Rules; dry-run endpoint).
- **Reward catalogue authoring** → `loyalty-redemption`.
- **Campaign / Drawing authoring** → `loyalty-campaign`.
- **Approvals.** Core persists requests and applies adjustments or coordinates activation. The BFF checks role and program scope.

### 6.4 Earning flow (async)

The bank adapter publishes versioned ingress. Bridge validates and translates it. For bank profiles Earning freezes eligible memberships at the transaction time and prepares the grants for each program. Core records a receipt even for a zero award. Posted grants produce a per-program earned event. A refund can arrive before a receipt and resume when the original target is recorded.

### 6.5 Redemption flow and bank settlement

Mobile resolves the customer and program. Redemption persists the order and requests a Core hold.

1. Reserve an ordinary `HELD` hold or a protected `RECONCILING` hold for cashback.
2. The Saga dispatches to the Fulfillment Adapter for the Reward Type:
   - **Cashback.** Verify account and step-up in protected mode. Send a single bank order. Look up the original order if its outcome is uncertain.
   - **Third-party voucher.** Process a signed partner webhook through Bridge. A late delivery after release needs separate review.
   - **Bill-Payment Voucher** → in-process; voucher PDF is written to **S3** and the code is emitted to the Member via `loyalty.redemption.Completed` → notification-service.
   - **Sweepstakes** → `loyalty-redemption` → `loyalty-campaign` to record the Drawing Entry (T-13).
3. Commit on success or release on confirmed failure. An uncertain bank transfer remains protected beyond TTL.
4. Stage `loyalty.redemption.completed.v1` or `loyalty.redemption.failed.v1` at terminal settlement.

### 6.6 Member lifecycle

The bank maps a customer closure to lifecycle ingress. Bridge translates the event to `loyalty.member.lifecycle.v1` and Core processes it against the customer’s memberships.

### 6.7 Outbound notifications

Every customer-visible Loyalty event (`PointsEarned`, `TierChanged`, `TierAtRisk`, `MemberOptedIn`, `PointsExpiringSoon`, `RedemptionCompleted`, `RedemptionFailed`, `DrawingCompleted`, `WinnerSelected`) is published by the relevant service to a `loyalty.*` topic. **the Host Bank Platform's `notification-service`** is the sole downstream consumer for member-facing channels (in-app / push / SMS / email). Loyalty owns no notification channel itself.

### 6.8 Velocity-anomaly / fraud

Bridge monitors `loyalty.earn.translated.v1` and publishes `loyalty.fraud.alert.v1`. Core deduplicates by event and member. Admin reads the projection over REST with a required program filter in IAM mode.

---

## 7. Cross-References

- **L1 view this decomposes:** [`level-1-system-context.md`](level-1-system-context.md)
- **Roadmap entry:** [`docs/enterprise-architect.md`](../enterprise-architect.md) §11.2 — this file is the §11.2 deliverable
- **Component view (next level):** [`docs/enterprise-architect.md`](../enterprise-architect.md) §11.3 — one L3 diagram per high-complexity service (`loyalty-core`, `loyalty-earning`, `loyalty-redemption`, `loyalty-campaign`, `loyalty-integration-bridge`)
- **Touchpoint register:** [`docs/enterprise-architect.md`](../enterprise-architect.md) §8 — T-01…T-13
- **Tech stack & deployment topology:** [`docs/enterprise-architect.md`](../enterprise-architect.md) §6.1 / §6.2
- **Bounded Context Map (DDD):** [`docs/enterprise-architect.md`](../enterprise-architect.md) §4.2.1
