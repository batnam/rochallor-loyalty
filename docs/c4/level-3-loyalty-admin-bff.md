# Rochallor Loyalty Platform — C4 Level 3 — Component — `loyalty-admin-bff`

| Field | Value |
|---|---|
| Platform version | 1.0.0 |
| Status | Reference design and lab implementation |
| Last updated | 2026-12-20 |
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

> **What components live inside `loyalty-admin-bff`, how are employee identity and Loyalty roles derived and enforced, and how does the BFF aggregate four backend services into the Bank Employee Portal (BEP) contract?**

It zooms inside the single `loyalty-admin-bff` rectangle drawn at [L2 §3.1](level-2-containers.md#31-static-topology). The service is an **aggregation-only** edge: it owns **no datastore** and produces/consumes **no Kafka**. Beyond the BFF concerns shared with the mobile edge, it adds two things: **per-operation role gating** and **`X-Actor` propagation** so each owning service's hash-chained audit records who acted.

> **Note on the L3 set.** Earlier drafts deliberately omitted an L3 for the BFFs. Now that the admin BFF is implemented with a role-gating identity seam, per-tag controllers, six per-upstream ACL clients, and an upstream-error translator, an L3 component view earns its place.

**In scope:**

- The application-level components inside `loyalty-admin-bff`.
- Verified bank context and program scope, role checks and the local `userId` and `roles` fixture.
- The six Anti-Corruption clients and the four upstream services they front.
- The approval lifecycle (raise → BEP decides → apply-on-confirm in core) and the upstream activation gate.

**Out of scope (deliberately):**

- The internals of the four upstream services — those are their own L3 views.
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

- An **Anti-Corruption client** is the BFF's only point of contact with one upstream service.
- There is **no data tier**. The approval-request store lives in `loyalty-core`; the BFF forwards.

---

## 3. The Diagrams

The static view shows the reference topology. See the [service guide](../services/loyalty-admin-bff.md) and the component inventory in §4 for the current implementation.


### 3.1 Static Topology

```mermaid
flowchart TB
    n_bep["Bank Employee Portal"]
    n_gw["Bank gateway"]
    n_iam["Bank IAM"]
    n_core["loyalty-core"]
    n_earn["loyalty-earning"]
    n_redm["loyalty-redemption"]
    n_camp["loyalty-campaign"]
    subgraph section1["loyalty-admin-bff"]
        subgraph section2["Edge / Identity"]
            n_res["Employee Identity Resolver<br/>(bank context or local fixture)"]
            n_gate["Role Gate<br/>(requireAnyRole)"]
            n_prob["Problem Advice<br/>(RFC-7807)"]
        end
        subgraph section3["API Layer"]
            n_mctl["Member Controller"]
            n_actl["Approval Controller"]
            n_ectl["Rules, policies and modules"]
            n_extctl["Workflows and<br/>expiry conversions"]
            n_wctl["Reward Controller"]
            n_cctl["Campaign Controller"]
            n_fctl["Fraud Controller"]
        end
        subgraph section4["Anti-Corruption Clients"]
            n_mcl["Member Client"]
            n_acl["Approval Client"]
            n_ecl["Earning Client"]
            n_wcl["Reward Client"]
            n_ccl["Campaign Client"]
            n_fcl["Fraud Client"]
            n_err["Upstream Error Handler"]
        end
    end
    n_bep -->|"Policy Studio or API call"| n_gw
    n_gw -->|"employee bearer"| n_res
    n_res -->|"verified context"| n_iam
    n_res -->|"Employee, roles and programs"| n_gate
    n_gate --> n_mctl
    n_gate --> n_actl
    n_gate --> n_extctl
    n_extctl -->|"scoped operations"| n_core
    n_gate --> n_ectl
    n_gate --> n_wctl
    n_gate --> n_cctl
    n_gate --> n_fctl
    n_mctl --> n_mcl
    n_actl --> n_acl
    n_ectl --> n_ecl
    n_wctl --> n_wcl
    n_cctl --> n_ccl
    n_fctl --> n_fcl
    n_mcl -->|"members / ledger"| n_core
    n_acl -->|"approval-requests (store +<br/>confirm)"| n_core
    n_ecl -->|"sources, rules and policy APIs"| n_earn
    n_ectl -->|"scoped modules"| n_earn
    n_wcl -->|"reward-types / rewards"| n_redm
    n_ccl -->|"campaigns / drawings / winners"| n_camp
    n_fcl -->|"fraud alerts by program"| n_core
    n_mcl -.-> n_err
    n_acl -.-> n_err
    n_ecl -.-> n_err
    n_wcl -.-> n_err
    n_ccl -.-> n_err
    n_fcl -.-> n_err
    n_err -.->|"translated status + code"| n_prob
    n_prob -->|"RFC-7807 Problem"| n_bep
    n_err -.- info5["No data tier, no Kafka. Approval store lives<br/>in loyalty-core."]
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_bep,n_gw,n_iam,n_core,n_earn,n_redm,n_camp external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_res,n_gate,n_prob,n_mctl,n_actl,n_ectl,n_extctl,n_wctl,n_cctl,n_fctl,n_mcl,n_acl,n_ecl,n_wcl,n_ccl,n_fcl,n_err service
```

### 3.2 Role-Gated Request

Resolve the actor from IAM in a protected deployment. Check the role and resource program before contacting the owning service. An unverified actor cannot select privileges through query parameters.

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

**Why this design:**

- **Role and program checks.** Resolve a target’s program on routes addressed by resource ID. Reject unauthorized programs before a write.
- **Role grants.** A role which permits an action still needs access to the target program.
- **Audit.** Forward the verified actor identity to the owning service.
- **Compatibility.** Query identity is restricted to the fixture without IAM.

### 3.3 Approval Lifecycle

A request to activate a draft rule or reward returns HTTP 202 and a pending request. A separate checker confirms or rejects the request. Core records the decision evidence and coordinates activation with the owning service. A manual adjustment posts locally in Core.

```mermaid
sequenceDiagram
    actor Maker as Maker
    participant Admin as Admin
    participant Core as Core
    participant IAM as Bank IAM
    actor Checker as Checker
    participant Owner as Draft owner
    Maker->>Admin: Request draft activation
    Admin->>Core: Maker, target, optional submission key and revision
    Core->>Owner: Read draft, program and revision
    Core->>Core: Store PENDING and any workflow link atomically
    Core-->>Admin: Request ID
    Admin-->>Maker: 202 pending
    Checker->>Admin: Decision and bank proof
    Admin->>Core: Verify program and checker role
    Core->>Core: Reject self-approval or changed revision
    opt COORDINATE on first decision
        Core->>Core: Require verified WAIT at pinned provider
    end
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
| 17 | **Policy Controller** | Simulation, decisions, dependencies and shared fact upgrades | — | — | Policy Studio |
| 18 | **Expiry Conversion Controller** | Cohort proposals and impact | — | — | Program manager |
| 19 | **Module Controller** | Earning package review, grant and catalogue | — | — | Scoped manager, checker, administrator or catalogue reader |
| 20 | **Workflow Controller** | Core program routes and case inspection | — | — | Scoped administrator or reviewer |

Policy Studio serves static assets at `/policy-studio/index.html`. It retains an
unanswered rule submission key in tab session storage and discards stale responses
after changing programs. The BFF forwards the key and reviewed version to Core.
See the [operator guide](../USER-GUIDE.md#65-activate-approval-gated-or-archive).

All components are **stateless**; none owns a table or a topic.

---

## 5. No Data Tier

`loyalty-admin-bff` owns **no database and no Kafka topic**:

- **The approval-request store lives in `loyalty-core`** — the BFF forwards raise/list/confirm. This keeps the BFF stateless and puts the apply-on-confirm ledger write next to the ledger.
- **Audit trails live in the owning services** — each backend hash-chains its own BEP-originated writes, attributed by the forwarded actor identity.
- **Fraud alerts.** Bridge detects a spike and publishes the event. Core stores its per-member projection and serves scoped reads.

---

## 6. External Edges Re-exposed from L2

| Direction | Counterparty | Mechanism | Triggers which component |
|---|---|---|---|
| Sync inbound | Employee portal | REST/JSON and employee bearer in bank mode | Identity resolver and program checks |
| Sync inbound | Authorized checker | Decision and bank approval proof | Approval Controller (`confirm`) |
| Sync outbound | `loyalty-core` | REST/JSON via mTLS | Member, approval, fraud, expiry conversion and workflow calls |
| Sync outbound | `loyalty-earning` | REST/JSON via mTLS | Rules, policies and module calls |
| Sync outbound | `loyalty-redemption` | REST/JSON via mTLS | Reward Client |
| Sync outbound | `loyalty-campaign` | REST/JSON via mTLS | Campaign Client |
| Sync outbound | Bank IAM | `POST /context` | `BankAccess` in protected mode |

---

## 7. Invariants & Cross-References

- **Aggregation.** Core persists approvals and fraud alerts. The owning services retain their audit events.
- **Access.** Derive roles and program grants from verified identity. Fraud operations require an explicit program.
- **Approval.** Reuse the same checker and evidence to recover an interrupted activation. Only a public `approval-<id>` reference is exposed.
- **Operator identity.** Use `X-Actor-Id` for Core and Earning and `X-Actor` for Campaign and Redemption.
- **Upstream errors are translated, not leaked** — same status + RFC-7807 `code` (e.g. `MISSING_APPROVAL`, `DSL_INVALID`, `CAP_EXCEEDED`).

**Bank rollout.** Connect production IAM and approval verification, isolate internal services and configure authenticated transport.

> The BFF never consumes Kafka. Core handles confirmation and provides the approval queue and fraud alert read model.

This is the last of the C4 Level 3 component views. See [`docs/enterprise-architect.md` §10.3](../enterprise-architect.md#103-c4-level-3-component-diagrams-delivered) for the index.

---

*End of document.*
