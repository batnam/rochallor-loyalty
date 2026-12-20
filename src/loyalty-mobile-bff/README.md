# loyalty-mobile-bff

The **customer-facing edge API** — turns the RDB Mobile App's calls into composed reads/writes across
the loyalty backend ([C4 L2 BFFs](../../docs/c4/level-2-containers.md);
[`loyalty-mobile-bff.yaml`](../../docs/openapi/loyalty-mobile-bff.yaml)).

Compose exposes the API directly on port 8090. A bank gateway can mount it under
`/api/loyalty/mobile`. The BFF owns no database or Kafka topics. It calls these services over REST.

| Upstream | What the BFF uses it for |
|---|---|
| `loyalty-core` | enrolled programs, opt-in/out + T&Cs, balance, transaction history, tier progress, expiring cohorts |
| `loyalty-redemption` | eligible reward catalogue, reward detail, two-phase redemption (submit + poll) |
| `loyalty-campaign` | live campaigns, the member's sweepstakes entries + winner status |

> **New here?** Read [`DETAILED-DESIGN.md`](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-mobile-bff/DETAILED-DESIGN.md) — a self-contained design + user guide
> (the `customerId` edge identity, the read aggregation pattern, the sync/async redemption flow,
> campaigns, error translation) with sequence diagrams.

## Invariants it upholds

- **Identity.** Local v1 uses the numeric CIF in a query or request body. V2 requires
  `X-Identity-Source` and `X-External-Customer-Id`. Resolve the external pair through Core,
  then look up the membership for the requested program. Member IDs are independent of CIFs.
- **Protected mode.** With bank IAM configured, only seven v2 routes are authorized. These cover opt-in, opt-out, balance, transactions, eligible rewards, redemption submission and status.
  Verify the Bearer credential, match both identity headers and enforce program scope.
  Check ownership when retrieving a redemption. The local compatibility mode cannot
  establish a real customer's authority.
- **Program membership and quotes.** Use `POST /v2/me/programs/{programId}/opt-out` to leave an existing
  membership. Read eligible prices from `GET /v2/me/programs/{programId}/rewards` and include the
  customer's confirmed `rewardRevision` in a new redemption. A changed quote returns HTTP 409.
- **Thin aggregation, Anti-Corruption clients.** Each controller method delegates to a per-upstream
  `RestClient`; the BFF is a *client* of these services, never a sharer of their data. Pinned to HTTP/1.1.
- **Upstream errors are translated, not leaked.** `UpstreamErrorHandler` maps an upstream 4xx/5xx into a
  `BffException` preserving the upstream status and its RFC-7807 `code` (e.g. `INSUFFICIENT_BALANCE`,
  `STEP_UP_REQUIRED`), so the edge surfaces the real cause instead of a blanket 500.
- **Redemption.** Forward the original key, target account and step-up proof. The
  customer sees `PENDING` for `RECONCILING`, `COMPLETED` for `COMMITTED` and `FAILED`
  for a release. A 202 response calls for status lookup with the same identity and program.
  The bank receives a verified external identity or a legacy CIF, never a loyalty member ID.

## Compatibility routes

The local v1 API also exposes the following operations. Tier details, expiring cohorts, terms re-acceptance and campaign views have no protected v2 equivalent.

| Slice | Status |
|---|---|
| Edge keyed by `customerId` (query param / body); internal `customerId → memberId` lookup by program | ✅ implemented |
| Programs (list enrolled, opt-in/out, T&Cs acceptance) → core | Implemented |
| Balance & History (balance, transactions, tier, expiring points) → core | Implemented |
| Rewards & Redemption (eligible catalogue, detail, submit/poll, 200/202 mirror) → redemption | Implemented |
| Campaigns (live campaigns, my drawing entries) → campaign | Implemented |
| Upstream-error translation → RFC-7807 Problem at the edge | Implemented |

The default local stack has no bank token provider. The controls lab supplies one with
opaque credentials. Production still needs a trusted issuer, protected service links,
verified account ownership and an authorized gateway. The BFF reads upstream projections
directly without a Redis cache.

## Build & run

Stack: **Java 25** · **Spring Boot 4.x** · **Spring MVC (RestClient)** · **Gradle (Kotlin DSL)** —
synced with the backend services. No JPA / Flyway / Kafka (aggregation only).

```bash
./gradlew test     # unit tests and WireMock integration tests — no Docker needed
./gradlew bootRun  # needs core ($CORE_BASE_URL), redemption ($REDEMPTION_BASE_URL), campaign ($CAMPAIGN_BASE_URL)
```

> Requires a **JDK 25** toolchain. The IT stubs core + redemption + campaign with a single WireMock
> server, so no sibling service is needed to run it.
