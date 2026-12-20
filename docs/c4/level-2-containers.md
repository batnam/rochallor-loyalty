# Rochallor Loyalty Platform — C4 Level 2 — Containers

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference design and lab implementation |
| Last updated | 2026-12-20 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.2 |
| Preceding view | [`level-1-system-context.md`](level-1-system-context.md) |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **Implemented lab behavior.** The lab runs seven Java services, four application databases, Kafka and Rochallor Engine with a dedicated PostgreSQL database. External payment, identity, statement and transport dependencies are simulated. Cloud containers, mTLS and service levels describe the deployment target. Core owns program membership and receipts. Earning prepares one delivery per eligible program. Redemption tracks bank orders through settlement. Both BFFs can enforce bank IAM. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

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
- Wire-format specifics: topic names, schema versions, REST URIs, payload field lists — those live in the OpenAPI / AsyncAPI catalogues per [Enterprise architecture](../enterprise-architect.md) §10.4.
- Deployment topology: AZs, node groups, EKS clusters, DR region. See [Enterprise architecture](../enterprise-architect.md) §6.2.
- The five distinct BEP-operator personas — collapsed here to one "BEP Operator" archetype. The operator-level distinction is preserved at L1 [§4](level-1-system-context.md#4-actors).
- Prize fulfillment after a drawing. T-13 covers entry submission from Redemption to Campaign, selection and publication.

---

## 2. Reading the Diagrams

L2 has too many edges (~35) to fit in one frame without crossing. We use **three sub-views**, matching the "context map + sub-views" pattern already adopted in [Enterprise architecture](../enterprise-architect.md) §4.2:

| Sub-view | Scope | What it answers |
|---|---|---|
| **§3.1 Static Topology** | All containers + boundaries + structural relationships only | *What deployables exist and what owns what?* |
| **§3.2 Synchronous Path** | REST / JDBC / OIDC edges with business-intent labels | *Who calls whom on the request-response path?* |
| **§3.3 Asynchronous Path** | MSK topics + producers / consumers + the Voucher webhook | *Who publishes / consumes which events?* |

**Common legend (applies to all three diagrams):**

| Shape | Meaning |
|---|---|
| Blue outline | **Loyalty application container** — independently deployable Java 25 / Spring Boot 4 service on `eks-loyalty-prod`. |
| Purple outline | **Loyalty-owned data container** — RDS Postgres or S3 bucket, scoped to a single service. |
| Green outline | **Shared bank infrastructure** — API Gateway, Authentication Service, Shared MSK, ElastiCache Redis. |
| Grey outline | **External system** — Host Bank Platform or partner. |
| Named boundary (`Rochallor Loyalty Platform`) | The Loyalty system boundary. |

**Conventions:**

- The [bank security design](../enterprise-architect.md#71-security-reference-architecture) calls for mTLS between services. Local Compose uses HTTP.
- Topic names appear only on §3.3 async edges. Wire-format / schema-version detail lives in the AsyncAPI catalogue.
- Bidirectional flows (e.g. Loyalty ↔ 3rd-Party Voucher Provider) appear as two directed arrows with distinct verbs, because direction encodes who initiates the call.

---

## 3. The Diagrams

The diagrams show a target bank deployment. Managed infrastructure, Redis, external
notification delivery and object storage are design options. The implementation
inventory in §4 covers the services and interfaces available in Compose.

**Workflow infrastructure.** [Rochallor Engine](../guides/workflow-engine.md) runs alongside Kafka and PostgreSQL. The publisher exits after verifying the definitions. Core observes Program 1 in base Compose. Bank profiles require explicit rule routes. Redemption polls for voucher jobs independently of the rule route.

**Optional extensions.** The [extension lab](../supporting-artifacts/extension-lab.md)
adds a private Wasm runner reachable only from Earning and two workflow routes from
Core, one to Rochallor and one to a simulated BPM. Admin BFF manages grants and
routes through the service owners. A workflow outage can delay a new approval.
Existing earning rules continue. A runner outage can hold just the dependent benefits
and their competitors. Neither service participates in cashback dispatch.


### 3.1 Static Topology

Inventory only — what exists, which cluster each container belongs to, and which service owns which data store. Mechanism is deliberately omitted: no REST, no Kafka, no externals (other than the ingress chain). Use [§3.2](#32-synchronous-path) and [§3.3](#33-asynchronous-path) for the verbs and the partner systems.

```mermaid
flowchart TB
    n_member(["Member"])
    n_operator(["BEP Operator"])
    n_mobile["Mobile Banking App"]
    n_bep["BEP"]
    n_apigw["AWS API Gateway"]
    n_kc["Authentication Service"]
    subgraph section1["Rochallor Loyalty Platform"]
        subgraph section2["BFFs"]
            n_mbff["loyalty-mobile-bff"]
            n_abff["loyalty-admin-bff"]
        end
        subgraph section3["Core Services"]
            n_core["loyalty-core"]
            n_earn["loyalty-earning"]
            n_redm["loyalty-redemption"]
            n_camp["loyalty-campaign"]
        end
        subgraph section4["Integration"]
            n_bridge["loyalty-integration-bridge"]
        end
        subgraph workflow["Private workflow network"]
            n_init["workflow-init"]
            n_engine["Rochallor Engine"]
            n_init --> n_engine
        end
        subgraph section5["Data Tier (Loyalty-owned)"]
            n_enginedb[("workflow-db")]
            n_coredb[("core RDS")]
            n_earndb[("earning RDS")]
            n_redmdb[("redemption RDS")]
            n_campdb[("campaign RDS")]
            n_s3[("S3")]
        end
    end
    subgraph section6["Shared Bank Infra"]
        n_msk["Shared MSK Kafka"]
        n_redis["ElastiCache Redis"]
    end
    subgraph section7["Host Bank Platform"]
        n_payhub["Payment Hub"]
        n_t24["Core Banking Adapter"]
        n_custsvc["Customer Service"]
        n_notif["notification-service"]
    end
    n_voucher["3rd-Party Voucher Provider"]
    n_member --> n_mobile
    n_operator --> n_bep
    n_mobile --> n_apigw
    n_bep --> n_apigw
    n_apigw --> n_kc
    n_apigw --> n_mbff
    n_apigw --> n_abff
    n_core --> n_engine
    n_redm --> n_engine
    n_engine --> n_enginedb
    class n_engine,n_init service
    class n_enginedb storage
    n_core --> n_coredb
    n_earn --> n_earndb
    n_redm --> n_redmdb
    n_camp --> n_campdb
    n_redm --> n_s3
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_mobile,n_bep,n_kc,n_payhub,n_t24,n_custsvc,n_notif,n_voucher external
    classDef shared fill:#00251B1E,stroke:#229D86,stroke-width:2px
    class n_apigw,n_msk,n_redis shared
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_mbff,n_abff,n_core,n_earn,n_redm,n_camp,n_bridge service
    classDef storage fill:#26084720,stroke:#9271C6,stroke-width:2px
    class n_coredb,n_earndb,n_redmdb,n_campdb,n_s3 storage
```

### 3.2 Synchronous Path

REST / JDBC / OIDC only. No Kafka — see §3.3. Layout is layered top-down: personas → channels → edge → BFFs → core services → data tier; outbound sync targets sit to the side.

```mermaid
flowchart TB
    n_member(["Member"])
    n_operator(["BEP Operator"])
    n_mobile["Mobile Banking App"]
    n_bep["BEP"]
    n_apigw["AWS API Gateway"]
    n_kc["Authentication Service"]
    n_mbff["loyalty-mobile-bff"]
    n_abff["loyalty-admin-bff"]
    n_core["loyalty-core"]
    n_earn["loyalty-earning"]
    n_redm["loyalty-redemption"]
    n_camp["loyalty-campaign"]
    n_coredb[("core RDS")]
    n_earndb[("earning RDS")]
    n_redmdb[("redemption RDS")]
    n_campdb[("campaign RDS")]
    n_s3[("S3")]
    n_redis["ElastiCache Redis"]
    n_custsvc["Customer Service"]
    n_payhub["Payment Hub"]
    n_voucher["3rd-Party Voucher Provider"]
    n_member --> n_mobile
    n_operator --> n_bep
    n_mobile -->|"HTTPS · JWT"| n_apigw
    n_bep -->|"HTTPS · JWT"| n_apigw
    n_apigw -->|"OIDC · validates JWT"| n_kc
    n_apigw -->|"/api/loyalty/mobile/*"| n_mbff
    n_apigw -->|"/api/loyalty/admin/*"| n_abff
    n_mbff -->|"balance / tier / ledger"| n_core
    n_mbff -->|"browse / submit redemption"| n_redm
    n_mbff -->|"active campaigns"| n_camp
    n_mbff -.->|"Proposed read cache"| n_redis
    n_mbff -.->|"Proposed display enrichment"| n_custsvc
    n_bridge["loyalty-integration-bridge"] -->|"v2 identity lookup"| n_core
    n_mbff -->|"Customer identity"| n_kc
    n_abff -->|"Employee context"| n_kc
    n_core -->|"Approval evidence"| n_kc
    n_redm -->|"Account and cashback step-up"| n_kc
    n_abff -->|"Members, approvals and alerts"| n_core
    n_core -->|"Rule activation and receipt"| n_earn
    n_core -->|"Reward activation and receipt"| n_redm
    n_abff -->|"Rule drafts and dry runs"| n_earn
    n_abff -->|"Reward catalogue admin"| n_redm
    n_abff -->|"Campaign / Drawing admin"| n_camp
    n_earn -->|"Earn entries via Ledger API"| n_core
    n_redm -->|"reserve / commit / release"| n_core
    n_redm -->|"Sweepstakes Entry"| n_camp
    n_redm -->|"Cashback disbursement"| n_payhub
    n_redm -->|"voucher provisioning"| n_voucher
    n_redm -.->|"Proposed voucher storage"| n_s3
    n_core -->|"Verify coordinated WAIT"| n_engine["Rochallor Engine"]
    class n_engine service
    n_core --> n_coredb
    n_earn --> n_earndb
    n_redm --> n_redmdb
    n_camp --> n_campdb
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_mobile,n_bep,n_kc,n_custsvc,n_payhub,n_voucher external
    classDef shared fill:#00251B1E,stroke:#229D86,stroke-width:2px
    class n_apigw,n_redis shared
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_mbff,n_abff,n_core,n_earn,n_redm,n_camp,n_bridge service
    classDef storage fill:#26084720,stroke:#9271C6,stroke-width:2px
    class n_coredb,n_earndb,n_redmdb,n_campdb,n_s3 storage
```

### 3.3 Asynchronous Path

The diagram groups topics by purpose on one Kafka broker. The voucher partner enters over HTTPS. Bridge publishes the outcome for Redemption. For the exact topics and partition keys see the [event catalogue](../supporting-artifacts/event-catalogue.md).

```mermaid
flowchart TB
    n_adapter["Bank adapter<br/>Payments, deposits and closure"]
    n_voucher["Voucher provider"]
    n_ingress["Kafka · loyalty.ingress.*<br/>Five v1 topics and one v2 envelope"]
    n_bridge["loyalty-integration-bridge"]
    n_canonical["Kafka · canonical topics"]
    n_earn["loyalty-earning"]
    n_core["loyalty-core"]
    n_redm["loyalty-redemption"]
    n_camp["loyalty-campaign"]
    n_published["Kafka · domain events"]
    n_notif["Bank notification service<br/>(deployment integration)"]
    n_adapter --> n_ingress
    n_ingress --> n_bridge
    n_voucher -->|"signed webhook"| n_bridge
    n_bridge --> n_canonical
    n_canonical -->|"translated earn"| n_earn
    n_canonical -->|"closure, refund<br/>and fraud alerts"| n_core
    n_canonical -->|"voucher resume"| n_redm
    n_core -->|"rule decision via REST"| n_engine["Rochallor Engine"]
    n_redm -->|"voucher outcome via REST"| n_engine
    n_engine -.->|"SDK poll returns settlement job"| n_redm
    class n_engine service
    n_core -->|"cap release"| n_earn
    n_core -->|"reservation release"| n_redm
    n_earn -->|"award summary"| n_published
    n_core -->|"ledger, member,<br/>clawback"| n_published
    n_redm -->|"completed or failed"| n_published
    n_camp -->|"draw outcomes"| n_published
    n_published -.->|"selected events"| n_notif
    n_bridge -.- info1["Bridge reads translated earn events for<br/>velocity alerts. Rejected ingress goes to the<br/>original topic's DLQ."]
    n_notif -.- info2["Kafka boxes group topics on the same broker.<br/>Core sends both release signals over Kafka."]
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_adapter,n_voucher,n_notif external
    classDef shared fill:#00251B1E,stroke:#229D86,stroke-width:2px
    class n_ingress,n_canonical,n_published shared
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_bridge,n_earn,n_core,n_redm,n_camp service
```

---

## 4. Containers

### 4.1 Application Containers (7)

The seven services use Java 25 and Spring Boot 4. Compose creates four logical Loyalty databases on one PostgreSQL instance. Engine owns a separate instance. See the [Flyway inventory](../supporting-artifacts/data-catalogue.md)
for table ownership. Each BFF calls bank IAM only when configured.

| Container | Data owner | HTTP dependencies | Kafka role |
|---|---|---|---|
| `loyalty-mobile-bff` | — | Core, Redemption, Campaign and optional IAM | None |
| `loyalty-admin-bff` | — | Core, Earning, Redemption, Campaign and optional IAM | None |
| `loyalty-core` | Membership, Ledger, approvals and workflow cases | Earning and Redemption for activation, optional IAM and Rochallor Engine or a bank BPM gateway | Consumes lifecycle, reversals and alerts. Publishes member, ledger, clawback and cap release events. |
| `loyalty-earning` | Sources, policies, evidence, caps and grants | Core and optional private runner. Authorized sources post observations to Earning. | Consumes translated events and cap releases. Publishes earned points. |
| `loyalty-redemption` | Catalogue, inventory, order and settlement | Core, Campaign, bank payout, voucher provider, Rochallor Engine and optional IAM | Consumes voucher outcomes and Core releases. Publishes terminal results. |
| `loyalty-campaign` | Campaigns, drawings, entries and winners | None | Publishes drawing and winner outcomes. |
| `loyalty-integration-bridge` | — | Core for v2 identity lookup | Translates ingress, monitors velocity, publishes alerts and voucher outcomes. |

**Notes:**

- **Fraud.** Bridge detects the event. Core persists it for the affected programs. Admin serves authorized fraud operations.
- **No `loyalty-notification` container** — Loyalty publishes domain events; the Host Bank Platform's `notification-service` is the consumer that fans out to channels ([§6.6 of L1](level-1-system-context.md#66-outbound-notifications)).

### 4.2 Loyalty-Owned Data Containers

The following storage and shared infrastructure tables describe the bank deployment proposal.

| Container | Type | Owner service | Notes |
|---|---|---|---|
| **`loyalty-core RDS`** | PostgreSQL, Multi-AZ, primary + read-replica | `loyalty-core` | Hot path of the platform: Member, Point Ledger (append-only), Reservation Table, Point Cohort Projection, Tier Projection. |
| **`loyalty-earning RDS`** | PostgreSQL, Multi-AZ | `loyalty-earning` | Earn Source registry, Earning Rules (JSON DSL), Cap counters, Idempotency-key table. |
| **`loyalty-redemption RDS`** | PostgreSQL, Multi-AZ | `loyalty-redemption` | Reward catalogue, inventory, eligibility and order states (`RESERVED`, `FULFILLING`, `RECONCILING`, `COMMITTED`, `RELEASED`, `FAILED`). Core stores the hold separately. |
| **`loyalty-campaign RDS`** | PostgreSQL, Multi-AZ | `loyalty-campaign` | Campaign aggregate, Drawing schedule, Entry list, Winner selection record. |
| **`workflow-db`** | PostgreSQL 16 | `rochallor-engine` | Private workflow history, definitions and jobs. Include it in the recovery plan. |
| **S3** (target) | Object storage | Bank deployment | Proposed voucher storage and external archive of audit logs. Validate retention and immutability before rollout. |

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

External integrations from [L1 §5](level-1-system-context.md#5-external-systems) — now with the L2 mechanism made explicit. The "Touchpoint" column links back to the canonical register in [Enterprise architecture](../enterprise-architect.md) §8.

| System | Mechanism (L2) | Initiated by | Touchpoint |
|---|---|---|---|
| **Mobile Banking App** | REST/JSON via API Gateway → `loyalty-mobile-bff` | Mobile App | [T-09](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **BEP** | REST/JSON via API Gateway → `loyalty-admin-bff` | BEP | [T-10](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Payment Hub** | Card, payment and reversal ingress through the bank adapter. Redemption calls the payout adapter. | Bank and Loyalty | [T-01, T-02, T-03](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Core Banking Adapter** | Term deposit ingress | Bank adapter | [T-04](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Customer Service** | Customer closure through lifecycle ingress. The bank owns display enrichment. | Bank adapter | [T-05, T-06](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Authentication Service** | Customer and employee context, account ownership and decision proofs | Protected services | [T-07](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Notification service** | Subscribes to selected published events when integrated | Bank provider | [T-08](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **3rd-Party Voucher Provider** | (a) REST/JSON outbound from `loyalty-redemption` 3P-Voucher Adapter; (b) Webhook inbound to Bridge | (a) Loyalty; (b) Partner | [T-11](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |

---

## 6. Key Relationships

Each subsection names one end-to-end flow and walks the containers it traverses. Together they cover every edge on the diagram.

### 6.1 Edge & authentication

With bank IAM enabled, both BFFs send a bearer credential to the bank context service.
Mobile matches the external customer headers and program. Admin derives the employee,
roles and programs, then checks the owner of any resource addressed by ID. Unprotected
Compose uses test identities. A production gateway and transport controls remain bank responsibilities.

### 6.2 Member surface — `loyalty-mobile-bff`

Protected v2 supports opt-in, opt-out, balance, transactions, eligible rewards, order
submission and polling. Mobile reads Core directly, without a Redis cache. Users confirm
a reward revision before redeeming. Redemption verifies account ownership and step-up
for protected cashback. Dedicated tier and campaign reads are compatibility routes.

### 6.3 Admin surface — `loyalty-admin-bff`

The Admin BFF is the sole sync entry point for BEP. It fans out to all four core services because each admin screen targets a distinct context:

- **Policy Studio** calls Earning for rules, previews, decisions and module grants. Core owns program configuration, approvals, expiry conversions and optional rule workflow routing.
- **Reward catalogue authoring** → `loyalty-redemption`.
- **Campaign / Drawing authoring** → `loyalty-campaign`.
- **Approvals.** Core persists requests and applies adjustments or coordinates activation. The BFF checks role and program scope.

### 6.4 Earning flow (async)

The bank adapter publishes versioned ingress. Bridge validates and translates it. For bank profiles Earning freezes eligible memberships at the transaction time and prepares the grants for each program. Core records a receipt even for a zero award. Earning publishes a summary on the first nonempty final acknowledgement for a Program. Core publishes individual ledger movements. A refund can arrive before a receipt and resume when the original target is recorded.

### 6.5 Redemption flow and bank settlement

Mobile resolves the customer and program. Redemption persists the order and requests a Core hold.

1. Reserve an ordinary `HELD` hold or a protected `RECONCILING` hold for cashback.
2. The Saga dispatches to the Fulfillment Adapter for the Reward Type:
   - **Cashback.** Verify account and step-up in protected mode. Send a single bank order. Look up the original order if its outcome is uncertain.
   - **Third-party voucher.** Bridge verifies the callback. Redemption stores the outcome and signals Engine. The SDK worker commits or releases a verified reservation. A late delivery after release needs separate review.
   - **Bill-payment voucher.** The lab adapter returns a deterministic synthetic reference. PDF storage and notification delivery require separate bank integrations.
   - **Sweepstakes** → `loyalty-redemption` → `loyalty-campaign` to record the Drawing Entry (T-13).
3. Commit on success or release on confirmed failure. An uncertain bank transfer remains protected beyond TTL.
4. Stage `loyalty.redemption.completed.v1` or `loyalty.redemption.failed.v1` at terminal settlement.

### 6.6 Member lifecycle

The bank maps a customer closure to lifecycle ingress. Bridge translates the event to `loyalty.member.lifecycle.v1` and Core processes it against the customer’s memberships.

### 6.7 Outbound notifications

The bank supplies notification delivery. Subscribe only to implemented topics in the [event catalogue](../supporting-artifacts/event-catalogue.md).

### 6.8 Velocity-anomaly / fraud

Bridge monitors `loyalty.earn.translated.v1` and publishes `loyalty.fraud.alert.v1`. Core deduplicates by event and member. Admin reads the projection over REST with a required program filter in IAM mode.

---

## 7. Cross-References

- **L1 view this decomposes:** [`level-1-system-context.md`](level-1-system-context.md)
- **Roadmap entry:** [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.2 — this file is the §10.2 deliverable
- **Component view (next level):** [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.3 — one L3 diagram per high-complexity service (`loyalty-core`, `loyalty-earning`, `loyalty-redemption`, `loyalty-campaign`, `loyalty-integration-bridge`)
- **Touchpoint register:** [`docs/enterprise-architect.md`](../enterprise-architect.md) §8 — T-01…T-13
- **Tech stack & deployment topology:** [`docs/enterprise-architect.md`](../enterprise-architect.md) §6.1 / §6.2
- **Bounded Context Map (DDD):** [`docs/enterprise-architect.md`](../enterprise-architect.md) §4.2.1
