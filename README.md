# Rochallor Loyalty Platform

> A flexible, config-driven loyalty engine for retail digital banks — built as a satellite domain to a Host Bank Platform.

[![Version](https://img.shields.io/badge/version-1.0.0-blue)](https://github.com/batnam/rochallor-loyalty/releases/tag/v1.0.0)
[![License](https://img.shields.io/badge/license-Apache%202.0-green)](https://github.com/batnam/rochallor-loyalty/blob/main/LICENSE)
[![Java](https://img.shields.io/badge/Java-25-orange)](https://openjdk.org/releases/25/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.x-brightgreen)](https://spring.io/projects/spring-boot)
[![Build](https://img.shields.io/badge/build-Gradle%209.5-blue)](https://gradle.org/)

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

## Start with a task

For a prebuilt stack, [run a packaged release](docs/guides/release.md). The service archive includes all seven executable JARs and a local Compose configuration.

New to the platform? [Run your first points transaction](docs/guides/first-transaction.md) on an isolated host. Create a rule, approve it with a second identity, enroll a customer and replay one 50,000 VND purchase. Verify that each balance stays at 50 and the customer has one earned entry.

| I need to… | Guide | Result to check |
|---|---|---|
| Run a Program or respond to a customer | [Operator](docs/guides/operator.md) | Trace a purchase to the right Program, decision and ledger entry. |
| Deploy a bank profile or recover a service | [Maintainer](docs/guides/maintainer.md) | Validate the configuration, check migrations, trace pending work and reconcile before reopening. |
| Connect a bank channel or payment provider | [Integration](docs/guides/integration.md) | Test identity, map a purchase, reverse part of it and handle uncertain payment outcomes. |
| Change business rules or extend the platform | [Customization](docs/guides/customization.md) | Compare six purchases before and after a cap change, then plan evidence, rollout and rollback. |
| Develop a bank classifier | [Choose an SDK](docs/guides/bank-sdks.md) · [Build a module](docs/guides/bank-module.md) · [Roll out and recover](docs/guides/bank-module-rollout.md) | Grant two grocery classifiers, compare them and verify the 50-point limit across versions. |

The examples label the environments separately. Base Compose accepts synthetic test identities. The bank lab exercises protected access with a provider fixture. Neither supplies production credentials.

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

Start with [the whole system](docs/architecture.md) for the seven services, data owners, request paths, recovery boundaries and optional SDKs. [Where the SDKs fit](docs/guides/bank-sdks.md#where-the-sdks-fit) follows the bank adapter and the approved classifier through one purchase.

The seven Spring services communicate over REST and Kafka. Core, Earning, Redemption and
Campaign each own a logical database on one PostgreSQL instance in Compose. Bridge and both
BFFs have no application database. [Rochallor Engine](docs/guides/workflow-engine.md)
runs independently with its own PostgreSQL instance. It tracks rule activation and dispatches
third-party voucher settlement jobs to the Java SDK worker in Redemption. Each bank profile runs in its own deployment.

| Flow | Service path |
|---|---|
| Earn | Bank adapter → Kafka ingress → Bridge → Earning → Core |
| Customer closure, refunds and fraud alerts | Bridge → Core |
| Redemption | Mobile BFF → Redemption → Core for holds and settlement. Redemption calls the bank, partner or Campaign for fulfillment. |
| Voucher callback | Partner → Bridge → Kafka → Redemption → Rochallor Engine → Redemption worker → Core |
| Rule activation | Admin BFF → Core → Earning. Core reconciles linked decisions with Rochallor Engine. |
| Customer reads | Mobile BFF → Core, Redemption or Campaign |
| Employee operations | Admin BFF → Core, Earning, Redemption or Campaign |

Admin BFF serves [Policy Studio](docs/dsl/business-policies.md). In the optional
[extension lab](docs/supporting-artifacts/extension-lab.md), Earning can call a private
WebAssembly runner and Core can coordinate a rule approval with a workflow engine.
The bank checker decides the request. Core verifies the decision and Earning applies the rule.

See the full [C4 model](https://github.com/batnam/rochallor-loyalty/tree/main/docs/c4) for system context, container topology, and per-service component views.

---

## Services

| Service | Port | Bounded Context(s) | Responsibility |
|---|---|---|---|
| `loyalty-core` | 8081 | Membership + Ledger | Identity, consent, tier history, ledger, holds, refunds, approvals and workflow outbox |
| `loyalty-earning` | 8082 | Earning | Rules, policy simulation, facts, module grants, caps and recoverable per-program delivery |
| `loyalty-redemption` | 8083 | Reward + Fulfillment | Versioned quotes, inventory, redemption, payout reconciliation and voucher recovery |
| `loyalty-campaign` | 8084 | Campaign + Drawing | Campaigns, drawing budgets, entry limits and scheduled winner selection |
| `loyalty-integration-bridge` | 8085 | Integration | Ingress gateway, bank-event translation, velocity anomaly detection |
| `loyalty-mobile-bff` | 8090 | _(aggregator)_ | Customer identity, membership, rewards, redemption and order status |
| `loyalty-admin-bff` | 8091 | _(aggregator)_ | Policy Studio, program-scoped employee operations, approvals and fraud alerts |

---

## Tech Stack

| Layer | Technology |
|---|---|
| Language | Java 25 |
| Framework | Spring Boot 4.x, Spring MVC |
| Database | PostgreSQL 16, four Loyalty databases and a separate Engine database |
| Workflow | Rochallor Engine v1.3.1 from GHCR, workflow-sdk-java 1.1.3 from Maven Central |
| Messaging | Apache Kafka with KRaft in the lab |
| Build | Gradle 9.5.1 (Kotlin DSL) + Flyway migrations |
| Distributed Lock | ShedLock |
| Testing | JUnit Jupiter, Testcontainers, WireMock (unit/integration) |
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
docker compose -f src/docker-compose.yml up --build
```

This starts all seven services, PostgreSQL, Kafka and the released Rochallor Engine image.
Check `docker compose -f src/docker-compose.yml ps -a` for healthy `workflow-db` and
`rochallor-engine` services and a successful `workflow-init` exit. The publisher verifies
two rule versions and one voucher workflow. The base deployment omits the payment,
voucher and IAM simulators. Keep the local stack on a trusted development host.
Admin BFF serves [Policy Studio](http://localhost:8091/policy-studio/index.html). The page loads on bare Compose. Its API calls need a gateway or browser fixture to supply `userId` and `roles`, as in `e2e/policy_studio.cjs`.
The [operator guide](docs/USER-GUIDE.md) distinguishes local fixtures from bank IAM.
Run each command block from the repository root in a fresh shell. Check service health before use.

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

Stop the development stack first with `docker compose -f src/docker-compose.yml down` to free the ports.

```bash
cd e2e
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
pytest -v
```

The harness resets the `rochallor-loyalty-e2e` project. It starts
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
| [OpenAPI — Mobile BFF](docs/openapi/loyalty-mobile-bff.yaml) | 21 operations, including seven v2 customer routes available with bank IAM |
| [OpenAPI — Admin BFF](docs/openapi/loyalty-admin-bff.yaml) | 38 operations, including policy, module and workflow controls |
| [Bank profiles and operations](docs/deployments/README.md) | Lab setup, eligibility, identity, controls, reconciliation, failure drills and packaging |
| [Deployment tools](https://github.com/batnam/rochallor-loyalty/tree/main/deployment) | Profile compiler, Compose overrides, AWS templates, load test and recovery plans |
| [Bank adapter API](docs/openapi/bank-adapter.yaml) | Reference payout and lookup contracts |
| [OpenAPI — Internal](https://github.com/batnam/rochallor-loyalty/tree/main/docs/openapi/internal) | 4 service specifications |
| [AsyncAPI — Ingress](docs/asyncapi/loyalty-ingress.yaml) | Bank-side Kafka event contracts |
| [AsyncAPI — Internal](https://github.com/batnam/rochallor-loyalty/tree/main/docs/asyncapi) | Per-service internal topic contracts |
| [Earning Rule DSL v1](docs/supporting-artifacts/sample-dsl-library.md) | Decision tables, JSON Schema and seven examples |
| [Policy Studio and DSL v2](docs/dsl/business-policies.md) | Typed formulas, approvals, event-time selection, caps and recovery |
| [Rochallor Engine](docs/guides/workflow-engine.md) | Deploy, version, customize and recover rule and voucher workflows |
| [Extension lab](docs/supporting-artifacts/extension-lab.md) | Bank Module SDK, workflow modes, prerequisites and rollback |
| [Verification report](docs/supporting-artifacts/extension-verification.md) | Measured A/B/C results, image IDs and limits of the lab |
| [API Catalogue](docs/supporting-artifacts/api-catalogue.md) | Cross-service API reference |
| [Event Catalogue](docs/supporting-artifacts/event-catalogue.md) | Kafka topics, message schemas and planned notifications |
| [Data Catalogue](docs/supporting-artifacts/data-catalogue.md) | Table schemas, relationships, retention |
| [Threat Model](docs/supporting-artifacts/threat-model.md) | STRIDE analysis |
| [Test Strategy](docs/supporting-artifacts/test-strategy.md) | Unit / integration / E2E coverage approach |
| [User Guide](docs/USER-GUIDE.md) | Role-based starting points, operator workflows, request examples and status reference |

Full docs site: **[batnam.github.io/rochallor-loyalty](https://batnam.github.io/rochallor-loyalty)**

---

## Design Principles

Eight load-bearing decisions that shape the platform:

1. **Data ownership.** Each stateful service owns its schema and migrations. Other services use APIs and events.
2. **Domain events.** Banks map native events to the versioned Loyalty ingress contract.
3. **Append-only Ledger** — corrections are compensating entries; the ledger is the source of truth for all point movements.
4. **Two-phase redemption** — separates transient `point_reservation` state from permanent ledger entries.
5. **Anti-Corruption Layers** — all external systems (Payment Hub, Customer Service, partners) accessed only through internally-owned adapters.
6. **Independent approval.** Core retains the maker, checker, proof fingerprint, target revision and application state. A workflow instance cannot authorize a change.
7. **Availability.** The 99.95% objective needs sustained measurements and operational acceptance.
8. **Configuration.** The [extension lab](docs/supporting-artifacts/extension-lab.md) exercises bank-authored WebAssembly functions and optional workflow routing with Chrome. Use [Policy Studio and DSL v2](docs/dsl/business-policies.md) for typed earning expressions, governed releases and per-grant recovery terms. Program provisioning and tier ladders still use reviewed migrations.

---

## Project status

The default stack seeds one program. Separate bank labs exercise A with one, B with three and C with two.
Eligibility in bank deployments uses the transaction time. By default a purchase before enrollment earns
zero even if delivered later. Exceptions need both a deployment allowance and an approved policy effective at
purchase time. Each program retains its own target and grant history. Refunds use actual capped grants.
The employee application is served by Admin BFF at `/policy-studio/index.html`.

The [19 December 2026 verification report](docs/supporting-artifacts/extension-verification.md)
records the following results on synthetic data. The extension run is separate from the default CI jobs.

| Suite | Recorded result |
|---|---|
| Java and Python | 369 service tests and 35 contract, deployment and simulator checks passed |
| Bank Integration SDK 1.0.0 | 68 passed, 16 skipped according to profile capabilities |
| Common E2E and bank profiles | 60 common, 6 profile and adapter, 12 multi-program and 15 access control cases passed |
| Bank Module SDK 0.1.0 and workflow lab | 3 SDK tests and 108 extension cases passed across A/B/C |
| Operations | Four-database restore and Bank B worker and broker recovery drill passed |

The revocation drill deliberately leaves one unresolved earn per bank. Normal release reconciliation
requires zero discrepancies. Independent bank testing of the module package and cashback
exception routing (WF-T08) remain open.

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
