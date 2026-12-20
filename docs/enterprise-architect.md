# Rochallor Loyalty Platform Architecture

**Document Type**: Retail Digital Loyalty Architecture (Business / Application / Data / Technology)

**Contributor**: Nam Vu

**Status** — Reference architecture and implementation snapshot, 2026-12-20

> **Scope of validation.** The [deployment profiles](deployments/README.md) exercise three simulated banks with seven Java services, Kafka, four application databases and a separately persisted Rochallor Engine. Bank A uses VND, B uses USD and C uses THB. The default Compose stack remains a single-program compatibility fixture. See the [operator guide](USER-GUIDE.md) for protected requests and the [test strategy](supporting-artifacts/test-strategy.md) for evidence and open checks. Production BEP, IAM, mTLS, managed infrastructure, DR and service levels below are target requirements. No live bank has been certified.

---

For the running system, begin with [the seven services and their dependencies](architecture.md). The [bank integration diagram](guides/bank-sdks.md#where-the-sdks-fit) separates authoring a module from executing it for a purchase.

## Table of Contents

1. [Context & Objectives](#1-context-objectives)
2. [Architectural Principles](#2-architectural-principles)
3. [Business Architecture](#3-business-architecture)
4. [Application Architecture](#4-application-architecture)
5. [Data Architecture](#5-data-architecture)
6. [Technology Architecture](#6-technology-architecture)
7. [Cross-cutting Concerns](#7-cross-cutting-concerns)
8. [Touchpoints with Bank's Ecosystem](#8-touchpoints-with-banks-ecosystem)
9. [Risks & Cross-Team Dependencies](#9-risks-cross-team-dependencies)
10. [C4 Views and Supporting Artifacts](#10-c4-views-and-supporting-artifacts)

---

## 1. Context & Objectives

### 1.1 Business Context

The **Rochallor Loyalty Platform** connects to the Host Bank Platform (HBP) for customer identity, payments, mobile access and employee decisions. Each bank runs a separate deployment of the same seven services. The [bank profiles](deployments/README.md) describe the exercised integrations. The reference design below also discusses a dual-currency USD/VND bank with zero-fee positioning.

The platform converts banking activity (card spend, transfers, bill payments, account state, opt-in) into **Points** under one or more configurable **Programs**, and lets Members exchange Points for **Rewards** (cashback to bank account, bill-payment vouchers, third-party digital vouchers, sweepstakes entries).

The platform must:

- **Integrate cleanly** with the existing Host Bank Platform (Payment Hub, core banking system via the Core Banking Adapter, Authentication Service, `notification-service`, managed Kubernetes, Apache Kafka, managed Postgres) — *not* reinvent any of these capabilities. (v1 HBP deployment binds these to AWS EKS / MSK / RDS Postgres.)
- **Configuration.** Staff can manage rules, rewards and campaigns within a program. Core migrations provision programs, terms and tier ladders. A new source or external provider needs integration work.
- **Be auditable end-to-end**: every Point movement is an immutable Ledger Entry; every admin action is recorded in a service audit log; every Manual Adjustment passes through a Maker-Checker workflow.
- **Be cost-disciplined**: the unit economics of points are funded by the host bank's revenue model (in the v1 HBP deployment: interchange/float income, given the zero-fee positioning) — cost-per-active-Member and outstanding-point-liability are first-class KPIs.

### 1.2 Scope

**Implemented service scope**

- One default program in the compatibility stack. Bank profiles can exercise one, three or two active programs respectively. Each program has separate membership and a separate ledger history.
- **Member lifecycle**: self-service opt-in via the Mobile Banking App, T&Cs acceptance, opt-out, reactivation.
- **Earning sources.** The seeded registry covers `CARD_SPEND`, `BILL_PAYMENT`, `FUND_TRANSFER`, `TOPUP` and `TERM_DEPOSIT_OPENED`. The welcome example uses a qualifying card purchase and a lifetime point limit.
- **Earning rule authoring** (v1 decision tables and typed v2 policies in Policy Studio) per Earn Source per Program, with additive v1 rules, grouped v2 benefits and source caps.
- **Point Ledger** (append-only, dual-balance: Qualifying + Redeemable) with FIFO expiry (default 24 months from earn date, Tier-overridable).
- **Tier framework.** A Program selects `LIFETIME`, `ROLLING_12_MONTHS` or `CALENDAR_YEAR`. The seeded Program uses `ROLLING_12_MONTHS`.
- **Reward catalogue.** `CASHBACK`, `BILL_PAYMENT_VOUCHER`, `THIRD_PARTY_VOUCHER`, `SWEEPSTAKES` and `TIER_BOOST` are exercised with lab providers. Goods and donation adapters fail when no provider is connected.
- **Two-phase redemption.** Redemption owns inventory and quoted order terms. Core owns holds and debit entries. A protected cashback hold survives timeout until the original order is resolved.
- **Campaign & Drawing** subsystem to support sweepstakes and time-bounded promotional Earning Rules.
- **Independent approval.** Core records decisions on adjustments, rule or reward activation, shared fact upgrades and cohort expiry changes.
- **Policy Studio.** Admin BFF serves the policy editor and scoped employee APIs. Additional [BEP screens](supporting-artifacts/bep-wireframes.md) illustrate the proposed portal.
- **Mobile UX integration** with the existing Mobile Banking App via a dedicated `loyalty-mobile-bff`.
- **Event publication.** The [event catalogue](supporting-artifacts/event-catalogue.md) distinguishes live topics from notification proposals. The bank owns downstream delivery.
- **Fraud controls.** Source and member caps, velocity monitoring, cumulative refunds and verified step-up for protected cashback.

**Optional extensions tested in the lab**

The [extension runbook](supporting-artifacts/extension-lab.md) covers a program-scoped
card classifier, an observation source and coordination of rule activation through
a REST WAIT step. The [verification report](supporting-artifacts/extension-verification.md)
records the A/B/C runs, limits and deferred cashback exception workflow.

**Outside the current implementation**

- **`PAY_WITH_POINTS`** reward type (real-time saga with Payment Hub at POS authorization) — deferred until Payment Hub commits to the synchronous co-spend pattern.
- **`FEE_WAIVER`** reward type — **deferred from v1** — requires a Fee Engine integration on the Host Bank side; will be added when a deployment requires it. (The v1 HBP deployment does not enable it: HBP is zero-fee, no fees to waive.)
- **BI-driven eligibility evaluation.** The compatibility API reports eligibility as a projection. Core stores enrollment status separately.
- **`MATERIAL_GOODS`** and **`CHARITY_DONATION`** Reward Types (physical fulfillment, charity-partner integration).
- **Multi-region active-active** deployment (cross-region warm standby is in-scope).
- **Cross-program conversion** and shared balances. Current processing selects each eligible program independently at transaction time.
- **CS-rep-initiated opt-in** and **auto-opt-in** (legally risky in the v1 deployment's jurisdiction — without explicit consent; deployment-specific posture).
- **Advanced fraud ML scoring** (v1 uses rule-based velocity + caps; ML-based scoring is v2).

For the detailed design, use the [container view](c4/level-2-containers.md), the seven [component views](#103-c4-level-3-component-diagrams-delivered) and the [database inventory](supporting-artifacts/data-catalogue.md).

---

## 2. Architectural Principles

The following principles govern all design decisions. Each is **opinionated and binding** — exceptions require explicit approval.

| # | Principle | Implication |
|---|---|---|
| **P1** | **Customer data minimization** | The bank owns identity. Core stores the exact source and identifier mapping. Treat customer keys, balances and linked bank references as sensitive. |
| **P2** | **Configuration ownership** | Core owns programs, terms and tiers. Earning owns rule revisions, source limits, module grants and facts. Redemption owns quoted rewards. Campaign owns drawing limits. |
| **P3** | **Bounded contexts** | Core co-locates Membership and Ledger. Redemption groups Reward and Fulfillment. Campaign groups Campaign and Drawing. Earning and Integration complete the eight contexts. The two BFFs use service APIs. |
| **P4** | **Domain Events over CDC for Cross-Team Integration** | Earn integration with Payment Hub and Core Banking Adapter uses **explicit, producer-owned, versioned domain events** on Kafka — not database CDC tailing. The event contract is the boundary; the producer's DB schema is not Loyalty's concern. |
| **P5** | **Append-Only Ledger as Source of Truth for Points** | The Point Ledger is the immutable source of truth for every Point movement. Corrections are *new compensating entries*, never UPDATE/DELETE. Balance columns on `Member` are projections — single-writer (the Ledger Service), maintained atomically with each insert. Idempotency-key is mandatory on every entry. |
| **P6** | **Two-Phase Redemption** | Every Redemption is `reserve()` → `commit()` / `release()`. Reservations live in a separate `point_reservation` table (transient state — *not* immutable Ledger entries). Only `commit()` writes a permanent `Redeemed` Ledger Entry. Fulfillment Adapters implement a uniform three-method interface regardless of sync/async fulfillment latency. |
| **P7** | **Anti-Corruption Layer for All External Systems** | Payment Hub, the Core Banking Adapter, Customer Service, the Authentication Service, `notification-service`, and partner systems (3rd-party voucher provider) are all reached only via internally-owned adapters that translate external schemas into Loyalty's domain language. The Redemption infrastructure adapter isolates the Engine SDK from domain logic. |
| **P8** | **Independent approval** | BEP routes decisions. Admin verifies the actor and program. Core enforces distinct maker and checker identities, verifies bank evidence in protected deployments and records application or review. |
| **P9** | **Loyalty is Tier-2: Mobile App Must Degrade Gracefully** | Loyalty's uptime target is **99.95%**, deliberately one tier below the Host Bank Platform's 99.99%. The Mobile Banking App must show cached loyalty balance with a "last updated" timestamp, suppress the Redeem CTA, and never block any critical-path flow on a Loyalty BFF call when Loyalty is unavailable. This is a contract, not a slide-deck NFR. |
| **P10** | **Deployment isolation** | Bank profiles use isolated Compose projects with a shared set of service images. Managed Kubernetes, managed databases and GitOps are target choices for a bank deployment. |

---

## 3. Business Architecture

### 3.1 Business Capability Map

The Digital Loyalty business capability tree consists of seven Level-1 capabilities, each decomposed into Level-2 sub-capabilities:

| Level-1 Capability | Level-2 Sub-Capabilities | Build Priority |
|---|---|---|
| **Program Management** | Program registry, tiers, terms, currency, calendar and effective dates | **Implemented through profiles, Core migrations and scoped APIs** |
| **Member Management** | Opt-In / Opt-Out; T&Cs Acceptance & Versioning; Member Profile & Preferences; Tier State; Eligibility Status (extension point); Member Search & Detail (BEP) | **v1 — Build** |
| **Points & Ledger** | Earning Calculation; Ledger Posting; Balance Projection (Redeemable + Qualifying); Reservation Lifecycle; Expiry Processing (FIFO); Idempotency & Replay; Refund Clawback | **v1 — Build (core)** |
| **Earning Framework** | Earn Source Registry; Earning Rule Authoring (DSL + Decision Table); Rule Engine; Rule Conflict Resolution; Caps (per-Rule, per-Source, per-Member); Rule Sandbox / Dry-Run | **v1 — Build** |
| **Rewards & Redemption** | Reward Catalogue; Reward Eligibility Evaluation; Two-Phase Redemption Orchestration; Fulfillment Adapter Framework (Cashback, Bill-Payment Voucher, 3rd-Party Voucher, Sweepstakes Entry); Inventory Management | **v1 — Build (4 Reward Types live)** |
| **Campaign & Engagement** | Campaign Aggregate; Scheduled Rule / Reward Activation; Drawing (Sweepstakes); Winner Selection; Member Targeting | **v1 — Build (Sweepstakes required for v1 Reward Type 7)** |
| **Fraud & Audit** | Velocity Anomaly Detection; Refund Clawback Handling; Maker-Checker for Manual Adjustments; Service Audit Logs | **v1 — Build (foundations)** |

### 3.2 Value Stream Map

End-to-end value stream for the Loyalty Member journey:

```mermaid
flowchart TB
    n_VS1["Discover<br/>& Opt-In"]
    n_VS2["Earn<br/>Points"]
    n_VS3["Progress<br/>through Tiers"]
    n_VS4["Browse<br/>Rewards"]
    n_VS5["Redeem &<br/>Fulfill"]
    n_VS6["Retain<br/>& Engage"]
    n_VS1 --> n_VS2
    n_VS2 --> n_VS3
    n_VS3 --> n_VS4
    n_VS4 --> n_VS5
    n_VS5 --> n_VS6
    n_VS6 -->|"Continued activity"| n_VS2
    n_VS1 -.- info1["Stage: Awareness, T&Cs acceptance Channel:<br/>Mobile Banking App Capability: Member<br/>Management"]
    n_VS2 -.- info2["Stage: Card spend, opt-in bonus, (future)<br/>transfers / balance held Trigger: Domain<br/>Event from Payment Hub Capability: Earning<br/>Framework + Ledger"]
    n_VS3 -.- info3["Stage: Qualifying Balance accrues, Tier<br/>evaluation periodic Capability: Member Mgmt<br/>(Tier)"]
    n_VS5 -.- info4["Stage: Reserve → Fulfill → Commit Capability:<br/>Rewards & Redemption"]
    n_VS6 -.- info5["Stage: Tier-upgrade celebration, points-<br/>expiring notifications, campaigns Capability:<br/>Campaign & Engagement"]
```

**Cross-cutting value streams** that run continuously alongside the primary stream:

- **Program & Catalog Management** — BEP-authored Earning Rules, Rewards, Campaigns
- **Fraud Monitoring** — velocity anomaly detection, clawback handling
- **Audit** — point ledger immutability, per-service audit logs for BEP admin actions

### 3.3 Customer Journey Map (Persona: Retail Loyalty Member)

| Journey Stage | Customer Objective | Customer Action | Channel | System Process | Outcome |
|---|---|---|---|---|---|
| **Discover** | Learn loyalty exists | View loyalty entry in app | Mobile Banking App home | Mobile-BFF reads Program info | Aware of program |
| **Opt-In** | Become a Member | Tap "Join", accept T&Cs | Mobile Banking App | Membership Service creates Member; `MemberOptedIn` event fires welcome bonus | Active Member with welcome points |
| **Earn (Card Spend)** | Get rewarded for normal banking | Make a card purchase | Card payment | Payment Hub → `CardSpendPosted` → Earning Service → Ledger Entry | Points credited (p95 < 10s) |
| **Track Progress** | See points / tier progress | Open loyalty screen | Mobile Banking App | Mobile-BFF reads Member + Ledger projections | Balance + tier progress bar displayed |
| **Tier Up** | Reach next tier | Continue activity over qualifying window | (Background) | Qualifying Balance crosses threshold → Tier-Upgraded event → notification | Tier upgrade notification + new benefits unlocked |
| **Browse Rewards** | Find something to redeem | View Reward Catalogue | Mobile Banking App | Mobile-BFF reads Reward Service catalogue filtered by Tier/eligibility | List of redeemable Rewards |
| **Redeem** | Exchange points for value | Tap "Redeem" on a Reward | Mobile Banking App | Reservation → Fulfillment Adapter → Commit → Ledger `Redeemed` entry | Reward issued (cashback in CASA, voucher code, sweepstakes entry, etc.) |
| **Sweepstakes Outcome** | Win a prize | (passive) | Push notification | Drawing executes at scheduled time, Winners published, notifications fanned out | Prize awarded (or no result) |
| **Points Expiring** | Avoid losing points | Receive 30-day / 60-day warning | Push / Email | Expiry job emits `PointsExpiringSoon`; `notification-service` delivers | Re-engagement triggered |

### 3.4 Stakeholder Map

```mermaid
flowchart TB
    n_Member(["Retail Loyalty<br/>Member (Customer)"])
    n_ProgMgr(["Loyalty Program<br/>Manager"])
    n_Campaign(["Campaign Manager<br/>/ Marketing"])
    n_CSMaker(["Customer Service<br/>Maker (Adjuster)"])
    n_CSChecker(["Customer Service<br/>Checker (Approver)"])
    n_Fraud(["Fraud Ops<br/>(Review Queue)"])
    n_EA(["Bank EA / IT"])
    n_RDB(["Mobile Banking App<br/>(Host Bank Platform)"])
    n_PH(["Payment Hub<br/>(Producer of Earn Events)"])
    n_T24A(["Core Banking Adapter<br/>(Producer of Account Events)"])
    n_NSvc(["notification-service<br/>(Outbound Channels)"])
    n_KC(["Authentication Service"])
    n_Voucher(["3rd-Party Voucher<br/>Provider (Partner)"])
    n_DLP["Digital Loyalty<br/>Platform"]
    n_Member -->|"Opt-in, View,<br/>Redeem"| n_RDB
    n_ProgMgr -->|"Program / Tier /<br/>Rule setup"| n_DLP
    n_Campaign -->|"Campaign mgmt"| n_DLP
    n_CSMaker -->|"Create adjustment"| n_DLP
    n_CSChecker -->|"Approve adjustment"| n_DLP
    n_Fraud -->|"Review velocity<br/>anomalies"| n_DLP
    n_EA -->|"Architecture<br/>change control"| n_DLP
    n_RDB -->|"Mobile-BFF calls"| n_DLP
    n_PH -->|"Domain events<br/>(CardSpend, etc.)"| n_DLP
    n_T24A -->|"Account events"| n_DLP
    n_DLP -->|"Push / SMS / Email<br/>event fan-out"| n_NSvc
    n_DLP <-->|"OAuth2 / JWT validation"| n_KC
    n_DLP <-->|"Voucher provisioning"| n_Voucher
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_Member external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_ProgMgr,n_Campaign,n_CSMaker,n_CSChecker,n_Fraud,n_EA,n_RDB,n_PH,n_T24A,n_NSvc,n_KC service
```

### 3.5 Domain State Machines

The platform manages three primary stateful entities — **Member**, **Redemption**, and **Reservation**.

#### 3.5.1 Member — Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : Customer opts in,<br/>T&Cs accepted
    ACTIVE --> SUSPENDED_TCS : T&Cs version advanced,<br/>member has not re-accepted<br/>(after 30-day grace)
    SUSPENDED_TCS --> ACTIVE : Member re-accepts current T&Cs
    ACTIVE --> OPTED_OUT : Member opts out
    OPTED_OUT --> ACTIVE : Member opts in again<br/>(same Member,<br/>lifecycle event = Reactivated)
    ACTIVE --> CLOSED : Customer offboarded<br/>(Customer Service CustomerClosed event)
    SUSPENDED_TCS --> CLOSED : Customer offboarded
    OPTED_OUT --> CLOSED : Customer offboarded
    CLOSED --> [*]
    note right of SUSPENDED_TCS
    During 30-day grace window
    after T&Cs version advance:
    • Member can still earn
    • Member cannot redeem
    After grace: fully restricted
    until re-acceptance.
    end note
    note left of OPTED_OUT
    Member's redeemable balance
    is preserved; existing points
    are not forfeited automatically
    (policy-configurable).
    end note
```

#### 3.5.2 Redemption — Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> RESERVED
    RESERVED --> RECONCILING : protected cashback
    RESERVED --> FULFILLING : ordinary fulfillment
    RESERVED --> RELEASED : cancelled
    RESERVED --> FAILED : preparation failed
    RECONCILING --> COMMITTED : bank paid and Core committed
    RECONCILING --> FAILED : confirmed failure
    FULFILLING --> COMMITTED : delivered
    FULFILLING --> RELEASED : timeout or cancellation
    FULFILLING --> FAILED : fulfillment failed
    COMMITTED --> [*]
    FAILED --> [*]
    RELEASED --> [*]
```

#### 3.5.3 Reservation — Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> HELD : ordinary
    [*] --> RECONCILING : protected bank order
    HELD --> COMMITTED : fulfilled
    HELD --> RELEASED : cancelled or expired
    RECONCILING --> COMMITTED : payment verified
    RECONCILING --> RELEASED : declined or cancelled before dispatch
    note right of RECONCILING
    No TTL release while payment is uncertain
    end note
    COMMITTED --> [*]
    RELEASED --> [*]
```

---

## 4. Application Architecture

### 4.1 Application Portfolio (Level 0)

The Level-0 view maps each business capability to one or more application components, organized into architectural layers:

1. **Engagement Layer** — Mobile Banking App (existing, hosts the loyalty UI), BEP (existing, hosts loyalty admin screens)
2. **Security Layer** — Authentication Service — existing, reused (both retail-banking realm and bank-business-employee-portal realm); also provides step-up proof for every protected cashback order
3. **BFF Layer** — `loyalty-mobile-bff` (customer-facing), `loyalty-admin-bff` (BEP-facing)
4. **Core Loyalty Services** — `loyalty-core` (Membership + Ledger), `loyalty-earning` (Earn Source registry + Rule Engine), `loyalty-redemption` (Reward Catalogue + Fulfillment Adapters), `loyalty-campaign` (Campaign + Drawing)
5. **Integration Layer** — `loyalty-integration-bridge` (Kafka consumers/producers translating Payment Hub / Core Banking Adapter / Host Bank Platform events into Loyalty-internal schema)
6. **Shared / Bank Services** — `notification-service` (existing, reused)
7. **Cross-System / External** — Payment Hub, Core Banking Adapter (event producers), 3rd-party voucher partner (consumer)

### 4.2 Application Domain Interaction (Logical View)

The full interaction model is too dense for a single diagram. We use a **context map** for the big picture and five **sub-views**, each scoped to one concern.

| View | Scope | Section |
|---|---|---|
| Context Map | High-level boundaries between zones | 4.2 |
| Bounded Context Map (DDD) | Internal context relationships and coupling types | 4.2.1 |
| Request Flow (Sync) | Channels → Edge → BFF → Core, synchronous path | 4.2.2 |
| ACL Adapters & External Integrations | Producers, consumers, partner systems | 4.2.3 |
| Event Backbone (Async) | Domain events between Payment Hub / Core Banking Adapter / Loyalty / notification | 4.2.4 |

#### Context Map

```mermaid
flowchart TB
    n_Channels["Channels<br/>(Mobile Banking App, BEP)"]
    n_Edge["Edge & Security<br/>(API Gateway, Authentication Service)"]
    n_BFF["Loyalty BFFs<br/>(Mobile BFF + Admin BFF)"]
    n_Core["Core Loyalty Domains<br/>(Membership, Ledger, Earning,<br/>Reward, Fulfillment, Campaign)"]
    n_Bridge["Integration Bridge<br/>(Producer/Consumer Translation)"]
    n_Events["Event Backbone<br/>(Shared Kafka cluster)"]
    n_RDB["Host Bank Platform (Existing)<br/>(Payment Hub, Core Banking Adapter,<br/>notification-service)"]
    n_Partners["Partners<br/>(3rd-Party Voucher Provider)"]
    n_Channels --> n_Edge
    n_Edge --> n_BFF
    n_BFF --> n_Core
    n_Core --> n_Bridge
    n_Bridge --> n_Events
    n_RDB -->|"Payment Hub / Core Banking<br/>Adapter events"| n_Events
    n_Core -->|"Loyalty events"| n_Events
    n_Events -->|"notification-service<br/>consumes Loyalty events"| n_RDB
    n_Core -->|"Voucher API"| n_Partners
    n_Core -->|"Rule and voucher workflows"| n_WF["Rochallor Engine"]
    n_WF --> n_WFDB[("Workflow PostgreSQL")]
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_BFF,n_Core service
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_RDB,n_Partners external
```

### 4.2.1 Bounded Context Map (DDD)

Principle **P3** mandates DDD bounded contexts with no shared models. This view documents context relationships using DDD notation.

**Relationship types used**:
- **U/S — Upstream/Supplier → Downstream/Customer**: producer's model is authoritative; consumer adapts
- **OHS/PL — Open Host Service / Published Language**: producer publishes a versioned, public contract
- **SK — Shared Kernel**: two contexts share part of the model and a transactional boundary. Highest coupling
- **CF — Conformist**: downstream adopts upstream's model wholesale
- **ACL — Anti-Corruption Layer**: downstream translates upstream model into its own

```mermaid
flowchart TB
    n_MS["Membership<br/>(MS)"]
    n_LG["Ledger<br/>(LG)"]
    n_EN["Earning<br/>(EN)"]
    n_RW["Reward<br/>(RW)"]
    n_FF["Fulfillment<br/>(FF)"]
    n_CP["Campaign<br/>(CP)"]
    n_IB["Integration Bridge<br/>(IB)"]
    n_BFF["BFFs (Mobile + Admin)<br/>(BFF)"]
    n_Cust["Customer Service"]
    n_PH["Payment Hub"]
    n_T24A["Core Banking Adapter"]
    n_NSvc["notification-service"]
    n_Voucher["3rd-Party Voucher Partner"]
    n_MS ---|"SK<br/>(loyalty-core service,<br/>same DB txn)"| n_LG
    n_EN -->|"U/S (writes Earn entries<br/>via Ledger API)"| n_LG
    n_RW -->|"U/S (calls<br/>reserve/commit/release)"| n_LG
    n_RW -->|"U/S (orchestrates adapters)"| n_FF
    n_CP -.->|"OHS/PL (Campaign-scoped<br/>rule activations)"| n_EN
    n_CP -.->|"OHS/PL (sweepstakes<br/>Reward registration)"| n_RW
    n_MS -->|"CF (customerId only,<br/>no PII duplication)"| n_Cust
    n_EN -->|"CF (via Member)"| n_Cust
    n_IB -.->|"ACL (consumes<br/>Domain Events)"| n_PH
    n_IB -.->|"ACL (consumes<br/>Domain Events)"| n_T24A
    n_IB -->|"Translated EarnEvent<br/>(OHS/PL)"| n_EN
    n_BFF -->|"U/S"| n_MS
    n_BFF -->|"U/S"| n_LG
    n_BFF -->|"U/S"| n_RW
    n_BFF -->|"U/S"| n_CP
    n_FF -.->|"ACL (partner API)"| n_Voucher
    n_FF -.->|"ACL (Cashback disbursement)"| n_PH
    n_EN -->|"OHS/PL<br/>(PointsEarned, etc.)"| n_NSvc
    n_MS -->|"OHS/PL<br/>(TierChanged, etc.)"| n_NSvc
    n_RW -->|"OHS/PL<br/>(RedemptionCompleted)"| n_NSvc
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_MS,n_LG,n_EN,n_RW,n_FF,n_CP service
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_Cust,n_PH,n_T24A,n_NSvc,n_Voucher external
    legend["U/S Upstream / Downstream<br/>OHS/PL Open Host / Published Language<br/>SK Shared Kernel (same DB txn)<br/>CF Conformist<br/>ACL Anti-Corruption Layer"]
```

#### 4.2.2 Request Flow (Synchronous Path)

Covers ingress from channels, AuthN/AuthZ, and the synchronous call chain through BFFs and Core services. External adapters and events are intentionally omitted — see 4.2.3 and 4.2.4.

```mermaid
flowchart TB
    subgraph section1["Channels"]
        n_Mobile["Mobile Banking App"]
        n_BEP["BEP<br/>(Bank Employee Portal)"]
    end
    subgraph section2["Edge & Security"]
        n_APIGW["AWS API Gateway"]
        n_KC1["Authentication Service<br/>retail-banking realm"]
        n_KC2["Authentication Service<br/>business-employee-portal realm"]
    end
    subgraph n_BFFsPkg["BFFs"]
        n_MBFF["loyalty-mobile-bff"]
        n_ABFF["loyalty-admin-bff"]
    end
    subgraph n_CorePkg["Core Services"]
        n_Core["loyalty-core<br/>(Membership + Ledger)"]
        n_Earn["loyalty-earning"]
        n_Redm["loyalty-redemption<br/>(Reward + Fulfillment)"]
        n_Camp["loyalty-campaign"]
    end
    n_Mobile --> n_APIGW
    n_BEP --> n_APIGW
    n_APIGW -->|"JWT (Customer)"| n_KC1
    n_APIGW -->|"JWT (Employee)"| n_KC2
    n_APIGW -->|"/api/loyalty/mobile/*"| n_MBFF
    n_APIGW -->|"/api/loyalty/admin/*"| n_ABFF
    n_MBFF --> n_Core
    n_MBFF --> n_Redm
    n_MBFF --> n_Camp
    n_ABFF --> n_Core
    n_ABFF --> n_Earn
    n_ABFF --> n_Redm
    n_ABFF --> n_Camp
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_MBFF,n_ABFF,n_Core,n_Earn,n_Redm,n_Camp service
```

Mobile reads Core, submits orders to Redemption and supports compatibility reads from Campaign. Admin uses all four domain services. See the [HTTP relationships](c4/level-2-containers.md#32-synchronous-path) for the individual calls.

#### 4.2.3 ACL Adapters & External Integrations

See [where both SDKs fit](guides/bank-sdks.md#where-the-sdks-fit) for the working integration and classifier paths. This conceptual view also includes bank-owned providers and downstream notifications.

All outbound and inbound traffic with external systems flows through dedicated adapters. Internal core services never call external APIs directly.

```mermaid
flowchart TB
    subgraph section1["Internal Loyalty Services"]
        n_Earn["loyalty-earning"]
        n_Core["loyalty-core<br/>(Membership + Ledger)"]
        n_Redm["loyalty-redemption"]
        n_Camp["loyalty-campaign"]
    end
    subgraph section2["Integration Bridge (Inbound ACL)"]
        n_PHIn["PaymentHub Event Consumer<br/>ACL: PaymentCompleted,<br/>CardSpendPosted,<br/>PaymentReversed"]
        n_T24In["Core Banking Adapter Event Consumer<br/>ACL: AccountBalanceSnapshot,<br/>TermDepositOpened, etc."]
        n_RDBIn["Customer-Lifecycle Event Consumer<br/>ACL: CustomerClosed"]
    end
    subgraph section3["Fulfillment Adapters (Outbound ACL)"]
        n_CashAdp["CashbackAdapter<br/>→ Payment Hub disbursement"]
        n_BillAdp["BillPaymentVoucherAdapter<br/>→ internal voucher service"]
        n_TPAdp["ThirdPartyVoucherAdapter<br/>→ partner API"]
        n_SwpAdp["SweepstakesAdapter<br/>→ internal Drawing"]
    end
    subgraph section4["Notification Adapter (Outbound)"]
        n_NotifAdp["NotificationAdapter<br/>→ notification-service"]
    end
    subgraph section5["External Systems"]
        n_PH["Payment Hub"]
        n_T24A["Core Banking Adapter"]
        n_RDBSvc["Customer Service"]
        n_VPartner["3rd-Party Voucher Partner"]
        n_NSvc["notification-service"]
    end
    n_PH -.-> n_PHIn
    n_T24A -.-> n_T24In
    n_RDBSvc -.-> n_RDBIn
    n_PHIn -->|"EarnEvent"| n_Earn
    n_T24In -->|"EarnEvent"| n_Earn
    n_RDBIn -->|"MemberLifecycle"| n_Core
    n_Redm --> n_CashAdp
    n_Redm --> n_BillAdp
    n_Redm --> n_TPAdp
    n_Redm --> n_SwpAdp
    n_CashAdp -.->|"disbursement"| n_PH
    n_BillAdp -->|"Synthetic voucher reference"| n_Redm
    n_TPAdp -.->|"voucher provision"| n_VPartner
    n_SwpAdp -.->|"record Entry"| n_Camp
    n_Core --> n_NotifAdp
    n_Earn --> n_NotifAdp
    n_Redm --> n_NotifAdp
    n_Camp --> n_NotifAdp
    n_NotifAdp -.-> n_NSvc
    n_PHIn -.- info6["Producer commits to versioned Domain Events<br/>with stable eventId. The Bridge translates to<br/>Loyalty's internal EarnEvent."]
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_Earn,n_Core,n_Redm,n_Camp service
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_PHIn,n_T24In,n_RDBIn,n_CashAdp,n_BillAdp,n_TPAdp,n_SwpAdp,n_NotifAdp,n_PH,n_T24A,n_RDBSvc,n_VPartner,n_NSvc external
```

#### 4.2.4 Event Backbone (Async)

Bank adapters map native events to the [ingress contract](asyncapi/INGRESS-CONTRACT.md). Bridge validates and translates them. The [event catalogue](supporting-artifacts/event-catalogue.md) lists the default bindings, keys and planned notification feeds.

```mermaid
flowchart TB
    n_Adapter["Host bank adapter"]
    n_Notify["Notification service<br/>(deployment integration)"]
    n_Partner["Voucher partner"]
    n_Ingress["loyalty.ingress.*<br/>5 v1 channels + v2"]
    n_Bridge["loyalty-integration-bridge"]
    n_Earn["loyalty-earning"]
    n_Core["loyalty-core"]
    n_Redm["loyalty-redemption"]
    n_Camp["loyalty-campaign"]
    n_Output["Selected domain events"]
    n_Adapter --> n_Ingress
    n_Ingress --> n_Bridge
    n_Partner -->|"signed webhook"| n_Bridge
    n_Bridge -->|"translated earn"| n_Earn
    n_Bridge -->|"lifecycle, reversal, fraud"| n_Core
    n_Bridge -->|"voucher resume"| n_Redm
    n_Core -->|"cap release"| n_Earn
    n_Core -->|"reservation release"| n_Redm
    n_Core -->|"Rule decision via REST"| n_WF["Rochallor Engine"]
    n_Redm -->|"Voucher outcome via REST"| n_WF
    n_WF -.->|"SDK worker receives settlement job"| n_Redm
    n_Earn -->|"final awards"| n_Output
    n_Core -->|"ledger, member<br/>and clawback"| n_Output
    n_Redm -->|"completed or failed"| n_Output
    n_Camp -->|"draw results"| n_Output
    n_Output -.-> n_Notify
    n_Output -.- info1["Internal event flows use Kafka. Consumers<br/>must handle redelivery."]
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_Adapter,n_Notify,n_Partner external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_Earn,n_Core,n_Redm,n_Camp service
```

### 4.3 Application Component Catalogue (Selected Highlights)

Only components requiring **special architectural attention** are detailed here. Full component-to-capability mapping is captured in the Level-0 view above.

| Component | Service | Purpose | Architectural Notes |
|---|---|---|---|
| **Membership Aggregate** | `loyalty-core` | Owns Program, Member, opt-in lifecycle, T&Cs versioning, Tier projection. | Single writer to `Member`. Tier is a projection of the Ledger + Program config, not a separate service. |
| **Point Ledger** | `loyalty-core` | Append-only ledger of all Point movements (Qualifying + Redeemable deltas). | **Source of truth for Points.** Immutable. `(sourceRef, entryType)` uniqueness enforces idempotency. |
| **Point Reservation Table** | `loyalty-core` | Ordinary and protected holds on redeemable points. | The sweeper releases expired `HELD` rows. A protected `RECONCILING` hold survives its TTL until the order is settled. |
| **Point Cohort Projection** | `loyalty-core` | Tracks per-`Earned` cohort consumption to support FIFO expiry. | Rebuildable from Ledger. Used only by Expiry Job and FIFO redemption matcher. |
| **Earn Source Registry** | `loyalty-earning` | Five seeded sources. The `PAYMENT_COMPLETED` fallback has no seeded entry. | Registry and cap migrations |
| **Rule Engine** | `loyalty-earning` | Freezes targets, revisions and source limits. Evaluates v1 tables and v2 policies, stores evidence and posts grants to Core. | Event and program delivery key |
| **Policy Studio** | `loyalty-admin-bff` | Serves the editor and simulation screens. | Standalone or embedded in BEP with a scoped employee session. |
| **Reward Catalogue** | `loyalty-redemption` | Configurable Rewards with type, eligibility, inventory, validity window. | Catalogue-driven. Adding a new Reward of an existing Type is config; a new Reward Type is engineering (new Fulfillment Adapter). |
| **Fulfillment** | `loyalty-redemption` | Routes vouchers, sweepstakes and tier boosts to adapters. A dedicated cashback processor handles bank payouts and reconciliation. | Reuse the original order ID after a lost reply. |
| **Campaign Aggregate** | `loyalty-campaign` | Stores campaigns and drawing configuration. | Earning owns the approved rules that actually award points. |
| **Integration Bridge** | `loyalty-integration-bridge` | Validates ingress, looks up v2 identity, translates events and handles signed callbacks. | No business database. The velocity window lives in memory. |
| **Maker-checker** | `loyalty-admin-bff` and `loyalty-core` | Core retains distinct maker and checker identities and links the adjustment to its approval. | Check scoped evidence in protected mode. |
| **Velocity Anomaly Consumer** | `loyalty-integration-bridge` | Checks the rate of translated earn events per customer. | Core consumes the alerts and stores one record per matching membership. |

#### Policy release and bank extensions

| Boundary | Implementation and failure behavior |
|---|---|
| Employee → Admin BFF | Bank IAM supplies the actor, roles and allowed programs. Policy Studio simulates samples or history, compares versions and submits the reviewed draft with a stable key. |
| Admin → Core | A rule submission captures the revision, policy fingerprint and approval requirements. A matching replay resolves the original case. Independent confirmation checks the bound proof. |
| Redemption → Rochallor Engine | New partner vouchers wait for evidence. The Java SDK worker settles verified jobs against Core. Expiry restores stock independently. Cashback stays with the protected payment process. |
| Core → workflow provider | Base Compose observes Program 1. Bank profiles require an explicit route. Observation runs alongside Core. Coordination checks the assigned live WAIT before the first decision. A pause applies to new proposals. Existing cases retain owner, definition version and business key. |
| Core → Earning | Recheck the target and verify the scoped activation receipt. An interrupted call can remain `APPLYING`. Conflicting evidence goes to `REVIEW`. |
| Earning → module runner | Grant a verified package digest per program. A timeout or revocation holds dependent benefits. Independent groups may post. Posted grants and historical classifications remain intact. |
| Earning → Core | Partial receipts are additive. A final receipt can be empty. Refunds apply to each actual grant, including later supplements. Restorable capacity returns through `loyalty.ledger.cap_released.v1`. |

For operator actions see [Policy Studio and DSL v2](dsl/business-policies.md). For durable
records see the [storage inventory](supporting-artifacts/data-catalogue.md).

### 4.4 Anti-Corruption Layer Pattern

Every external interaction goes through a dedicated adapter exposing a Loyalty-internal contract.

```mermaid
flowchart TB
    subgraph n_INT["Internal Domain (Stable)"]
        subgraph n_INT1["Core"]
            n_MS["Membership"]
            n_LG["Ledger"]
            n_EN["Earning"]
            n_RW["Reward"]
            n_CP["Campaign"]
        end
    end
    subgraph n_ACL["Anti-Corruption Layer (Adapters)"]
        subgraph n_ACLI["Inbound (Event Consumers)"]
            n_PHC["Bridge<br/>Card, payment and reversal ingress"]
            n_T24C["Bridge<br/>Term deposit ingress"]
            n_RDBC["Bridge<br/>Customer lifecycle ingress"]
        end
        subgraph n_ACLO["Outbound Fulfillment"]
            n_CashAdp["Cashback processor<br/>Payout and order lookup"]
            n_BillAdp["BillPaymentVoucherAdapter<br/>synthetic voucher reference"]
            n_TPAdp["ThirdPartyVoucherAdapter<br/>partner API"]
            n_SwpAdp["SweepstakesAdapter<br/>Drawing.recordEntry"]
        end
        subgraph n_ACLX["Cross-cutting Outbound"]
            n_WFAdp["Workflow adapters<br/>REST and Java worker SDK"]
            n_NotAdp["Domain event outbox<br/>Kafka publications"]
            n_KCAdp["IAM client<br/>Bank context and proofs"]
        end
    end
    subgraph n_EXT["External (Volatile)"]
        subgraph n_EXT1["Host Bank Platform"]
            n_PH["Payment Hub"]
            n_T24A["Core Banking Adapter"]
            n_RDBSvc["Customer Service"]
            n_NSvc["notification-service"]
            n_KC["Authentication Service"]
        end
        subgraph n_EXT2["Partners"]
            n_VPartner["3rd-Party Voucher<br/>Provider"]
        end
    end
    n_PH -.->|"bank adapter"| n_PHC
    n_T24A -.->|"bank adapter"| n_T24C
    n_RDBSvc -.->|"bank adapter"| n_RDBC
    n_PHC -->|"reversal"| n_LG
    n_PHC --> n_EN
    n_T24C --> n_EN
    n_RDBC --> n_MS
    n_RW --> n_CashAdp
    n_RW --> n_BillAdp
    n_RW --> n_TPAdp
    n_RW --> n_SwpAdp
    n_CashAdp -.-> n_PH
    n_TPAdp -.-> n_VPartner
    n_SwpAdp -.-> n_CP
    n_MS --> n_NotAdp
    n_EN --> n_NotAdp
    n_RW --> n_NotAdp
    n_CP --> n_NotAdp
    n_NotAdp -.-> n_NSvc
    n_MS --> n_KCAdp
    n_KCAdp -.-> n_KC
    n_RW --> n_WFAdp
    n_WFAdp -.-> n_Engine["Rochallor Engine"]
    n_ACL -.- info10["The domain sees verified outcomes.<br/>Infrastructure adapters handle wire formats and SDK calls."]
```

### 4.5 Two-Phase Redemption Pattern

Ordinary reservations use this flow. Cashback has a protected hold and a separate recovery path in §4.6.2.

```mermaid
sequenceDiagram
    participant Mobile as Mobile BFF
    participant R as Redemption
    participant C as Core
    participant A as Fulfillment adapter
    Mobile->>R: POST /redemptions with original idempotency key
    R->>R: Verify eligibility and claim available stock
    R->>C: POST /reservations
    alt Hold denied
        C-->>R: Rejection
        R->>R: Restore inventory
    else Ordinary hold created
        C-->>R: HELD with reservation ID and expiry
        R->>A: fulfil with saga context
        alt Success
            A-->>R: Delivered with reference
            R->>C: POST /reservations/{reservationId}/commit
            C->>C: Append Redeemed and mark COMMITTED
            R->>R: Complete order and stage completed event
        else Pending
            A-->>R: Job handle
            R-->>Mobile: 202 FULFILLING
        else Confirmed failure
            R->>C: POST /reservations/{reservationId}/release
            R->>R: Restore inventory and stage failed event
        end
    end
```

### 4.6 Critical Sequence Flows

These examples cover earning, payouts, partner vouchers, refunds, drawings and approvals. Use the [HTTP catalogue](supporting-artifacts/api-catalogue.md) and [event catalogue](supporting-artifacts/event-catalogue.md) for current contracts. Latency figures in this section are design targets.

#### 4.6.1 Earning — Happy Path (Card Spend)

End-to-end target: **95% of Earn Events credit Points within 10 seconds of the originating Domain Event being published.**

```mermaid
sequenceDiagram
    participant Bridge as Bridge
    participant Earning as Earning
    participant db as Earning DB
    participant Core as Core
    participant Kafka as Kafka
    Bridge->>Kafka: Canonical event and original time
    Kafka->>Earning: Deliver event
    Earning->>db: Record and compare source ID and payload
    alt No saved snapshot
        Earning->>Core: Resolve memberships at occurredAt
        Core-->>Earning: Eligible targets and tier multipliers
        Earning->>db: Freeze targets, rules and source caps
    else Snapshot exists
        Earning->>db: Read original target set
    end
    alt No eligible program
        Earning->>Core: Record no-target receipt
    else Eligible programs
        loop Each incomplete program
            Earning->>db: Commit cap use and pending grant set
            Earning->>Core: POST /ledger/earn-events
            Core->>Core: Post grants, persist receipt and check refunds
            Core-->>Earning: Entry IDs or empty receipt
            Earning->>db: Acknowledge matching delivery and stage a summary<br/>once for a nonempty final acknowledgement
        end
    end
    Earning->>Kafka: Publish outbox and await broker acknowledgment
```

**SLA targets**:
- `CardSpendPosted` published → `PointsEarned` Ledger entries written: **p95 < 10s, p99 < 30s**
- Customer push notification arrival: **< 10s** after `PointsEarned`

#### 4.6.2 Redemption — Cashback to CASA and pending settlement

A synchronous response has a p95 target of 1.5 seconds. A missing response leaves the order pending. Check the original bank order before any settlement attempt. Keep the hold when the outcome is uncertain. A confirmed decline or cancellation before dispatch permits release.

```mermaid
sequenceDiagram
    participant Mobile as Mobile
    participant Redemption as Redemption
    participant Core as Core
    participant Bank as Bank adapter
    Mobile->>Redemption: Program, reward, account, key and proof
    Redemption->>Bank: Verify ownership and step-up in protected mode
    Redemption->>Redemption: Save order ID, terms and inventory claim
    Redemption->>Core: Reserve points for the same order
    Core-->>Redemption: Protected hold
    Redemption->>Redemption: Persist dispatch claim
    Redemption->>Bank: Submit order once
    alt Unknown or pending outcome
        Redemption-->>Mobile: 202 pending
        loop Until a decision or manual review
            Redemption->>Bank: Look up the original order
        end
    end
    alt Confirmed paid
        Redemption->>Core: Commit the matching reservation
        Core-->>Redemption: Ledger entry
        Redemption->>Redemption: Complete and enqueue terminal event
    else Confirmed decline
        Redemption->>Core: Release the matching reservation
        Redemption->>Redemption: Return inventory and record failure
    else Unresolved
        Redemption->>Redemption: Keep the hold and expose a review case
    end
```

#### 4.6.3 Redemption — 3rd-Party Voucher (Async)

Redemption saves the order and a workflow reference before requesting the voucher. The relay links the order to `loyalty-voucher` v1. Redemption waits for a verified [partner callback](openapi/loyalty-integration-bridge-webhooks.yaml). If Core releases the ordinary hold first, Redemption processes the release from the ledger stream. Reconcile any later delivery with the provider. Never issue a second voucher to resolve a missing response.

```mermaid
sequenceDiagram
    participant App
    participant Mobile as Mobile BFF
    participant R as Redemption
    participant Core
    participant Partner
    participant Bridge
    participant Kafka
    participant Engine as Rochallor Engine
    participant Worker as Redemption worker
    App->>Mobile: POST /v2/redemptions with quoted terms and key
    Mobile->>R: Submit voucher request
    R->>Core: Reserve points
    Core-->>R: Ordinary hold, default 900 seconds
    R->>R: Save order and opaque workflow reference
    R->>Partner: POST /provision with customerRef and idempotency key
    Partner-->>R: Accepted with job handle
    R->>R: Save external reference and FULFILLING state
    R-->>Mobile: 202 with redemption ID
    Mobile-->>App: Poll the same order
    Partner->>Bridge: Signed POST /webhooks/voucher with jobHandle
    Bridge->>Bridge: Verify signature, time and status
    Bridge->>Kafka: Publish loyalty.fulfillment.resume.v1
    Kafka->>R: Resume by external reference
    alt Open order
        R->>R: Save the first terminal provider result
        R->>Engine: Find or start the pinned instance and signal outcome
        Worker->>Engine: Poll for a task
        Engine-->>Worker: Commit or release
        Worker->>R: Verify reference, linked instance and local outcome
        alt Issued
            R->>Core: Commit once
            R->>R: Record success and stage completed event
        else Declined
            R->>Core: Release hold
            R->>R: Restore stock once and stage failure
        end
        Worker->>Engine: Complete the job
    else Already terminal
        R->>R: Preserve outcome and investigate conflicting evidence
    end
```

The relay can establish the wait before the callback arrives. When Core expires
the hold first, Redemption returns the stock and signals `EXPIRED` without waiting
for a settlement job. See [in-flight recovery](guides/workflow-engine.md#third-party-voucher-settlement).

#### 4.6.4 Refund Clawback (PaymentReversed)

A refund references the original transaction. Core can receive it first, wait for receipts and process each original program independently. A purchase made before enrollment stays ineligible even when delivered after enrollment. The recorded no-target result resolves the refund without a debit. Partial refunds apply only the incremental reversal against recorded grants.

When Payment Hub emits a `PaymentReversed` event for a payment that previously earned Points, Loyalty claws back the originally-earned Points — even if the Member has already spent them (Redeemable Balance may go negative).

```mermaid
sequenceDiagram
    participant Bridge as Bridge
    participant Core as Core
    participant Ledger as Ledger
    participant Ops as Operations
    Bridge->>Core: Reversal ID, source ID, identity and amount
    Core->>Ledger: Lock source and compare prior refund evidence
    alt Source or program receipt still pending
        Core->>Ledger: Record WAITING for missing work
    else No eligible targets
        Core->>Ledger: Record NO_POINTS
    else Conflicting or insufficient evidence
        Core->>Ledger: Preserve REJECTED or REVIEW reason
        Ops->>Core: Inspect refund queue
    else Complete grant evidence
        loop Each original program and grant
            Core->>Core: Calculate cumulative share after caps
            Core->>Ledger: Append only the additional reversal
        end
        Core->>Ledger: Mark applied and retain source links
    end
```

#### 4.6.5 Sweepstakes — Entry + Drawing

```mermaid
sequenceDiagram
    actor Member as Member
    participant BFF as Mobile BFF
    participant Redemption as Redemption
    participant Core as Core
    participant Campaign as Campaign
    participant Kafka as Kafka
    Member->>BFF: Confirm SWEEPSTAKES reward and revision
    BFF->>Redemption: POST /redemptions with order key
    Redemption->>Core: Reserve points
    Redemption->>Campaign: POST /drawings/{id}/entries<br/>member, saga and stable entry key
    Campaign->>Campaign: Lock drawing and check key,<br/>budgets and entry window
    alt Entry accepted or matching replay
        Campaign-->>Redemption: Original entry ID
        Redemption->>Core: Commit reservation
    else Window, limit or payload conflict
        Campaign-->>Redemption: 409
        Redemption->>Core: Release hold
        Redemption->>Redemption: Restore inventory
    end
    Note over Member,Redemption: Drawing due
    Campaign->>Campaign: Lock open drawing and read entries in order
    alt Entries available
        Campaign->>Campaign: Persist winners and close
        Campaign->>Kafka: DrawingCompleted and WinnerSelected via outbox
    else No entries
        Campaign->>Kafka: DrawingVoid via outbox
    end
    Note right of Campaign: Prize delivery requires a separate<br/>integration.
```

#### 4.6.6 Manual adjustments and draft activation

A checker must be different from the maker. A confirmed adjustment and its ledger entry commit in one Core transaction. A draft activation also needs an application receipt from Earning or Redemption. Retry an interrupted confirmation with the same checker and proof. Changed terms require review. The response exposes the public reference, never the bank proof.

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

## 5. Data Architecture

### 5.1 Data Domain Model

The platform owns the following data domains. Each has a single source of truth.

| Data Domain | System of Record | Source | Refresh Pattern | Sensitivity |
|---|---|---|---|---|
| **Member Master** | Core | Identity mapping, opt-in, reactivation and closure | Event and request time | Sensitive customer and program identifiers |
| **Customer profile** | Customer Service | Bank records | Core keeps the identity mapping. The full profile stays at the bank. | High |
| **Point Ledger (append-only)** | `loyalty-core` DB | Core alone posts grants, redemption commits, reversals, expiry and adjustments | Transactional | **Financial — High** |
| **Point Reservation** | `loyalty-core` DB | Redemption requests a hold | Core records each transition | Financial |
| **Point Cohort Projection** | `loyalty-core` DB | Grants, consumption, reversals and expiry | Transactional | Financial |
| **Earn Source Registry** | `loyalty-earning` | Five seeded sources. The `PAYMENT_COMPLETED` fallback has no seeded entry. | Registry and cap migrations | Business configuration |
| **Earning Rule** | `loyalty-earning` DB | BEP authoring | Config-driven, versioned | Medium (business logic IP) |
| **Reward Catalogue** | `loyalty-redemption` DB | BEP authoring | Config-driven | Low |
| **Redemption Record** | `loyalty-redemption` DB | Redemption request and settlement evidence | Transactional | Financial and identity |
| **Campaign + Drawing + Entry** | `loyalty-campaign` DB | BEP authoring + Member redemptions | Real-time | Low |
| **Service Audit Logs** | Four database-owning services | Audited operations | Append | High |

### 5.2 Conceptual Data Model

Follow one business operation at a time. Each box uses the name of a stored table. The diagrams show selected relationships. A dotted line links records by business identifiers across service boundaries. Use the [data catalogue](supporting-artifacts/data-catalogue.md) for physical keys, columns and migrations.

#### Membership and points in Core

`customer_identity` maps a source and external ID to a local customer. One customer can have a different member ID in each Program. A membership history row supplies the status and tier at a point in time. A reservation affects spendable points before a debit appears in the ledger.

```mermaid
erDiagram
    customer_identity ||--o{ member : enrolls
    program ||--o{ member : scopes
    program ||--o{ tier : defines
    member ||--o{ membership_history : records
    member ||--o{ point_reservation : holds
    member ||--o{ point_ledger : posts
    point_ledger ||--o| point_cohort : funds
    approval_request |o--o| point_ledger : authorizes_adjustment
```

#### Purchase evidence across Earning and Core

Use the original `event_id` and `program_id` to compare Earning's target with Core's receipt. The rule and decision evidence live in Earning. One receipt can cover several ledger entries. A zero award still has a receipt. An event with no eligible Program has a separate `payment_without_target` record.

```mermaid
erDiagram
    earn_source ||--o{ earning_rule : supplies
    earning_rule ||--o{ policy_decision : evaluates
    earn_event_log ||--o{ policy_decision : explains
    earn_event_log ||--o{ idempotency_key : targets
    idempotency_key ||..o| payment_earn : delivers
    payment_earn ||--o{ payment_grant : itemizes
    payment_grant |o--|| point_ledger : identifies
    payment_refund ||--o{ payment_refund_target : resolves
    payment_refund ||--o{ payment_clawback : reverses
```

For a refund, start with `payment_refund.original_id`. Check each target before comparing a clawback's original and reversed entry IDs. A refund can wait for a purchase that has not arrived yet.

#### Rewards and drawings

Redemption stores the quoted reward revision and price on the saga. Use `reservation_id` to trace the hold in Core. For sweepstakes, follow `saga_id` to the entry in Campaign. Selection produces separate winner records with the member, draw time and seed.

```mermaid
erDiagram
    reward_type ||--o{ reward : classifies
    reward ||--o| reward_eligibility : limits
    reward ||--o| reward_inventory : stocks
    reward ||--o{ redemption_saga : quotes
    redemption_saga |o..o| point_reservation : references
    redemption_saga ||--o| voucher_workflow : coordinates
    redemption_saga ||..o| drawing_entry : purchases
    campaign ||--o{ drawing : schedules
    drawing ||--o{ drawing_entry : accepts
    drawing ||--o{ winner_record : selects
```

### 5.3 PII & Data Protection

The table describes bank deployment requirements. The local Compose stack uses development credentials and plaintext service connections. Use synthetic data there.

| Data Class | Examples | At-Rest Protection | In-Transit Protection | Access Control |
|---|---|---|---|---|
| **Customer identity** | Source, exact external ID, local customer key | Core retains the mapping. The bank holds the full profile. | Protected service transport required | Restrict reads and exports |
| **Loyalty operational** | Member balances, ledger entries, redemption history | Managed-Postgres encryption at rest (KMS) | TLS 1.3 only | Service-to-service mTLS; BEP role-based access (Authentication Service roles) |
| **Earning Rules + Reward configs** | Business logic, rule DSL | DB encryption at rest | TLS 1.3 only | BEP role-restricted; modifications audited |
| **Service audit logs** | BEP admin actions | DB encryption at rest, append-only | TLS 1.3 | Audit role only, retention set by the bank |

**Logs and evidence.** Restrict customer and member references, account tags, module inputs, approval proofs and bearer credentials. Use synthetic fixtures and redact sensitive details before sharing reports. Treat dead-letter messages as sensitive.

---

## 6. Technology Architecture

### 6.1 Technology Stack by Layer

The diagrams in §6 describe a bank deployment proposal. The [running lab](architecture.md#6-deployment-and-recovery-boundaries) uses Docker Compose, PostgreSQL, Kafka, Rochallor Engine and the repository’s GitHub Actions. It runs without Redis, S3, managed clusters or an external notification service.

The repository builds seven Java 25 and Spring Boot 4 services with Gradle 9.5.1.
The Compose stack uses PostgreSQL 16, Kafka 3.9.0 in KRaft mode and Rochallor Engine v1.3.1. The cloud components
in this section are a reference deployment. The [bank runbook](deployments/README.md)
describes the available configuration and the separate operational acceptance work.

```mermaid
flowchart TB
    n_L1["L1 — Channels (Reused from HBP)<br/>• Mobile Banking App (Flutter — hosts<br/>Loyalty UI)<br/>• BEP (Bank Employee Portal — hosts<br/>Loyalty admin screens)"]
    n_L2["L2 — Edge & Gateway<br/>• AWS API Gateway (existing)<br/>• Authentication Service — Customer +<br/>business-employee-portal realms,<br/>step-up for protected cashback"]
    n_L3["L3 — Loyalty Application Services<br/>• Java 25 + Spring Boot 4<br/>• Services: loyalty-core,<br/>loyalty-earning, loyalty-redemption,<br/>loyalty-campaign,<br/>loyalty-integration-bridge,<br/>loyalty-mobile-bff, loyalty-admin-bff"]
    n_L4["L4 — Integration & Messaging<br/>• Apache Kafka (shared MSK with HBP)<br/>• OpenAPI 3.x (REST contracts for<br/>BFFs)<br/>• AsyncAPI (event contracts)"]
    n_L5["L5 — Workflow and orchestration<br/>Rochallor Engine · rule waits and voucher jobs<br/>Redemption · SDK worker and cashback recovery<br/>Core · reservations and scheduled work"]
    n_L6["L6 — Data<br/>• PostgreSQL (RDS — four application stores<br/>and one Engine store)<br/>• Redis (ElastiCache — read-through<br/>cache for BFFs)<br/>• Object storage (S3) — for reward<br/>voucher PDFs"]
    n_L7["L7 — Platform & Observability<br/>• AWS EKS — dedicated Loyalty cluster<br/>(sister to the HBP's)<br/>• Helm + ArgoCD — GitOps deployment<br/>(matching HBP)<br/>• GitLab — source + CI (matching HBP)<br/>• Loki — logs, Prometheus + Thanos —<br/>metrics,<br/>Grafana — dashboards, OpenTelemetry —<br/>traces (matching HBP)<br/>• AWS KMS / Secrets Manager — keys &<br/>secrets (matching HBP)"]
    n_L1 --> n_L2
    n_L2 --> n_L3
    n_L3 --> n_L4
    n_L3 --> n_L5
    n_L3 --> n_L6
    n_L3 -.->|"runs on"| n_L7
    n_L4 -.-> n_L7
    n_L5 -.-> n_L7
    n_L6 -.-> n_L7
```

### 6.2 Deployment Topology (Logical)

In the current [Compose deployment](guides/workflow-engine.md), Engine is a private,
independently restartable service with its own PostgreSQL volume. A one-shot publisher
checks versioned definitions. Core uses REST for the rule lifecycle. Redemption polls
with the Java worker SDK. Applications can start during an Engine outage. A linked
voucher can remain pending until a worker settles it or Core releases the hold.
The diagram below places the same responsibilities in a proposed managed environment.

```mermaid
flowchart TB
    n_Internet["Internet"]
    subgraph n_DMZ["Edge (shared with HBP)"]
        n_WAF["AWS WAF / CloudFront"]
        n_APIGW["AWS API Gateway"]
        n_KC["Authentication Service<br/>(Customer + business-employee-portal<br/>realms, transaction-PIN step-up)"]
    end
    subgraph n_K8s["EKS Cluster: eks-loyalty-prod<br/>(sister to the HBP cluster)<br/>Multi-AZ × 3 in ap-southeast-1"]
        n_BFFs["BFFs<br/>• loyalty-mobile-bff<br/>• loyalty-admin-bff"]
        n_Core["Core Loyalty Services<br/>• loyalty-core (Membership + Ledger)<br/>• loyalty-earning (Rule Engine)<br/>• loyalty-redemption (Reward +<br/>Fulfillment)<br/>• loyalty-campaign (Campaign +<br/>Drawing)"]
        n_Workflow["Rochallor Engine"]
        n_Init["Workflow publisher"]
        n_Integ["Integration<br/>• loyalty-integration-bridge<br/>(Kafka consumers + producers,<br/>velocity anomaly consumer)"]
    end
    subgraph n_Data["Data Tier (AWS RDS + ElastiCache)"]
        n_WorkflowDB[("Engine PostgreSQL")]
        n_RDS["RDS Postgres — one per service<br/>• loyalty-core RDS (Multi-AZ, primary<br/>+ read-replica)<br/>• loyalty-earning RDS (Multi-AZ)<br/>• loyalty-redemption RDS (Multi-AZ)<br/>• loyalty-campaign RDS (Multi-AZ)"]
        n_Redis["ElastiCache Redis<br/>• shared, cluster-mode-disabled<br/>• read-through cache for BFFs"]
        n_S3["S3<br/>• voucher PDFs"]
    end
    subgraph n_Shared["Shared Bank Infrastructure"]
        n_MSK["Shared MSK Kafka<br/>(loyalty.* + paymenthub.* + ...)"]
        n_RDBStack["Host Bank Platform (existing)<br/>• Payment Hub<br/>• Core Banking Adapter<br/>• notification-service<br/>• Customer Master"]
    end
    subgraph n_DR["DR Region: ap-southeast-2 (warm standby)"]
        n_DRTopology["Async-replicated RDS snapshots<br/>+ Terraform-deployable EKS cluster<br/>(RPO 15 min / RTO 60 min)"]
    end
    subgraph n_Ext["External Partners"]
        n_Voucher["3rd-Party Voucher<br/>Provider"]
    end
    n_Internet -->|"HTTPS"| n_WAF
    n_WAF --> n_APIGW
    n_APIGW --> n_KC
    n_APIGW --> n_BFFs
    n_BFFs -->|"REST"| n_Core
    n_BFFs --> n_Redis
    n_Core --> n_RDS
    n_Core -->|"Core and Redemption"| n_Workflow
    n_Init -->|"Publish definitions"| n_Workflow
    n_Workflow --> n_WorkflowDB
    n_WorkflowDB -.->|"Backup"| n_DRTopology
    n_Core --> n_MSK
    n_Integ <--> n_MSK
    n_MSK -->|"notification-service<br/>consumes loyalty events"| n_RDBStack
    n_RDBStack -->|"Payment Hub +<br/>Core Banking Adapter +<br/>Customer Service events"| n_MSK
    n_Core -->|"(via Fulfillment<br/>Adapter)"| n_Voucher
    n_RDS -.->|"async replication"| n_DRTopology
```

### 6.3 Technology Decisions Summary

| # | Decision | Choice | Rationale |
|---|---|---|---|
| 1 | Application Runtime | **Java 25 + Spring Boot 4** | Matches HBP; no reason to diverge |
| 2 | Primary Database | **PostgreSQL on AWS RDS, one instance per service** | Bounded-context isolation enforced infrastructurally; RDS Multi-AZ for HA; ~$400/month total cost is negligible |
| 3 | Cache | **AWS ElastiCache Redis** (shared with HBP) | Matches HBP; only used as BFF read-through cache, never source of truth |
| 4 | Event Bus | **Apache Kafka — shared MSK cluster with HBP** | Topic-level ACLs enforce isolation without two MSK control planes; aligned with bank ops |
| 5 | Event Schema | Versioned JSON contracts on Kafka. See the [event catalogue](supporting-artifacts/event-catalogue.md). | SDK boundary checks run in CI. Review changes to other contracts with consumers. |
| 6 | Container Orchestration | **AWS EKS — dedicated `eks-loyalty-prod` cluster** | Blast-radius isolation from the HBP |
| 7 | Autoscaling | **Karpenter** | Matches HBP |
| 8 | GitOps Deployment | **ArgoCD + Helm**, source in GitLab | Matches HBP |
| 9 | IAM | **Authentication Service** — existing realms (customer + employee) + transaction-PIN step-up | Reused; no new realm |
| 10 | Service-to-service auth | **mTLS + cert-manager rotation** | Matches HBP |
| 11 | Observability | **Loki (logs), Prometheus + Thanos (metrics), Grafana, OpenTelemetry (traces)** | Matches HBP |
| 12 | Earning Integration | **Domain events on Kafka — NOT CDC from Payment Hub tables** | Producer-owned versioned contract; resists schema drift |
| 13 | Earning Rule Authoring | **JSON decision tables and Policy Studio for DSL v2** | Safe (not Turing-complete); auditable; dry-runnable |
| 14 | Point Ledger | **Append-only ledger with dual `qualifying_delta` / `redeemable_delta`** + balance projection | Audit, retention, idempotency by design |
| 15 | Redemption Pattern | **Two-phase reserve/commit/release with separate reservation table** | Absorbs mixed sync/async fulfillment latency; preserves Ledger immutability |
| 16 | Point Expiry | **Fixed expiry from earn date with FIFO consumption + Tier-level overrides** | Industry standard; auditable; bounded liability |
| 17 | Service Decomposition | **8 bounded contexts deployed as 7 services (hybrid)** | Membership + Ledger share txn boundary; Earning, Reward+Fulfillment, Campaign, Bridge isolated; 2 BFFs |
| 18 | Availability Tier | **Tier-2: 99.95% with mobile graceful-degradation contract** | Loyalty is not on critical payment path; mobile must degrade cleanly |
| 19 | Manual Adjustments | **Independent approval with bank evidence** | BEP routes decisions. Core checks separation and posts an adjustment once. A clawback can make the balance negative. |
| 20 | DR Posture | **Cross-region warm standby (Sydney); RPO 15 min / RTO 60 min** | Loyalty is tier-2; tighter targets would 3× infra cost for marginal value |

---

## 7. Cross-cutting Concerns

### 7.1 Security Reference Architecture

```mermaid
flowchart TB
    n_Perimeter["Perimeter<br/>(AWS WAF, CloudFront)"]
    n_Gateway["Gateway<br/>(AWS API Gateway,<br/>OAuth 2.0 / JWT validation,<br/>rate limiting, request logging)"]
    n_Mesh["Service Mesh / mTLS<br/>(mutual TLS between services,<br/>cert-manager rotation)"]
    n_App["Application<br/>(RBAC via Authentication Service<br/>roles,<br/>Maker-Checker for adjustments,<br/>input validation, quote-bound<br/>step-up for protected cashback)"]
    n_Data["Data<br/>(managed-Postgres encryption<br/>at rest — KMS,<br/>TLS 1.3 in transit,<br/>restricted identity and order data)"]
    n_Audit["Audit & Monitoring<br/>(immutable Point Ledger,<br/>per-service audit log,<br/>fraud velocity consumer,<br/>SIEM integration via Loki)"]
    n_Perimeter --> n_Gateway
    n_Gateway --> n_Mesh
    n_Mesh --> n_App
    n_App --> n_Data
    n_Data -.->|"all access logged"| n_Audit
    n_App -.-> n_Audit
    n_Gateway -.-> n_Audit
```

**Authentication & Authorization:**
- **Customer.** The protected Mobile BFF validates the bearer through the bank context service, matches both identity headers and resolves the member for the requested program. Protected cashback also verifies the account and step-up proof.
- **Employee.** Protected Admin derives roles and program grants from IAM. Caller identity query parameters are disabled. The lab uses an opaque bearer and simulated IAM. Integration with the bank’s token issuer and BEP is a rollout dependency.
- **Service-to-service.** The target is mTLS inside the managed cluster. Isolate internal APIs and IAM service credentials in the lab.
- **Manual adjustments:** Maker-Checker workflow with per-role caps.

**Card data.** The adapter contract excludes PAN and card digits. Review the actual data flows and compliance scope with the bank before deployment.

### 7.2 Observability

| Concern | Mechanism | Retention |
|---|---|---|
| **Metrics** | OpenTelemetry → Prometheus → Thanos → Grafana | 90 days |
| **Application Logs** | Structured JSON → Loki | 90 days hot, 1 year cold |
| **Distributed Traces** | OpenTelemetry → Tempo (or as Host Bank Platforms) | 30 days |
| **Service Audit Logs** (BEP admin actions) | Insert-only PostgreSQL audit tables and hash links | Proposed external WORM archive with a seven-year retention target |
| **Point Ledger** (customer-facing audit) | DB append-only in `loyalty-core` | Indefinite (operational) |
| **Alerts** | Grafana Alerting → PagerDuty / Slack | n/a |

**Mandatory alerts** (page on-call immediately):
- Earning consumer lag > 60s for any `paymenthub.*` topic
- Reservation TTL sweeper fails or skips a run
- Fulfillment Adapter error rate > 1% over a 5-minute window
- Third-party voucher partner availability below threshold
- Failed workflow publication, overdue rule cases, expired voucher leases or settlement jobs with exhausted retries
- Member balance projection drift detected (Ledger sum vs `Member.redeemable_balance`)
- Proposed alert on divergence between database audit hashes and external archive checkpoints
- Manual Adjustment without `checker_user_id` populated (data-integrity check)

**Mandatory dashboards (per service, plus global):**
- Golden-four (RPS, latency p50/p95/p99, error rate, saturation)
- Business KPIs: active Members, earn rate, redemption rate

### 7.3 Resilience, Backup & DR

> Mechanisms below cite v1 HBP deployment vendor bindings per the §6.1 [Deployment binding](#61-technology-stack-by-layer) note. Other deployments substitute equivalent managed-Kubernetes / managed-Postgres / cache primitives.

| Aspect | Target | Mechanism |
|---|---|---|
| **Availability** | 99.95% (tier-2) | EKS multi-AZ, RDS Multi-AZ, ElastiCache cluster-mode |
| **RPO** | ≤ 15 min | RDS continuous WAL streaming + cross-region async replica |
| **RTO** | ≤ 60 min | Cross-region warm standby (Sydney): RDS restore + Terraform-deployable EKS |
| **Daily backups** | 30-day retention | RDS automated snapshots, off-region copy |
| **Weekly backups** | 90-day retention | RDS snapshot lifecycle, off-region |
| **PITR** | Mandatory; 30-day minimum | RDS WAL archive |
| **DR drill** | Quarterly | Restore-and-verify in `ap-southeast-2`; document time-to-recover |

Include Engine history in the recovery checkpoint. Verify that restored rule cases
and voucher orders still point to the same instances before restarting workers.
The [recovery guide](guides/workflow-engine.md#upgrade-restart-and-rollback) distinguishes
restoring history from republishing definitions.

### 7.4 Fraud & Audit

**Three independent audit surfaces:**
1. **Point Ledger** — immutable, customer-facing, ties every Point movement back to its originating event/action.
2. **Per-service audit log** records the actor, action and change in PostgreSQL. S3 Object Lock archival and verification require separate infrastructure.
3. **Maker-Checker queue** — every Manual Adjustment carries disjoint maker + checker identities.

**Fraud-control mechanisms:**
- **Source-Aggregate Caps** per Earn Source per Program (e.g. 1,000 points/day/Member from `CARD_SPEND`).
- **Per-Rule Caps** authored by BEP within the DSL.
- **Per-Member Daily Cap** at the Program level (configurable hard ceiling).
- **Velocity alerts.** Bridge monitors translated earn events. Core projects alerts by member and Admin authorizes each program-filtered read.
- **Refund Clawback** triggered by `PaymentReversed` Domain Events; written as compensating Ledger Entries.
- **Negative Balance Policy** — allowed. Member cannot redeem until balance ≥ 0; CS may issue a goodwill Adjusted entry via Maker-Checker.
- **Cashback step-up.** In protected mode every cashback order requires proof bound to the customer, account, program, quoted reward terms and payout.

---

## 8. Touchpoints with Bank's Ecosystem

The full catalogue of integration touchpoints. Each must have a documented adapter (P7).

| # | Touchpoint | Direction | Mechanism | Producer / Consumer Responsibility | Status |
|---|---|---|---|---|---|
| **T-01** | Card and payment settlement | Inbound | v1 card or payment ingress, or v2 | Bank adapter emits one canonical activity and preserves its transaction time | Supported channels, enable per bank |
| **T-02** | Refunds | Inbound | Reversal ingress | Adapter supplies the original payment reference and a stable refund ID. Core applies incremental recovery. | Tested with synthetic payments |
| **T-03** | Cashback | Outbound | Bank adapter payout, status and statement | Redemption uses the original order for lookup and reconciliation | Profile-dependent |
| **T-04** | Term deposits | Inbound | Term deposit ingress | Bank maps a confirmed opening to the Loyalty contract | Balance snapshots remain a proposal |
| **T-05** | Customer closure | Inbound | Customer lifecycle ingress | Bridge resolves v2 identity. Core closes linked memberships. | Supported |
| **T-06** | Customer display data | Bank UI | Host customer service | Keep display enrichment in the bank boundary | Proposed integration |
| **T-07** | IAM and approval evidence | Outbound | Authenticated bank service calls | Verify identity, program access, ownership, step-up and independent decisions | Synthetic provider in controls runs |
| **T-08** | Notifications | Outbound | Selected Kafka events | Bank supplies routing and delivery. Check the physical topics before subscribing. | External integration |
| **T-09** | Mobile app | Inbound | Mobile BFF | Bank app handles stale quotes, pending outcomes and interrupted service | Seven protected operations |
| **T-10** | BEP | Inbound | Admin BFF and embedded Policy Studio | Gateway supplies the authenticated employee and program access | Lab portal and IAM |
| **T-11** | Voucher provider | Both | Provisioning request and signed webhook | Redemption retains the provider reference. Bridge publishes the callback. | Partner certification pending |
| **T-13** | Sweepstakes entry | Internal | Redemption → Campaign | Stable entry key, drawing budgets and recorded selection | Automated prize delivery remains open |

---

## 9. Risks & Cross-Team Dependencies

Cross-team and external dependencies that affect v1 delivery:

| ID | Risk / Dependency | Owning Team | Severity | Mitigation |
|---|---|---|---|---|
| **R1** | Missing or inconsistent settlement evidence | Bank adapter owner | **Critical** | Agree the native mapping and test duplicates, partial refunds and delayed delivery against versioned ingress. |
| **R2** | Third-party voucher availability | Partnerships team and Loyalty | **High** | Verify provisioning, signed callback, timeout and late-delivery reconciliation before enabling the offer. |
| **R3** | Sweepstakes prize delivery | Bank operations and Loyalty | Medium | Verify drawing limits and winner evidence. Agree responsibility for notification and fulfillment before launching a drawing. |
| **R4** | Mobile Banking App team must commit to graceful-degradation pattern (P9) — cached balance + suppress Redeem CTA + no critical-path coupling | Mobile Banking team | **Critical** | Signed contract on UX behaviour before integration; code-review enforcement; integration test scenarios for "Loyalty unavailable" scenarios. |
| **R5** | Cost-per-point unit economics — the bank funds points from its revenue model (in the v1 HBP deployment: interchange/float income, given its zero-fee positioning and lack of a fee pool) | Finance / Product | **High** | Cost-per-point caps in NFRs; daily/monthly per-member earn caps as a hard ceiling; Finance has approval rights on Earning Rule changes that affect cost-per-point > threshold. |
| **R6** | Shared Kafka topic ACLs expose or accept traffic outside the bank boundary | Host Bank Platform team | Medium | Review grants for every added topic. Verify cross-tenant isolation on bank infrastructure before release. |
| **R7** | Bank Notification Service capacity — Loyalty adds high-volume notification load (PointsEarned per card swipe) | Notification team | Medium | Capacity plan + load test pre-launch; Loyalty may choose to batch / throttle high-frequency notification types (e.g. don't notify on every card swipe — daily summary instead). |

---

## 10. C4 Views and Supporting Artifacts

Start with the [running system](architecture.md). Use the views below to trace a relationship to the responsible service and its contract.

### 10.1 C4 Level 1 — System Context Diagram  ✅ Delivered

The [system context](c4/level-1-system-context.md) identifies the customer and employee roles, bank systems and external voucher partner. Each arrow describes a business interaction.

### 10.2 C4 Level 2 — Container Diagram  ✅ Delivered

The [container diagrams](c4/level-2-containers.md) separate the bank's proposed infrastructure, synchronous calls and asynchronous events. The service inventory describes the seven processes available in Compose.

### 10.3 C4 Level 3 — Component Diagrams  ✅ Delivered

Choose the service that owns the decision or record you need to inspect.

| Service | L3 file | Headline components |
|---|---|---|
| **`loyalty-core`** | [`level-3-loyalty-core.md`](c4/level-3-loyalty-core.md) | Identity, membership history, tiers, ledger, grant receipts, refunds, holds, expiry conversions, approvals and workflow coordination |
| **`loyalty-earning`** | [`level-3-loyalty-earning.md`](c4/level-3-loyalty-earning.md) | Source registry, v1 interpreter, v2 policies, observations, modules, simulation, target recovery and cap restoration |
| **`loyalty-redemption`** | [`level-3-loyalty-redemption.md`](c4/level-3-loyalty-redemption.md) | Catalogue, price revisions, inventory, saga, cashback recovery, fulfillment adapters and late vouchers |
| **`loyalty-campaign`** | [`level-3-loyalty-campaign.md`](c4/level-3-loyalty-campaign.md) | Campaigns, drawing windows, entry budgets, selection strategies, winner evidence and outcome publication |
| **`loyalty-integration-bridge`** | [Integration Bridge](c4/level-3-loyalty-integration-bridge.md) | Versioned ingress validation, source translation, reversal forwarding, voucher callbacks and alerts |
| **`loyalty-mobile-bff`** | [Mobile BFF](c4/level-3-loyalty-mobile-bff.md) | Verified identity, program membership, eligible offers, balance, history, placement and order ownership |
| **`loyalty-admin-bff`** | [Admin BFF](c4/level-3-loyalty-admin-bff.md) | Employee scope, Policy Studio, approval queue, module review, workflow routes and operations |

### 10.4 Supporting Artifacts

- [Data catalogue](supporting-artifacts/data-catalogue.md) lists the tables, keys and columns verified on PostgreSQL 16.
- [Flyway migrations](supporting-artifacts/data-catalogue.md#10-flyway-migrations) link to all 54 versioned scripts for the four owning services.
- [Event catalogue](supporting-artifacts/event-catalogue.md) covers versioned ingress, translated events, scoped grant notifications, refunds and recovery.
- [API catalogue](supporting-artifacts/api-catalogue.md) lists the 139 Spring operations and five bank adapter operations. Internal contracts use OpenAPI 3.1.0 for mutual TLS declarations. Use the contract version in each file for generation.
- [Threat model](supporting-artifacts/threat-model.md) separates deployed controls from bank requirements and covers the module runner, observation sources and workflow providers.
- [Test strategy](supporting-artifacts/test-strategy.md) distinguishes GitHub Actions checks, measured regression results and proposed deployment tests.
- [Customer journeys](supporting-artifacts/customer-journey-maps.md) map earning, redemption, tier progression and drawings to the available mobile operations.
- [BEP wireframes](supporting-artifacts/bep-wireframes.md) distinguish proposed bank screens from the implemented Policy Studio.
- [Sample DSL library](supporting-artifacts/sample-dsl-library.md) covers the seven v1 decision-table examples. [Policy Studio and DSL v2](dsl/business-policies.md) cover typed expressions, history, recovery and approval.
- [Bank profiles](deployments/README.md) and the [extension lab](supporting-artifacts/extension-lab.md) describe reproducible local deployments and their limits.

---

## Document Control

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference architecture and implementation snapshot, 2026-12-20 |
| Author | Nam Vu |

---

*End of document.*
