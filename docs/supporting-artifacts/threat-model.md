# Rochallor Loyalty Platform — Threat Model (STRIDE)

**Workflow trust boundary.** [Rochallor Engine](../guides/workflow-engine.md) accepts definition changes, signals and polling on a private network. The local listener does not validate `X-Service-Key`. Restrict access with bank authentication and separate publisher, worker and relay privileges. Preserve versioned JSON and database history for investigation. A forged signal cannot substitute for Core approval or Redemption's matching instance and outcome checks. Denied or delayed jobs still require monitoring, especially near hold expiry. Keep provider codes, account details and approval proofs outside workflow variables.

**Implementation boundary.** The threat diagram shows the target bank environment. The [lab](../deployments/README.md) uses synthetic IAM only in protected runs. Its default stack trusts fixtures. Do not expose local ports, internal APIs, debug controls or secret material to other networks. Production IAM, service authentication, access policies, certificates, archive controls and incident response require bank validation.


> **Artifact §10.4** of [`enterprise-architect.md`](../enterprise-architect.md#104-supporting-artifacts).
> STRIDE analysis of the platform with a deliberate focus on the **points-fraud surface** (Points are money-equivalent value; the bank funds them from interchange/float under a zero-fee model — [R5](../enterprise-architect.md#9-risks-cross-team-dependencies)). Builds on the Security Reference Architecture ([§7.1](../enterprise-architect.md#71-security-reference-architecture)) and Fraud & Audit ([§7.4](../enterprise-architect.md#74-fraud-audit)).

---

## 1. Method, scope & assumptions

**Method.** STRIDE (Spoofing, Tampering, Repudiation, Information disclosure, Denial of service, Elevation of privilege), applied **per trust-boundary-crossing interaction** for the decomposition (§3–§5) and consolidated into a **threat register** (§6). A dedicated **points-fraud deep dive** (§7) covers the abuse cases §11.4 calls out.

**In scope:** the 7 Loyalty services, the four application databases, Rochallor Engine and its private database, the `loyalty.*` MSK topics, the two BFF edge APIs, the partner voucher webhook, and the integration seams to Host Bank Platform systems.

**Out of scope (trusted upstream, but their seams are in scope):** internals of API Gateway, Authentication Service, Payment Hub, Core Banking Adapter, Customer Service, `notification-service`. Their *contracts and ingress points* are analysed; their internal security is owned by the Host Bank Platform.

**Baseline assumptions (from §7.1 / principles P1–P10):**
- TLS 1.3 in transit; service-to-service **mTLS** inside the EKS mesh; RDS **KMS** encryption at rest.
- **Sensitive references.** Minimize identity and account data. Restrict access to external ID mappings, account references, transaction facts and provider evidence. Exclude PAN from ingress. The bank assesses compliance scope.
- Point Ledger is **append-only source of truth** (P5); balances are projections.
- **Decision authority.** BEP supplies independent approval evidence. Core verifies the decision in protected mode. A coordinator can only track the workflow.

**Risk rating** = Likelihood × Impact. Because Points are money-equivalent, integrity/EoP threats on the earn/redeem/adjust paths skew **High/Critical** even at modest likelihood.

---

## 2. Assets (what we protect), ranked

| # | Asset | Why it matters | Primary STRIDE exposure |
|---|---|---|---|
| A1 | **Point Ledger integrity** (`balance = Σ deltas`) | The money. Inflation = direct loss; corruption = unrecoverable liability | Tampering, Elevation of privilege |
| A2 | **Member balances / projections** | Customer-visible value; drift = trust + accounting loss | Tampering, Repudiation |
| A3 | **Earning Rules + Reward configs** | A tampered rule silently double-credits *every* Member | Tampering, EoP |
| A4 | **Approval integrity** | BEP-delegated approval is the control against insider point issuance | EoP, Repudiation |
| A5 | **Audit trails** (ledger, per-service audit log, winner records) | Must be tamper-evident for ≥7yr / indefinite | Tampering, Repudiation |
| A6 | **Earn/redeem availability** | Tier-2 (P9); fraud detection is degraded-availability | Denial of service |
| A7 | **Identity, order and account references** | Link customer activity across the bank, Loyalty and providers | Information disclosure |

---

## 3. Trust boundaries & data-flow diagram


```mermaid
flowchart TB
    n_App["Bank app<br/>Customer"]
    n_BEP["BEP and Policy Studio<br/>Employee"]
    subgraph section1["TB1 — Edge"]
        n_GW["Gateway<br/>Authentication and rate limits"]
    end
    subgraph section2["TB2 — Private service network"]
        n_BFF["Mobile and Admin BFFs<br/>Actor, program and ownership"]
        n_Domain["Core, Earning, Redemption and Campaign<br/>Domain checks and outbox"]
        n_Bridge["Integration Bridge<br/>Ingress validation and webhook"]
    end
    subgraph section3["TB3 — Restricted data"]
        n_DB["Four service databases<br/>Owner-only writes"]
    end
    subgraph section4["TB4 — Kafka ACLs"]
        n_Kafka["Ingress, canonical topics,<br/>domain events and DLQs"]
    end
    subgraph section5["TB5 — Bank services"]
        n_API["IAM, decision and payout APIs"]
        n_Adapter["Bank adapter"]
    end
    subgraph section6["TB6 — External partner"]
        n_Partner["Voucher provider"]
    end
    subgraph workflow["TB7 — Private workflow network"]
        Publisher["Definition publisher"] --> Engine["Rochallor Engine"]
        Engine --> EngineDB[("Engine PostgreSQL")]
    end
    n_Domain -->|"Core and Redemption · authenticated calls"| Engine
    n_App -->|"customer bearer"| n_GW
    n_BEP -->|"employee bearer"| n_GW
    n_GW -->|"scoped requests"| n_BFF
    n_BFF -->|"internal REST"| n_Domain
    n_BFF -.->|"identity context"| n_API
    n_Domain -.->|"proofs and payout"| n_API
    n_Domain --> n_DB
    n_Domain <-->|"domain events"| n_Kafka
    n_Adapter -->|"ingress"| n_Kafka
    n_Bridge <-->|"validate and translate"| n_Kafka
    n_Bridge -->|"v2 identity lookup"| n_Domain
    n_Domain -.->|"provision"| n_Partner
    n_Partner -->|"signed webhook"| n_Bridge
    classDef external fill:#181E281C,stroke:#8491A2,stroke-width:2px
    class n_GW,n_Kafka,n_API,n_Adapter,n_Partner external
    classDef service fill:#00164022,stroke:#2684CA,stroke-width:2px
    class n_BFF,n_Domain,n_Bridge service
```

**Trust boundaries:**

| TB | Boundary | Crossing controls |
|---|---|---|
| **TB1** | Internet → Edge | WAF, API Gateway, OAuth2/JWT validation, rate limiting, request logging |
| **TB2** | Edge → Loyalty services | mTLS mesh; BFF authZ; per-service identity |
| **TB3** | Service → its RDS | KMS at rest; no cross-service DB access (P3); single-writer (P5) |
| **TB4** | Service ↔ MSK | Topic ACLs, scoped producer identity and stream-specific replay checks |
| **TB5** | Loyalty ↔ Host Bank Platform systems | Bank adapter validates native mappings and emits versioned Loyalty ingress |
| **TB6** | Partner webhook → Bridge | HMAC and timestamp validation, HTTP rejection for invalid requests |
| **TB7** | Core, Redemption and publisher → Engine | Private connectivity, authenticated identities, separate privileges and matching local evidence for each job |

---

## 4. Entry points (attack surface)

| EP | Entry point | Trust boundary | Authn |
|---|---|---|---|
| EP1 | Mobile BFF | TB1→TB2 | Bank context, exact identity headers, program membership and status ownership |
| EP2 | Admin BFF | TB1→TB2 | Bank employee context, roles and program grants |
| EP3 | Card, payment and reversal ingress | TB5→TB4→Bridge | Bank adapter ACL, stable source ID and original reversal reference |
| EP4 | Term-deposit ingress | TB5→TB4→Bridge | Bank adapter ACL and settlement evidence |
| EP5 | Customer lifecycle ingress | TB5→TB4→Bridge | Bank adapter ACL and identity mapping for v2 |
| EP6 | Partner voucher webhook | TB6→Bridge | HMAC signature |
| EP7 | Internal REST | Within TB2 | Enforce private routing and authenticated transport in the target deployment |
| EP8 | Program-lifecycle migration | out-of-band (PR + deploy) | GitLab review + Platform team + Legal sign-off |

---

## 5. STRIDE per element (summary)

| Element | S | T | R | I | D | E |
|---|---|---|---|---|---|---|
| **Mobile BFF** (EP1) | Bank IAM | Header matching and idempotency | Ledger trail | Scoped member | Rate limits planned | Step-up for protected cashback |
| **Admin BFF** (EP2) | Bank IAM | Independent decision proof | Actor and public reference | Program scope | Rate limits planned | Role and program checks |
| **Integration Bridge** (EP3–6) | topic ACL / HMAC | schema-validate→DLQ, pure translators | — | — | DLQ, idempotent producer, velocity degraded | ACL: consume-only on external topics |
| **loyalty-core / Ledger** (A1) | mTLS | append-only + immutability trigger, `UNIQUE(source_ref,entry_type)` | immutable ledger | restrict balance reads | advisory-lock expiry | single-writer (P5) |
| **loyalty-earning** (A3) | mTLS | DSL schema-validation, caps | rule audit log | — | consumer-lag alert | no Drools/Groovy |
| **RDS** (TB3) | mTLS/creds | KMS, ledger immutability | — | encryption at rest and limited access | Multi-AZ, PITR | per-service creds; no cross-join |
| **MSK** (TB4) | topic ACL | versioned ingress validation | — | TLS | partitioning, retention | per-tenant ACL (R6) |

---

## 6. Threat register

Likelihood/Impact/Risk ∈ {L, M, H, C}. "Control" cites the existing mitigation; "Residual" is risk *after* the control.

| ID | STRIDE | Threat | Element | Existing control | Residual | Recommendation |
|---|---|---|---|---|---|---|
| **T-01** | Spoofing | A customer accesses another member’s order | EP1 | Match the verified external identity and program, then check ownership | L | Verify the bank’s issuer and expiry settings during onboarding |
| **T-02** | Tampering | Replay creates extra awards | EP3 / A1 | Source comparison, frozen target set, pending delivery and ledger receipts | L | Alert on conflicting reuse of an event ID |
| **T-03** | Tampering | Forged settled transaction | EP3 / A1 | Bank adapter identity and scoped topic grants, caps and velocity signal | L | Verify isolation against the actual bank broker before rollout (R6) |
| **T-04** | Tampering | A rule issues unintended points | A3 | Typed conditions, bounded evaluation, simulation, independent approval and version checks | M | Check module versions, program grants and applicable bank limits |
| **T-05** | Elevation | Compromised CS account raises an unauthorized adjustment | EP2 / A4 | Separate actors, scoped roles, verified decision in IAM mode | M | Review unusual operator activity and bank limits |
| **T-06** | Elevation | Approver self-approves via two accounts (collusion) | EP2 / A4 | BEP Job Roles + segregation-of-duties in its Approval Workflow | M | SoD review; anomaly detection on approver pairing frequency (in BEP) |
| **T-07** | Tampering | Direct UPDATE/DELETE of `point_ledger` to rewrite history | A1/A5 | **`trg_ledger_append_only`** rejects UPDATE/DELETE (validated); append-only (P5) | L | Restrict RDS write grants; alert on DDL/trigger changes |
| **T-08** | Tampering | Concurrent orders overspend points or stock | A1 | Core protects the hold. Redemption guards inventory in its own database and compensates failures. | L | Reconcile abandoned orders and test concurrent claims for the final unit |
| **T-09** | Spoofing | Forged or repeated voucher callback | EP6 | Verify the signed timestamp and exact request bytes. Reject invalid signatures with HTTP 401. Resume by provider reference. | M | Test secret rotation and reconcile late callbacks with the partner |
| **T-10** | Elevation | Reuse of a step-up proof for another cashback order | EP1 | Verify owner, account, customer, quote and single-order use in IAM mode | M | Test the bank provider’s revocation and expiry behavior |
| **T-11** | Tampering | Redemption before a delayed refund | A1 | Apply incremental reversals to original grants, block overspending | L | Monitor time to reconcile and investigate missing original transactions |
| **T-12** | Tampering | Sweepstakes winner selection manipulated | A5 | `SEEDED_RNG`/`WEIGHTED` draws are seed-replayable (`winner_record{seed_hex,winner_index}` + HMAC secret + frozen entry order/weights); `FIRST_N` is arrival-deterministic (no seed); `winner_record` immutable + tamper-evident | M | Protect/rotate the HMAC seed secret (KMS); publish verification procedure; separate seed custody from operators; freeze `WEIGHTED` weights at entry |
| **T-13** | Spoofing | Duplicate entries inflate win odds | CAMP | Idempotent entry requests and configured drawing and per-member limits | L | Check the configured budgets and replay the original entry key |
| **T-14** | Repudiation | Operator disputes an administrative change | A5 | Insert-only audit rows with previous and current hashes. Approval requests retain actors and decision references. | L | Validate independent archival and divergence detection with the bank (G1) |
| **T-15** | DoS | Earn-consumer flooded → lag, delayed credit | A6 | Consumer autoscale; lag alert >60s (§7.2); tier-2 degrade (P9) | M | Per-producer quota; DLQ backpressure; cap fan-out cost |
| **T-16** | DoS | Bridge restart loses the velocity window | A6 | In-memory velocity tracking, per-customer threshold and alert projection in Core | M | Measure the cold-start detection gap and assess durable recovery |
| **T-17** | Info disclosure | Sensitive information in traces or reports | A7 | Minimize ingress data, restrict evidence access and use synthetic identities in tests | L | Verify redaction and retention on the bank logging platform |
| **T-18** | Info disclosure | Cross-tenant topic read | TB4 | Restrict ingress, internal and dead-letter topics separately | M | Verify consumer and producer isolation in the target broker (R6) |
| **T-19** | Elevation | BEP creates a Program (mint a new currency) without authority | EP8 | **No BEP path** — Program create is a migration; Legal sign-off for `AUTO_ENROLL_*` | L | Keep migration-only; PR template enforces Legal gate |
| **T-20** | Tampering | Invalid Kafka input blocks processing | EP3–5 | Bridge sends rejected records to the input channel DLQ | L | Monitor growth and resolve the reason before replay |
| **T-21** | Tampering | Multi-Program broadcast abuse — one swipe earns excessively across N programs | A1/A3 | Per-Program independent caps; Source-Aggregate + Per-Member daily caps (§7.4) | M | Cross-program aggregate cost monitor (R5); cap tuning per program |
| **T-22** | Spoofing / elevation | Unauthorized activation or changed draft | EP2 | Independent checker, bound proof in protected mode, expected version and owner receipt | M | Verify production BEP integration and investigate `REVIEW` |
| **T-23** | Integrity | A lost payment response prompts a duplicate payout or premature release | A1 | Durable order ID, protected hold, status lookup and separate bank evidence | M | Reconcile the original order before closing a case |

---

## 7. Points-fraud deep dive

The earn → ledger → redeem → clawback lifecycle is the crown-jewel fraud surface. Walking it by phase:

**Earn.** Apply the bank’s enrollment interval at transaction time. Preserve the source ID, amount, currency, customer and timestamp. Reuse the original grants on retry. Profile changes cannot create eligibility for an already resolved source.

**Redeem.** Verify the customer, beneficiary account and exact reward quote. A lost bank response leaves the hold protected. A pending outcome is reconciled by the original bank order. A late voucher enters its own review process.

**Adjust.** Core enforces independent actors. The protected profile also checks bank evidence, then fingerprints it. An interrupted activation resumes from the original approval. Do not log the raw proof or use the public reference as a credential.

**Clawback.** Core associates each refund with original grants. Partial refunds apply the additional reversal only. A refund received before the earn waits for receipts. A no-target purchase produces no point debit.

**Sweepstakes.** Fairness is the asset. Seeded-RNG with an audit-replayable `winner_record` lets any winner be re-verified given the seed + HMAC secret (T-12); the control hinges on **seed-secret custody** (KMS, separated from operators). Entry inflation is bounded by idempotency keys and per-drawing entry caps (T-13).

**Insider / governance.** Minting a *new currency* (a Program) is deliberately outside BEP — it is a code-reviewed migration with a Legal gate for auto-enrollment models (T-19). This is the strongest control in the model: no runtime credential compromise can create a Program.

---

## 8. Gaps & recommendations (not yet covered by an existing control)

| # | Gap | Severity | Recommendation |
|---|---|---|---|
| G1 | **Independent audit archive.** The database has insert-only audit rows with hash links. | Open | Configure external retention and verify archived segments and divergence alerts. S3 Object Lock is a target design. |
| G2 | **Webhook replay and rotation.** Bridge checks an HMAC with a default 300-second tolerance. No nonce store is configured. | M | Test retries inside the window, secret rotation and provider reconciliation. |
| G3 | **Broker isolation.** Local Kafka and SDK checks provide no evidence of bank ACL enforcement. | Open | Verify approved ingress channels, consumer groups and denial of cross-bank and internal access. |
| G4 | **Config activation.** Admin opens pending requests and owners guard revisions. | — | Verify the bank’s routing and role assignment. |
| G8 | **Approval integration.** The lab verifies synthetic evidence. | H | Validate bank proof binding, revocation, recovery and authenticated transport. |
| G5 | **Step-up and ownership.** Protected cashback checks the exact quote. | M | Verify the bank account and step-up services with production-like test credentials. |
| G6 | **Velocity detection gap on restart.** Cold-start rebuild window emits no fraud alerts | M | Snapshot sliding-window state; alert on the detection-gap duration (T-16) |
| G7 | **Secrets & key management.** Sweepstakes seed secret, HMAC keys, mTLS certs, DB creds | M | KMS/Secrets Manager with rotation; cert-manager rotation (already in §7.1); seed-secret custody separated from drawing operators (T-12) |

---

## 9. STRIDE → control coverage

| STRIDE | Primary controls in place | Principal gap |
|---|---|---|
| **Spoofing** | Authentication Service JWT; mTLS; topic ACLs; webhook HMAC; BEP-assertion on `confirm` | confirm-seam hardening (T-22/G8) |
| **Tampering** | Append-only ledger, scoped replay checks, audit hashes and DSL validation | External audit sealing and general schema compatibility checks |
| **Repudiation** | Ledger, audit rows, maker/checker records and receipt references | Independent archive verification |
| **Information disclosure** | Scope identity, decision and order access by actor and program | Verify bank encryption, redaction and broker isolation |
| **Denial of service** | autoscale; consumer-lag alerts; tier-2 graceful degradation (P9); DLQ | velocity cold-start gap (G6) |
| **Elevation of privilege** | role + Program scope; BEP Approval Workflow (4-eyes + caps); migration-gated Program creation; single-writer | collusion (operational); confirm-seam hardening (T-22/G8) |

---

*Threat model is v0.1, aligned with the v0.1 architecture and the 2026-05-27 decisions. Re-run STRIDE when the confirm-seam assertion (G8/DD-9) is specified and when the 3rd-party voucher partner contract (R2) is finalised.*

## Extension lab trust boundaries

The [lab](extension-lab.md) separates the approval gateway, coordinator, Wasm host and connector credentials. The runner has no imports or bank credentials. A failure can still affect other calls to the shared runner. Keep the lab isolated, review dependency updates, authenticate every service hop and investigate ambiguous submissions before reopening.

| Boundary | Control in the lab | Remaining rollout check |
|---|---|---|
| Program grants | Separate package submission, independent approval and admin grant. Pin the version and digest to the policy. | Review affected rules and pending decisions before retirement or revocation. Verify package provenance. |
| External observations | Scope the source, program, unit, reference and observation time. | Authenticate each source and test stale, missing and conflicting references. |
| Private runner | Restrict Wasm imports, memory, execution time and fuel. Retain the outcome and hold reason. | Measure shared capacity, isolation and failure containment. |
| Rule workflow | Bind the owner, definition, business key, revision and WAIT history to the original case. Core controls the decision. | Use separate provider credentials and verify lost replies, cancellations and recovery without a second start. |
