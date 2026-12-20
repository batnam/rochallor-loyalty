# loyalty-mobile-bff — Detailed Design & User Guide

A self-contained companion to [C4 L2 BFFs](../../docs/c4/level-2-containers.md) and the customer edge
contract ([`loyalty-mobile-bff.yaml`](../../docs/openapi/loyalty-mobile-bff.yaml)).

---

## 0. What this service is

The **customer-facing edge API** for the RDB Mobile App. Behind AWS API Gateway (route
`/api/loyalty/mobile/*`) it is an **aggregation-only** service — it owns **no datastore** and
produces/consumes **no Kafka**. Every request is a thin fan-out to one (occasionally more) of three
backend services, composed into the shape the app renders:

| Upstream | Surface |
|---|---|
| `loyalty-core` | enrolled programs, opt-in/out + T&Cs, balance, transaction history, tier progress, expiring cohorts |
| `loyalty-redemption` | eligible reward catalogue, reward detail, two-phase redemption (submit + poll) |
| `loyalty-campaign` | live campaigns, the member's sweepstakes entries + winner status |

In protected mode `BankAccess` verifies the customer's bearer with bank IAM. Core
maps the external identity to a customer key and resolves the requested membership.
The compatibility API takes a numeric CIF from local fixtures.

---

## 1. Bounded context & neighbours

- **Inbound:** the RDB Mobile App, via AWS API Gateway and a gateway **Authentication Service** (a
  Lambda) that verifies the customer token and injects the `customerId` into the request; rate limiting,
  prefix strip.
- **Outbound:** `loyalty-core`, `loyalty-redemption`, `loyalty-campaign` — REST only, each behind an
  Anti-Corruption `RestClient` pinned to HTTP/1.1. mTLS is provided by cluster infra.
- **Owns:** nothing durable. No tables, no topics. State lives entirely in the upstreams.

This is a deliberate constraint: the BFF can be redeployed, scaled, or rebuilt with zero data migration,
because it *has* no data.

---

## 2. Customer identity and program access

A protected deployment accepts the seven v2 operations documented in the
[Mobile OpenAPI](../../docs/openapi/loyalty-mobile-bff.yaml). Supply one source and one
external customer ID header. The BFF checks the verified principal and program set.
A missing credential fails with 401. Mismatched identifiers or another program fail
with 403. Enrollment registers the identity. Other reads use lookup, then resolve the
membership for the program. Account and reward authorization remain with Redemption.

The seven operations cover opt-in, opt-out, balance, transactions, eligible rewards,
redemption and status. Opt-out uses an existing identity and program membership.
Rejoining requires current terms. After bank closure Core also requires fresh verification.

The unprotected local compatibility stack accepts a numeric CIF as a query parameter
or in the v1 body. A member key comes from Core and may differ from the customer key.

## 3. Aggregated reads — fan-out keyed by `customerId`

Core returns the member projection, expiry or ledger page for the resolved membership.
The BFF preserves pagination. The diagram illustrates the protected v2 balance path.

```mermaid
sequenceDiagram
    actor Customer as Customer
    participant Mobile as Mobile BFF
    participant IAM as Bank IAM
    participant Core as Core
    Customer->>Mobile: GET /v2/me/programs/{programId}/balance
    Mobile->>IAM: Check bearer credential in protected mode
    IAM-->>Mobile: Customer pair and allowed programs
    Mobile->>Mobile: Verify both headers and program
    Mobile->>Core: Look up source and external ID
    Core-->>Mobile: Internal customer key
    Mobile->>Core: Resolve program membership
    Core-->>Mobile: Member ID
    Mobile->>Core: Read member projection for program
    Core-->>Mobile: Booked points, available points and tier
    Mobile-->>Customer: Balance for authorized program
```

```mermaid
sequenceDiagram
    participant Gateway
    participant Controller as ProgramController
    participant Client as CoreClient
    participant Core
    Gateway->>Controller: GET /me/programs/{id}/balance with verified customer ID
    alt Missing customerId on legacy route
        Controller-->>Gateway: 400
    else Identified customer
        Controller->>Client: Resolve the member
        Client->>Core: GET /members/{memberId}/programs/{id}/projection
        Core-->>Client: Balance projection
        Client-->>Controller: Balance
        Controller-->>Gateway: 200
    end
```

---

## 4. The redemption flow

Read `GET /v2/me/programs/{programId}/rewards` first. Display the point cost and
send the confirmed `rewardRevision` on `POST /v2/redemptions`. Omitting the revision
selects version 1. On `409 QUOTE_CHANGED` refresh the catalogue, reconfirm and obtain
fresh step-up evidence for protected cashback. If a response was lost, retry with
the original key and terms to recover the accepted order.


Forward the requested program, reward and target account together with the idempotency key
and step-up proof. Resolve the customer and program-specific member IDs first. For a 202
response poll the existing redemption. On v2, the status route includes the program and
requires ownership. The BFF maps `RECONCILING` to `PENDING`, `COMMITTED` to `COMPLETED`
and `RELEASED` to `FAILED`.

