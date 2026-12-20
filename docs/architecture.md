# How Rochallor Loyalty works

A bank reports a settled purchase. Loyalty decides which Programs it belongs to, calculates points and records the result. Later the member can spend those points on a reward. **Core is the authority for points.** Earning explains the award. Redemption explains the order. The bank is the authority for money leaving an account.

This page describes the running services and the optional lab integrations. The [enterprise architecture](enterprise-architect.md) also covers proposed bank infrastructure, business capabilities and service targets. Start here when tracing an event or deciding where to make a change.

## 1. System boundary

One deployment serves one bank. Several Programs can share that deployment. Memberships, rules, grants and balances are scoped to a Program. A bank adapter translates provider-specific formats, the mobile app calls the Mobile backend for frontend (BFF), and employees use the Admin BFF.

```mermaid
flowchart TB
    subgraph Bank["Host bank"]
        Apps["Mobile banking app"]
        BEP["Bank Employee Portal"]
        Sources["Core Banking and card systems"]
        Adapter["Bank adapter · Integration SDK"]
        Providers["Payment Hub and reward providers"]
        Sources --> Adapter
    end
    subgraph Platform["Rochallor Loyalty · one bank"]
        Mobile["Mobile BFF"]
        Admin["Admin BFF · Policy Studio"]
        Topics["Kafka ingress"]
        Bridge["Integration Bridge"]
        Earning["Earning"]
        Core["Core · membership and ledger"]
        Redemption["Redemption"]
        Campaign["Campaign"]
        Engine["Rochallor Engine"]
        Publisher["workflow-init"] -->|Versioned definitions| Engine
        Engine --> WorkflowDB[("Engine PostgreSQL")]
        Core -->|Rule activation history| Engine
        Redemption -->|Voucher outcome| Engine
        Engine -.->|Settlement job via SDK| Redemption
        Topics --> Bridge
        Bridge -->|Translated purchases via Kafka| Earning
        Bridge -->|Reversals, closure and fraud via Kafka| Core
        Bridge -->|Voucher results via Kafka| Redemption
        Mobile -->|Member reads| Core
        Mobile -->|Orders| Redemption
        Admin -->|Rules| Earning
        Admin -->|Approvals| Core
        Admin -->|Rewards| Redemption
        Admin -->|Drawings| Campaign
        Earning -->|Grants| Core
        Redemption -->|Holds and settlement| Core
        Redemption -->|Drawing entries| Campaign
    end
    Apps --> Mobile
    BEP --> Admin
    Adapter --> Topics
    Redemption -->|Submit or look up| Providers
    Providers -->|Signed voucher callback| Bridge
```

The picture follows the main business requests. Replies, identity checks, storage, recovery and optional integrations appear below. The adapter, Kafka broker, Engine, databases and runner are separate dependencies. The seven service processes are the two BFFs, Bridge, Core, Earning, Redemption and Campaign.

