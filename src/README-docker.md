# Running the platform locally with Docker

The base deployment runs seven Loyalty services, a single KRaft Kafka broker,
four Loyalty databases on PostgreSQL and [Rochallor Engine](../docs/guides/workflow-engine.md)
with its own PostgreSQL database. Use an isolated host and synthetic data.
For prebuilt Loyalty applications, follow [Run a packaged release](../docs/guides/release.md).

## Start everything

```bash
cd src
docker compose pull workflow-db rochallor-engine workflow-init
docker compose up -d --build
docker compose ps -a
docker compose logs workflow-init
```

The first run builds the seven Java 25 applications. Gradle resolves the workflow
worker SDK 1.1.3 from Maven Central. Docker pulls the pinned Engine v1.3.1 image
from GHCR. No Engine checkout or local compilation is required.

Check that `workflow-db` and `rochallor-engine` are healthy. The publisher
`workflow-init` should exit with code 0 after verifying `loyalty-rule` v1 and v2
and `loyalty-voucher` v1. Rerun the comparison with
`docker compose run --rm --no-deps workflow-init`. Preserve outstanding instances
if the check reports a version mismatch.

## Services & ports

| Service                      | URL (host)              |
|------------------------------|-------------------------|
| loyalty-core                 | http://localhost:8081   |
| loyalty-earning              | http://localhost:8082   |
| loyalty-redemption           | http://localhost:8083   |
| loyalty-campaign             | http://localhost:8084   |
| loyalty-integration-bridge   | http://localhost:8085   |
| loyalty-mobile-bff           | http://localhost:8090   |
| loyalty-admin-bff            | http://localhost:8091   |
| Postgres                     | localhost:5432 (loyalty/loyalty) |
| Kafka (host clients)         | localhost:29092         |

Inside the network, services talk to each other by name (`loyalty-core:8081`, …)
and to infra at `postgres:5432` / `kafka:9092`. Core, Redemption and the
publisher reach `rochallor-engine:8080` on the private workflow network. Engine
connects to `workflow-db:5432` on a separate storage network. Neither endpoint is
published to the host. Use `docker compose exec -T rochallor-engine wget -qO- http://127.0.0.1:8080/readyz` to check readiness.

## Choosing a stack

- **Development.** Admin BFF serves [Policy Studio](http://localhost:8091/policy-studio/index.html). The page loads on bare Compose. Its API calls need a gateway or browser fixture to supply `userId` and `roles`, as in `e2e/policy_studio.cjs`. This stack seeds Program 1, observes its rule activations and uses current membership for the default earning path.
- **Bank profiles.** The [profile harness](../docs/deployments/README.md) enables event-time selection and requires explicit rule workflow routes. The `--controls` run adds synthetic IAM, program scope and proof verification.
- **Extensions.** The [separate lab](../docs/supporting-artifacts/extension-lab.md) adds the private module runner, a fault proxy and a simulated BPM. It reuses the base Engine service.

For a service launched on the host alongside Compose, use `KAFKA_BOOTSTRAP_SERVERS=localhost:29092`. Port 9092 is the broker's container listener.

## Common commands

```bash
docker compose up -d --build          # start detached
docker compose logs -f loyalty-core   # tail one service
docker compose build loyalty-earning  # rebuild one image
docker compose down                   # stop and keep pgdata and workflow-data
docker compose down -v                # delete both volumes in a disposable project only
```

## Notes

- The four JPA services (core, earning, redemption, campaign) create their own schema
  via Flyway on startup; the databases only need to exist (created by
  `docker/postgres-init.sql`).
- All seven services expose `/actuator/health`. Compose checks PostgreSQL and Kafka before
  starting dependents. Wait for application health as well before accepting traffic.
- The development project has no payment or voucher simulators. Run the [E2E suite](../e2e/README.md)
  on free ports for payment faults, voucher webhooks and reconciliation. Never attach real bank accounts.
- [Profile runs](../docs/deployments/README.md) create separate loopback-only projects with synthetic
  credentials. Each run removes its own volumes. A configured Core pins its bank, source, zone and
  program registry. Preserve its data and use reviewed migrations to change those values.