```mermaid
sequenceDiagram
    actor Customer as Customer
    participant Mobile as Mobile BFF
    participant Core as Core
    participant Redemption as Redemption
    Customer->>Mobile: POST /v2/redemptions with key and proof
    Mobile->>Mobile: Match identity and program
    Mobile->>Core: Resolve customer and member keys
    Mobile->>Redemption: Submit with original idempotency key
    alt Synchronous commitment
        Redemption-->>Mobile: COMMITTED
        Mobile-->>Customer: 200 COMPLETED
    else Bank result still unknown
        Redemption-->>Mobile: RECONCILING
        Mobile-->>Customer: 202 PENDING
        Customer->>Mobile: GET /v2/me/programs/{programId}/redemptions/{id}
        Mobile->>Redemption: Read status
        Mobile->>Mobile: Check membership and ownership
        Mobile-->>Customer: Current customer-visible result
    else Voucher awaiting partner
        Redemption-->>Mobile: FULFILLING
        Mobile-->>Customer: 202 FULFILLING
    end
```

```mermaid
flowchart TD
    A["POST /redemptions with idempotency key"] --> B["RewardController resolves member and proof"]
    B --> C["RedemptionClient forwards order and key"]
    C --> D{"Service result"}
    D -->|COMMITTED| E["200 COMPLETED"]
    D -->|Pending| F["202 · Poll GET /redemptions/{id}"]
    F --> G["200 · Mapped status and external reference"]
    D -->|4xx| H["Preserve status and error code"]
```

The **status mapping** is the only domain logic the BFF carries; it is unit-tested independent of HTTP
(`RedemptionStatusMappingTest`).

---

## 5. Campaigns & sweepstakes

The local v1 surface provides two reads from `loyalty-campaign`, the **live** campaigns a member is eligible for (the BFF fixes
`status=LIVE` upstream), and the member's own sweepstakes **entries** + winner status. Entering a
sweepstakes is *not* here — it is a `POST /redemptions` with a sweepstakes-entry reward (§4), so the
campaign surface is read-only.

```mermaid
sequenceDiagram
    actor app as RDB Mobile App
    participant ctl as CampaignController
    participant client as CampaignClient
    participant camp as loyalty-campaign
    Note over app,camp: Live campaigns
    app->>ctl: GET /me/programs/{id}/campaigns
    ctl->>client: listLiveCampaigns(programId)
    client->>camp: GET /programs/{id}/campaigns?status=LIVE
    camp-->>client: [CampaignSummary]
    client-->>ctl: [CampaignSummary]
    ctl-->>app: 200 OK [campaigns]
    Note over app,app: My sweepstakes entries
    app->>ctl: GET /me/programs/{id}/drawing-entries?customerId=42
    ctl->>client: listMyDrawingEntries(customerId, programId)
    client->>camp: GET<br/>/members/{memberId}/programs/{id}/drawing-entries<br/>(memberId from Core lookup)
    camp-->>client: [DrawingEntry {drawingId, isWinner, drawnAt}]
    client-->>ctl: [DrawingEntry]
    ctl-->>app: 200 OK [entries]
    Note over app,camp: Entering a sweepstakes is performed via POST<br/>/redemptions with a sweepstakes-entry reward<br/>(Arch §4.6.5), not on this surface.
```

---

## 6. Error translation

Every outbound `RestClient` registers
[`UpstreamErrorHandler`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-mobile-bff/src/main/java/io/github/batnam/loyalty/mobilebff/client/UpstreamErrorHandler.java) via
`defaultStatusHandler(HttpStatusCode::isError, …)`. On an upstream `4xx/5xx` it reads the RFC-7807 body,
lifts the `code` + `detail`, and throws a `BffException` carrying the **same status** — so a redemption
`409 INSUFFICIENT_BALANCE` surfaces at the edge as `409 {code: INSUFFICIENT_BALANCE}`, never a blanket
`500`. A non-JSON upstream body degrades to `UPSTREAM_ERROR` with the original status. `ProblemAdvice`
renders the final Problem.

---

## 7. Implementation notes

- **Jackson 2/3 split:** Spring Boot 4's web layer is Jackson 3; the platform pins Jackson 2. Open-JSON
  DTO fields (`fulfillmentParams`) are typed `Object` (Map/List trees), not Jackson tree nodes — the
  same approach the backend services use. (See [[spring-boot4-jackson2-3-split]].)
- **RestClients pinned to HTTP/1.1** — the JDK client otherwise negotiates HTTP/2, flaky against the
  WireMock stubs.
- **No datastore, no Kafka** — the build omits JPA / Flyway / Kafka / ShedLock / Postgres entirely; the
  only test dependency beyond `spring-boot-starter-test` is WireMock.

---

## 8. Upstream dependency note

The [Core contract](../../docs/openapi/internal/loyalty-core.yaml) covers membership
lookup, opt-in, terms, projections and identity mapping. Use the service tests for HTTP
mapping and the profile suite for real ownership and status checks against Core.

## 9. Run & operate

```bash
./gradlew test     # WireMock integration tests and unit tests for response mapping
./gradlew bootRun  # needs core ($CORE_BASE_URL), redemption ($REDEMPTION_BASE_URL), campaign ($CAMPAIGN_BASE_URL)
```

Requires a **JDK 25** toolchain. The IT stubs core + redemption + campaign with one WireMock server, so
the suite runs with no sibling service and **no Docker**.