| If you need to understand… | Read next |
|---|---|
| Who uses the platform and what the bank owns | [System context](c4/level-1-system-context.md) and [customer journeys](supporting-artifacts/customer-journey-maps.md) |
| Which services call each other | [Containers, HTTP and events](c4/level-2-containers.md), [API catalogue](supporting-artifacts/api-catalogue.md) and [event catalogue](supporting-artifacts/event-catalogue.md) |
| Where to extend a bank deployment | [Where the SDKs fit](guides/bank-sdks.md#where-the-sdks-fit), [customization](guides/customization.md) and [Policy Studio](dsl/business-policies.md) |
| Which data a recovery depends on | [Database ownership and migrations](supporting-artifacts/data-catalogue.md) and [recovery guide](guides/maintainer.md) |
| What the lab has actually proved | [Test strategy](supporting-artifacts/test-strategy.md), [extension evidence](supporting-artifacts/extension-verification.md) and [threat model](supporting-artifacts/threat-model.md) |

## 2. Ownership and persistence

Follow a question to its owner before querying a database. A ledger movement and a policy decision answer different questions, even when they share an event ID.

| Service and component view | Owns | What to look up first |
|---|---|---|
| [Mobile BFF](c4/level-3-loyalty-mobile-bff.md) | Customer requests, identity propagation and client status mapping | Verified source, external ID, Program, order key |
| [Admin BFF](c4/level-3-loyalty-admin-bff.md) | Employee API, scope checks and Studio | Employee subject, authorized Programs and request ID |
| [Integration Bridge](c4/level-3-loyalty-integration-bridge.md) | Ingress checks, canonical event translation, velocity monitoring and signed callback handling | Ingress version, original ID, customer key, failed topic or job handle |
| [Earning](c4/level-3-loyalty-earning.md) | Rule revisions, targets, caps, facts, module access, decisions and delivery attempts | Event ID **and** Program, rule revision, module digest, pending delivery |
| [Core](c4/level-3-loyalty-core.md) | Identity mapping, membership history, tiers, approvals, earn receipts, reservations, refunds and ledger | Member and Program, grant receipt, order or reservation ID, ledger reference |
| [Redemption](c4/level-3-loyalty-redemption.md) | Reward revisions, eligibility, inventory, fulfillment and recovery | Client idempotency key, saga, order ID, external evidence |
| [Campaign](c4/level-3-loyalty-campaign.md) | Campaigns, drawing windows, entry limits, winner selection and evidence | Campaign, drawing, entry key and stored selection |

Compose runs four logical service databases on one PostgreSQL instance. [Rochallor Engine](guides/workflow-engine.md) stores its definitions, instances, waits and jobs on a separate PostgreSQL instance. Only the service owners write approval, inventory and ledger data. An application updates its own state and outbox in a local transaction. The relay publishes staged messages to Kafka. A process can stop after publish and before marking a row sent, so downstream consumers must tolerate redelivery. A synchronous service call does not extend a local database transaction across services.

```mermaid
flowchart LR
    E["Earning"] --> DE[("Rules, caps and decisions")]
    C["Core"] --> DC[("Membership, receipts and ledger")]
    R["Redemption"] --> DR[("Orders, holds by reference and stock")]
    D["Campaign"] --> DD[("Drawings, entries and winners")]
    DE -.->|Outbox| K["Kafka"]
    DC -.->|Outbox| K
    DR -.->|Outbox| K
    DD -.->|Outbox| K
```

Bridge and the BFFs have no application database. Bridge's in-memory velocity window can lose recent history after a restart. An adapter's durable delivery journal belongs to the integration side. Restore it alongside the original IDs when recovering a publisher.

## 3. Purchase, replay and refund

Use [the first transaction](guides/first-transaction.md) for a 50,000 VND example. In a bank profile the event's purchase time determines eligibility, even if delivery occurs after enrollment. Base Compose also supports a single-Program compatibility path. Verify which mode you are running.

```mermaid
sequenceDiagram
    participant Bank as Bank adapter
    participant Bridge
    participant Earn as Earning
    participant Core
    Bank->>Bridge: Settled purchase via Kafka with original ID and time
    Bridge->>Core: Resolve v2 customer reference
    Bridge->>Earn: Canonical event via Kafka
    Earn->>Core: Resolve eligible memberships at purchase time
    Earn->>Earn: Save original targets and rule revisions
    alt No eligible Program
        Earn->>Core: Record no-target result
    else One or more targets
        loop Each incomplete Program
            Earn->>Earn: Evaluate groups and reserve cap usage
            Earn->>Core: Submit prepared grants
            Core-->>Earn: Matching receipt, including zero awards
            Earn->>Earn: Record acknowledgement and pending work
        end
    end
    Bank->>Bridge: Reversal with original ID and new reversal ID
    Bridge->>Core: Reversal via Kafka
    Core->>Core: Apply incremental refund against original grants
    Core-->>Earn: Cap release event where applicable
```

- **The purchase arrived twice.** Reuse the exact ID, payload and timestamp. A retry works on incomplete Programs and saved requests. A new ID represents another purchase.
- **Only some points arrived.** Independent groups can post while others wait for evidence. A partial receipt may grow. A final receipt cannot change. Inspect both the decision state and `deliveryPending`.
- **The refund arrived first.** Core keeps the reversal and reconciles it against the original receipts when available. A no-target receipt resolves an ineligible purchase. A zero grant is evidence for a specific eligible Program.
- **A statement looks doubled.** Core's ledger stream describes movements. Earning publishes a summary when the first nonempty final acknowledgement is recorded. Count ledger entries once.

Follow [Connect a bank](guides/integration.md) to reverse 20 of the 50 example points and verify the remaining 30.

## 4. Reward delivery and uncertain outcomes

The member selects an offer revision. Redemption verifies the request and manages inventory. Core reserves points, so spendable capacity falls before a permanent debit exists. A successful commit posts `Redeemed` and consumes available cohorts. Releasing an uncommitted hold creates no second credit.

```mermaid
flowchart TD
    S["Redemption records an order"] --> Q{"Which fulfillment path?"}
    Q -->|Protected cashback| H["Core · RECONCILING"]
    H --> P["Submit the bank order once"]
    P --> B{"Bank evidence"}
    B -->|Paid| C["Core commits the debit"]
    B -->|Confirmed decline| R["Core releases the hold"]
    B -->|Unknown| L["Look up the same order or escalate"]
    L --> B
    Q -->|Ordinary reward| O["Core · HELD"]
    O --> F{"Adapter result"}
    F -->|Delivered| C
    F -->|Pending voucher| W["Wait for verified callback or provider lookup"]
    W --> D{"Rochallor Engine · voucher outcome"}
    D -->|ISSUED · commit job| C
    D -->|DECLINED · release job| R
    D -->|EXPIRED| E["No job · Core already released the hold"]
    F -->|Failure or ordinary hold expiry| R
    R --> I["Redemption restores stock once"]
```

Never repeat an uncertain bank disbursement. Protected cashback survives the ordinary reservation timeout. For a voucher, match the partner's job handle, verify the callback through Bridge and check the saga. Late delivery after release requires reconciliation. A sweepstakes reward records a Campaign entry. Selecting winners and delivering prizes are separate responsibilities.

## 5. Identity, approvals and extensions

Bank IAM verifies the customer or employee in protected deployments. The customer reference is the pair `source` and `externalId`. It is separate from the internal member ID and payout account. Mobile binds the verified customer to the request. Admin checks employee roles and allowed Programs. Redemption verifies ownership and step-up evidence for protected cashback.

```mermaid
flowchart TD
    Bank["Bank developer · Module SDK"] -.->|Optional package| Studio["Policy Studio · Admin BFF"]
    Maker["Maker"] --> Studio
    Studio -->|Draft and simulate| E["Earning"]
    Studio -->|Request activation| C["Core approval"]
    Checker["Independent checker"] -->|Bank proof through Admin BFF| C
    C -.->|Optional WAIT coordination| W["Rochallor or bank BPM"]
    C -->|Apply specific approved revision| E
    E -->|Activation receipt| C
    E -.->|Approved MCC classification| M["Private Wasm runner"]
    Obs["Authorized Observation source"] -.->|Dated facts| E
```

A package review and Program grant allow a classifier to be selected. A separate rule approval determines when it affects points. A workflow provider coordinates a wait. It cannot issue approval on the checker's behalf. When a response is lost, retrieve the original request and matching receipt. Follow [approval recovery](guides/operator.md) before submitting a new change.

In the [two-version grocery walkthrough](guides/bank-module.md), the adapter preserves the merchant category code (MCC), the runner returns a category and the rule decides the award. The [rollout exercise](guides/bank-module-rollout.md) checks version changes, cap continuity and rollback.

## 6. Deployment and recovery boundaries

| Environment | What runs | What still needs separate validation |
|---|---|---|
| [Base Compose](guides/first-transaction.md) | Seven services, Kafka, PostgreSQL and [Rochallor Engine](guides/workflow-engine.md) with private storage and a definition publisher. Program 1 uses observed rule approval. | Bank authentication, external payments and classifier permissions |
| [Bank profiles](deployments/README.md) | Isolated lab deployments with per-bank currency, identity and calendar settings. Test overlays can add Programs, providers and IAM. | Bank-owned connectors, credentials and provider acceptance |
| [Extension lab](supporting-artifacts/extension-lab.md) | Private runner, synthetic IAM, browser sessions and workflow coordination | Isolation across untrusted tenants, capacity and operational approval |
| [Bank target architecture](enterprise-architect.md#6-technology-architecture) | Proposed managed infrastructure, gateway, certificates, monitoring and disaster recovery | Provisioning, resilience tests, bank audit, recovery objectives and service commitments |

### Where to start during an incident

| Symptom | Check first | Preserve |
|---|---|---|
| Missing purchase | Adapter acknowledgement, ingress dead letter topic, then Earning's target resolution | Customer key, original event ID and timestamp |
| Partial award | Decision, waiting groups, source freshness, module grant and Core receipt | Frozen targets, package digest and the prepared request |
| Balance disagreement | Core ledger, active holds, reversal receipts and member projection | Entry and reservation IDs and the bank statement |
| Pending payout | Redemption's order state and original bank lookup | Order ID, idempotency key, external reference and held points |
| Pending third-party voucher | Redemption saga and workflow link, provider evidence, Engine job and Core hold | Saga ID, instance ID and reservation ID |
| Stalled approval | Core request and owner activation receipt, then optional workflow history | Request ID, approved revision and original decision evidence |

After a restart or restore, compare the same receipts, balances, reservations, inventory and outstanding bank orders twice. Resolve differences before reopening intake. See [deployment and recovery](guides/maintainer.md) for commands and [operating a Program](guides/operator.md) for customer-facing checks.
