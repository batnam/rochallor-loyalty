# Rochallor Loyalty Platform

> A flexible, config-driven loyalty engine for retail digital banks — built as a satellite domain to a Host Bank Platform.

[![Version](https://img.shields.io/badge/version-0.1.0--pre-blue)](https://github.com/batnam/rochallor-loyalty/releases/tag/v0.1.0-pre)
[![License](https://img.shields.io/badge/license-Apache%202.0-green)](https://github.com/batnam/rochallor-loyalty/blob/main/LICENSE)
[![Java](https://img.shields.io/badge/Java-25-orange)](https://openjdk.org/releases/25/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.x-brightgreen)](https://spring.io/projects/spring-boot)
[![Build](https://img.shields.io/badge/build-Gradle%209.5-blue)](https://gradle.org/)
[![pre-release](https://img.shields.io/badge/status-pre--release-yellow)](https://github.com/batnam/rochallor-loyalty/releases)

---

## Overview

The **Rochallor Loyalty Platform** converts customer banking activity into loyalty points, manages member tier progression, administers a configurable reward catalog, and orchestrates two-phase redemptions — all with strict audit trails, fraud controls, and Maker-Checker governance.

Each bank runs a separate deployment of the seven services. The bank owns customer identity
and the payment ledger. Loyalty maps external references to internal keys, maintains program
memberships and records point movements. Protect identifiers and account metadata as sensitive data.

**Current scope.** Three synthetic bank deployments exercise Kafka, HTTP callbacks, SOAP and
SFTP against the same platform images. The reference adapters and lab IAM demonstrate integration
contracts. A real bank connection, operational sign-off and production rollout remain open.
The [extension verification report](docs/supporting-artifacts/extension-verification.md) covers the
Bank Module SDK and optional workflow coordination for earning rule approvals.

Online Doc: https://batnam.github.io/rochallor-loyalty/

---

## Key Features

| Feature | Description |
|---|---|
| **Config-driven Earning Rules** | Typed policies, decision tables, comparison runs and checker-approved release |
| **Bank profiles** | CIF, UUID and opaque customer IDs, VND, USD and THB, bank calendar and event-time membership |
| **Payout recovery** | Stable order IDs, protected cashback holds, independent statements and a late-voucher queue |
| **Append-only Point Ledger** | Immutable ledger entries; FIFO expiry; corrections are compensating entries |
| **Two-phase Redemption** | `reserve → commit / release` saga; transient reservation state isolated from permanent ledger |
| **Reward flows** | Cashback, bill-payment vouchers, partner vouchers, sweepstakes entries and tier boosts |
| **Tier Framework** | Configurable tier ladder with rolling/lifetime/calendar qualifying windows |
| **Fraud Controls** | Velocity anomaly detection, per-source/per-member/per-rule caps, refund clawback |
| **Campaigns & Drawings** | Sweepstakes campaigns with admin-scheduled winner selection |
| **Maker-Checker Governance** | Independent confirmation of adjustments and draft rule or reward activation, with owner receipts for recovery |

---

## Architecture

7 microservices across 8 bounded contexts, each with physical data isolation (dedicated Postgres instance). Integration via explicit, versioned Kafka domain events — not CDC.

```
┌──────────────────────────────────────────────────────────────┐
│               Host Bank Platform (external)                  │
│        Auth · Payment Hub · Customer Service · Notif         │
└──────────┬───────────────────────────────┬───────────────────┘
           │ Kafka ingress events           │ REST callbacks
┌──────────▼───────────────────────────────▼───────────────────┐
│              loyalty-integration-bridge (8085)               │
│         Translation · Velocity Fraud Detection               │
└────────────────────────┬─────────────────────────────────────┘
                         │ Kafka canonical events
          ┌──────────────┼─────────────────┐
          ▼              ▼                 ▼
  loyalty-earning  loyalty-core    loyalty-redemption
     (8082)           (8081)           (8083)
  Rule Engine    Membership +    Reward Catalog +
  DSL + Caps     Point Ledger    Fulfillment Saga
                 Tier Projection
                         │
                  loyalty-campaign
                     (8084)
                  Campaigns + Drawings
          │                          │
┌─────────▼──────────────────────────▼─────────┐
│              Edge Tier (API Gateway)          │
│  loyalty-mobile-bff (8090)                    │
│  loyalty-admin-bff  (8091)                    │
└───────────────────────────────────────────────┘
```

See the full [C4 model](https://github.com/batnam/rochallor-loyalty/tree/main/docs/c4) for system context, container topology, and per-service component views.

---

## Services

| Service | Port | Bounded Context(s) | Responsibility |
|---|---|---|---|
| `loyalty-core` | 8081 | Membership + Ledger | Member lifecycle, Point Ledger (append-only), Tier projection, Reservation manager |
| `loyalty-earning` | 8082 | Earning | Earn Source registry, Rule Engine (DSL evaluator), cap enforcement |
| `loyalty-redemption` | 8083 | Reward + Fulfillment | Reward catalog, two-phase redemption saga, fulfillment adapters |
| `loyalty-campaign` | 8084 | Campaign + Drawing | Campaign CRUD, Drawing scheduler, sweepstakes entry registry |
| `loyalty-integration-bridge` | 8085 | Integration | Ingress gateway, bank-event translation, velocity anomaly detection |
| `loyalty-mobile-bff` | 8090 | _(aggregator)_ | Customer-facing read/write aggregation (stateless) |
| `loyalty-admin-bff` | 8091 | _(aggregator)_ | Employee-facing config, audit, and fraud-ops (stateless) |

---

## Tech Stack

| Layer | Technology |
|---|---|
| Language | Java 25 |
| Framework | Spring Boot 4.x, Spring MVC |
| Database | PostgreSQL 16, four logical databases in Compose |
| Messaging | Apache Kafka with KRaft in the lab |
| Build | Gradle 9.5.1 (Kotlin DSL) + Flyway migrations |
| Distributed Lock | ShedLock |
| Testing | JUnit 5, Testcontainers, WireMock (unit/integration) |
| E2E Testing | pytest, confluent-kafka, requests |
| Deployment | Docker Compose for development and isolated labs. EKS and ArgoCD are deployment proposals. |

---

## Quick Start

### Prerequisites

- **Docker 24+** and Docker Compose v2
- **Java 25** (for local service builds)
- **Python 3.12** for the integration tools and E2E tests

### 1. Run the full stack locally

```bash
cd src
docker compose up --build
```

This starts all seven services, PostgreSQL and Kafka. It does not include the payment,
voucher or IAM simulators. Keep the local stack on a trusted development host.
Each service reports health at the following URL.

```
GET http://localhost:8081/actuator/health   # loyalty-core
GET http://localhost:8082/actuator/health   # loyalty-earning
GET http://localhost:8083/actuator/health   # loyalty-redemption
GET http://localhost:8084/actuator/health   # loyalty-campaign
GET http://localhost:8085/actuator/health   # loyalty-integration-bridge
GET http://localhost:8090/actuator/health   # loyalty-mobile-bff
GET http://localhost:8091/actuator/health   # loyalty-admin-bff
```

### 2. Run E2E tests

```bash
cd e2e
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
pytest -v
```

Start the example in a fresh shell at the repository root. Stop any development stack using
the same ports first. The harness resets only the `rochallor-loyalty-e2e` project. It starts
a test Payment Hub with a separate SQLite statement, a fault proxy and WireMock fixtures.
The common suite covers crash recovery, partial refunds, upgrade rehearsals and ledger reconciliation.

For the profiles, SDK, simulators and IAM runs, follow the [bank lab runbook](docs/deployments/README.md).
Use synthetic data. Bank B and C payouts stay disabled until the test adapter overlay is selected.

### 3. Build a single service

```bash
cd src/loyalty-core
./gradlew build
```

---

## Documentation

| Document | Description |
|---|---|
| [Domain Context](docs/domain-context.md) | Glossary, bounded contexts, aggregates, invariants, event flows |
| [Enterprise Architecture](docs/enterprise-architect.md) | 4-layer EA (business, application, data, technology) |
| [C4 Model — System Context](docs/c4/level-1-system-context.md) | External systems, personas, enterprise boundary |
| [C4 Model — Containers](docs/c4/level-2-containers.md) | 7-service topology, REST and Kafka edges |
| [C4 Model — Components](https://github.com/batnam/rochallor-loyalty/tree/main/docs/c4) | Per-service component views (L3, one file per service) |
| [OpenAPI — Mobile BFF](docs/openapi/loyalty-mobile-bff.yaml) | 19 customer-facing operations including five external-identity routes |
| [OpenAPI — Admin BFF](docs/openapi/loyalty-admin-bff.yaml) | 22 employee-facing operations including external lookup |
| [Bank profiles and operations](docs/deployments/README.md) | Lab setup, eligibility, identity, controls, reconciliation, failure drills and packaging |
| [Bank adapter API](docs/openapi/bank-adapter.yaml) | Reference payout and lookup contracts |
| [OpenAPI — Internal](https://github.com/batnam/rochallor-loyalty/tree/main/docs/openapi/internal) | 4 service specifications |
| [AsyncAPI — Ingress](docs/asyncapi/loyalty-ingress.yaml) | Bank-side Kafka event contracts |
| [AsyncAPI — Internal](https://github.com/batnam/rochallor-loyalty/tree/main/docs/asyncapi) | Per-service internal topic contracts |
| [Earning Rule DSL](https://github.com/batnam/rochallor-loyalty/tree/main/docs/dsl) | JSON Schema + 7 worked examples |
| [API Catalogue](docs/supporting-artifacts/api-catalogue.md) | Cross-service API reference |
| [Event Catalogue](docs/supporting-artifacts/event-catalogue.md) | All Kafka topics and payload schemas |
| [Data Catalogue](docs/supporting-artifacts/data-catalogue.md) | Table schemas, relationships, retention |
| [Threat Model](docs/supporting-artifacts/threat-model.md) | STRIDE analysis |
| [Test Strategy](docs/supporting-artifacts/test-strategy.md) | Unit / integration / E2E coverage approach |
| [User Guide](docs/USER-GUIDE.md) | Operational runbook |

Full docs site: **[batnam.github.io/rochallor-loyalty](https://batnam.github.io/rochallor-loyalty)**

---

## Design Principles

Eight load-bearing decisions that shape the platform:

1. **Per-service Postgres** — enforces bounded-context isolation; no cross-service joins at the data layer.
2. **Domain events, not CDC** — producers own event schemas; portable across bank deployments.
3. **Append-only Ledger** — corrections are compensating entries; the ledger is the source of truth for all point movements.
4. **Two-phase redemption** — separates transient `point_reservation` state from permanent ledger entries.
5. **Anti-Corruption Layers** — all external systems (Payment Hub, Customer Service, partners) accessed only through internally-owned adapters.
6. **Independent approval.** The bank owns workflow routing. Core retains maker, checker, proof fingerprint, target revision and application state.
7. **Availability.** The 99.95% objective needs sustained measurements and operational acceptance.
8. **Configuration.** The [extension lab](docs/supporting-artifacts/extension-lab.md) exercises bank-authored WebAssembly functions and optional workflow routing with Chrome. Use [Policy Studio and DSL v2](docs/dsl/business-policies.md) for typed earning expressions, governed releases and per-grant recovery terms. Program provisioning and tier ladders still use reviewed migrations.

---

## Project status

The default stack seeds one program. Separate bank labs exercise A with one, B with three and C with two.
Eligibility in bank deployments uses the transaction time. By default a purchase before enrollment earns
zero even if delivered later. Exceptions need both a deployment allowance and an approved policy effective at
purchase time. Each program retains its own target and grant history. Refunds use actual capped grants.
The employee application is served by Admin BFF at `/policy-studio/index.html`.

| Lab regression suites | Coverage |
|---|---|
| Java service suites and Python tooling | 341 Java and 35 Python checks |
| Common E2E and three-bank matrix | 60 common tests, 9 simulator journeys and 6 access control tests |
| Clean SDK contract kit | 68 passed and 16 excluded by the capabilities selected across the three profiles |
| Operational exercises | Two-worker recovery, Kafka restart, comparison with the independent statement and isolated restoration of four databases |

The short load exercise does not establish sustained throughput. A bank pilot still requires
an independent installation, authenticated partner integrations, database failover, measured
RPO and RTO, longer load tests, rollback rehearsal and sign-off. Deployment charts, real-time
pay-with-points, fee waivers and external goods or donation providers remain outside this build.

---

## Contributing

1. **Fork** the repository
2. **Read** [CONTEXT.md](docs/domain-context.md) — the domain glossary is the shared language across all decisions
3. **Check** [open issues](https://github.com/batnam/rochallor-loyalty/issues) for items labeled `ready-for-agent` or `ready-for-human`
4. **Open a PR** against `main` with a clear description of what changed and why

Please keep PRs focused. Each PR should trace to a single issue or a clearly stated goal.

### Issue Labels

| Label | Meaning |
|---|---|
| `needs-triage` | Newly opened; not yet assessed |
| `needs-info` | Blocked on missing information |
| `ready-for-agent` | Well-specified; suitable for AI-assisted implementation |
| `ready-for-human` | Requires human judgment or domain expertise |
| `wontfix` | Out of scope or intentionally declined |

---

## License

[Apache License 2.0](https://github.com/batnam/rochallor-loyalty/blob/main/LICENSE)

---

> Built for regulated financial domains. Not affiliated with any specific bank or financial institution.
