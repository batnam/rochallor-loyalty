# Rochallor Loyalty Platform — C4 Level 1 — System Context

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference design and lab implementation |
| Last updated | 2026-12-20 |
| Author | Nam Vu |
| Companion doc | [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.1 |
| Glossary | [`CONTEXT.md`](../domain-context.md) |

---

## 1. Purpose & Scope

> **Implemented lab behavior.** Each lab deployment serves one bank. Profiles A, B and C exercise VND, USD and THB, respectively. The integration boundary is a versioned ingress contract and a bank adapter. Bank services, IAM, partner systems, cloud commitments and availability figures in this view are target dependencies. The lab uses simulators. See the [deployment profiles](../deployments/README.md) and [API catalogue](../supporting-artifacts/api-catalogue.md).

The [extension lab](../supporting-artifacts/extension-lab.md) adds two optional dependencies.
A bank supplies a versioned card classifier that Earning runs in isolation. Core can
link a rule proposal to Rochallor or a compatible bank BPM. The checker still decides in BEP.
The lab uses a real Rochallor REST endpoint and a simulated alternate BPM. Neither
provider authorizes customer payments.

This document is the **C4 Level 1 — System Context** view of the Rochallor Loyalty Platform. Its single job is to answer:

> **Who and what does the Rochallor Loyalty Platform interact with at the system boundary, and to what business end?**

It draws **one** system in focus — the Rochallor Loyalty Platform — and shows every Person and external System it exchanges value with. It is descriptive (what the system context is), not argumentative (why the architecture is shaped that way) — rationale lives in [`docs/enterprise-architect.md`](../enterprise-architect.md).

**In scope:**

- Business actors (humans interacting with the platform via one of the bank's UIs).
- External systems the platform produces data for, consumes data from, or calls.
- Ownership boundaries: which systems the Host Bank owns vs. which sit outside the enterprise.
- Business intent of each relationship.

**Out of scope (deliberately):**

- Internal decomposition of the Rochallor Loyalty Platform into services, BFFs, or data stores — that is [C4 Level 2](level-2-containers.md).
- Infrastructure: Kafka / shared MSK, AWS API Gateway, Redis, RDS instances. L1 is application-design; mechanism is L2.
- Wire formats, topic names, REST verbs, schema versions — those appear in the OpenAPI / AsyncAPI catalogues (per [Enterprise architecture](../enterprise-architect.md) §10.4).
- Operational personas (SRE, Engineering) — they operate *on* the platform, not *with* it.

---

## 2. Reading the Diagram

This Mermaid diagram uses C4 system boundaries and directed relationships.

| Shape | Meaning |
|---|---|
| Rounded box | A human actor — customer or bank employee. |
| BEP Operators group | A logical grouping of related personas (shared access path / shared mandate). |
| Blue outline | **The system in focus** — the Rochallor Loyalty Platform. |
| Grey outline | An external system Loyalty integrates with. |
| Host Bank group | The bank controls the systems inside this boundary. The external voucher provider connects across it. See [bank profiles](../deployments/README.md). |
| Solid arrow with label | A directional relationship. The label describes the **business intent** of the interaction, not the transport mechanism. |

**Bidirectional flows** (e.g. Loyalty ↔ 3rd-Party Voucher Provider) are drawn as **two separate directed arrows** with distinct verbs, because direction encodes who initiates the interaction. The platform calling out is a different business event from the partner calling back.

---

## 3. The Diagram

Rochallor Engine runs inside the Loyalty deployment. It coordinates rule waits and
third-party voucher settlement. The [container view](level-2-containers.md) shows its
network and database. A bank BPM gateway can handle selected rule routes instead.
Customers and checkers use the existing bank channels.

```mermaid
flowchart TB
    n_member(["Member"])
    subgraph section1["BEP Operators"]
        n_progMgr(["Program Manager"])
        n_campMgr(["Campaign Manager"])
        n_csMaker(["CS Maker"])
        n_csChecker(["CS Checker"])
        n_fraudOps(["Fraud Ops"])
    end
    subgraph section2["Host Bank"]
        n_loyalty["Rochallor Loyalty Platform<br/>[Software System — IN FOCUS]"]
        n_mobile["Mobile Banking App"]
        n_bep["BEP<br/>(Bank Employee Portal)"]
        n_payhub["Payment Hub"]
        n_t24["Core Banking Adapter"]
        n_custsvc["Customer Service"]
        n_keycloak["Authentication Service"]
        n_notif["notification-service"]
    end
    n_voucher["3rd-Party Voucher Provider"]
    n_member -->|"Views balance, redeems points"| n_mobile
    n_progMgr -->|"Manages Programs, Rules,<br/>Rewards, Tiers"| n_bep
    n_campMgr -->|"Manages Campaigns & Drawings"| n_bep
    n_csMaker -->|"Submits manual adjustments"| n_bep
    n_csChecker -->|"Approves manual adjustments"| n_bep
    n_fraudOps -->|"Reviews scoped fraud alerts"| n_bep
    n_mobile -->|"Reads member state,<br/>submits redemptions"| n_loyalty
    n_bep -->|"Administers Programs<br/>& operations"| n_loyalty
    n_payhub -->|"Notifies of card spend<br/>& reversals"| n_loyalty
    n_t24 -->|"Reports term deposit openings"| n_loyalty
    n_custsvc -->|"Reports customer closure"| n_loyalty
    n_loyalty -->|"Fulfils cashback<br/>to Customer CASA"| n_payhub
    n_loyalty -->|"Publishes loyalty events<br/>for member notifications"| n_notif
    n_loyalty -->|"Verifies identity and access<br/>and protected cashback proof"| n_keycloak
    n_loyalty -->|"Provisions vouchers for<br/>partner-fulfilled rewards"| n_voucher
    n_voucher -->|"Reports fulfilment completion"| n_loyalty
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_loyalty service
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_mobile,n_bep,n_payhub,n_t24,n_custsvc,n_keycloak,n_notif,n_voucher external
```

---

## 4. Actors

The Member uses the mobile app. Bank employees use BEP. These business roles describe the bank design. The [operator guide](../guides/operator.md) lists available operations. Programs and tiers are provisioned through Core migrations.

| Persona | Goal | Primary surface | Glossary cross-ref |
|---|---|---|---|
| **Member** | Earn points on bank activity; check balance and tier progress; redeem points for rewards. | Mobile Banking App | [Member](../domain-context.md#language) |
| **Program Manager** | Configure Programs, Earning Rules, Reward catalogue, Tier ladder. | BEP | [Program](../domain-context.md#language), [Earning Rule](../domain-context.md#language) |
| **Campaign Manager** | Author Campaigns and time-bounded Drawings. | BEP | [Drawing](../domain-context.md#language) |
| **CS Maker** | Initiate manual Point adjustments for customer-service cases. | BEP | [Maker-Checker](../domain-context.md#language), [Manual Adjustment](../domain-context.md#language) |
| **CS Checker** | Approve/reject manual adjustments under the 4-eyes workflow. | BEP | [Maker-Checker](../domain-context.md#language) |
| **Fraud Ops** | Review alerts for authorized Programs and escalate to the bank. | BEP | — |

**Personas deliberately not shown:**

- **"Customer"** as a separate person — per [`CONTEXT.md`](../domain-context.md), a Customer is a prerequisite identity owned by the Host Bank Platform; a human interacts with the Loyalty platform *as a Member*, not as a Customer. Showing both would imply two distinct interaction paths where only one exists.
- **Loyalty SRE / Engineer** — operates the platform; doesn't interact with it as a business actor.
- **3rd-Party Voucher Partner Operator** — the partner's humans don't touch Loyalty; their system does.

---

## 5. External Systems

Eight external systems — seven inside the Host Bank boundary, one outside.

| System | Owner team | Reuse vs. Owned | Touchpoint(s) |
|---|---|---|---|
| **Mobile Banking App** | Mobile Banking team | Reused | [T-09](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **BEP (Bank Employee Portal)** | BEP team | Reused | [T-10](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Payment Hub** | Payment Hub team | Reused | [T-01, T-02, T-03](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Core Banking Adapter** | Core Banking team | Reused | [T-04](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Customer Service** | Customer Service team | Reused | [T-05, T-06](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **Authentication Service** | Host Bank Platform team | Reused | [T-07](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **`notification-service`** | Notification team | Reused | [T-08](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |
| **3rd-Party Voucher Provider** | External partner | External — outside the Host Bank | [T-11](../enterprise-architect.md#8-touchpoints-with-banks-ecosystem) |

**Not drawn at L1** (and why):

- **Shared MSK / Kafka cluster** — transport, not a system; it surfaces at L2 as a Container.
- **AWS API Gateway** — infrastructure boundary; appears at L2 between the Mobile Banking App / BEP and the Loyalty BFFs.
- **T-13 Sweepstakes entry** is internal. Redemption submits an entry to Campaign. The current build stops at winner selection and publication.

---

## 6. Key Relationships

Each paragraph below names a business workflow and points to the arrows in the diagram that participate in it. Together they cover all 16 edges.

### 6.1 Earning loop

Bank adapters publish the [Loyalty ingress contract](../asyncapi/INGRESS-CONTRACT.md). Bridge validates the channel, resolves external identities through Core for v2 and emits customer-scoped events. Earning determines program targets at purchase time in bank profiles.

### 6.2 Redemption loops

A Member submits a redemption via the app (**Member → Mobile Banking App → Loyalty**). Loyalty's two-phase redemption flow dispatches to the right Fulfillment Adapter based on Reward Type:

- **Cashback** → Loyalty calls Payment Hub's disbursement API (**Loyalty → Payment Hub**), crediting the Member's CASA.
- **3rd-party voucher** → Loyalty calls the partner (**Loyalty → 3rd-Party Voucher Provider**) and the partner reports completion via webhook (**3rd-Party Voucher Provider → Loyalty**). This is the only flow crossing the Host Bank's enterprise boundary.
- In protected deployments Redemption verifies step-up for every cashback request, including account ownership and quoted reward terms.

### 6.3 Administration via BEP

Operators reach Admin BFF through BEP. The working [Policy Studio](../dsl/business-policies.md) supports standalone and embedded access. Program provisioning and tier changes require migrations. Other portal sketches describe the proposed bank UI.

### 6.4 Customer-facing reads & lifecycle

Protected Mobile exposes membership opt-in and opt-out, balance, history, eligible rewards, redemption and status. Dedicated tier and drawing reads belong to the local compatibility API.

### 6.5 Identity & auth

Both protected BFFs verify bearer credentials with bank IAM. Core checks decision proofs and Redemption checks cashback step-up. The lab uses synthetic sessions and a local IAM provider.

### 6.6 Outbound notifications

The bank owns customer notifications. The [event catalogue](../supporting-artifacts/event-catalogue.md) distinguishes published events from proposed notification channels.

---

## 7. Cross-References

- **Roadmap & context:** [`docs/enterprise-architect.md`](../enterprise-architect.md) §10.1 — this file is the §10.1 deliverable.
- **Touchpoint catalogue:** [`docs/enterprise-architect.md`](../enterprise-architect.md) §8 — the bank interface register.
- **Glossary:** [`CONTEXT.md`](../domain-context.md) — canonical definitions for *Member*, *Program*, *Point Ledger*, *Reward*, *Maker-Checker*, etc.
- **Next levels**
  - [`level-2-containers.md`](level-2-containers.md) — C4 Level 2 Container Diagram.
  - [Service component index](../architecture.md#2-ownership-and-persistence) — C4 Level 3 for all seven services.
