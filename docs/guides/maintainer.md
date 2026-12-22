# Deploy, monitor and recover the services

**For service maintainers.** Start by choosing which environment to run. All commands assume the repository root, Bash and an isolated test host. The sample bank profiles accept `environment=lab` only. A bank deployment still needs its own infrastructure, verified identity, private service links, secret distribution, backups and operational acceptance.

## 1. Choose the right environment

For sustained load, first review the [capacity profile](../deployments/README.md#optional-earning-capacity-profile)
and the [24-hour run checklist](https://github.com/batnam/rochallor-loyalty/blob/main/deployment/performance/soak.md).
Running `python deployment/performance/soak.py --seconds 86400` only prints a plan. See the
[managed database and Kafka runbook](https://github.com/batnam/rochallor-loyalty/blob/main/deployment/infrastructure/aws/README.md)
and the separate [failover and recovery plan](https://github.com/batnam/rochallor-loyalty/blob/main/deployment/disaster-recovery/README.md).

| Purpose | Entry point | What happens to data |
|---|---|---|
| Learn the APIs or debug one purchase | [Base Compose walkthrough](first-transaction.md) | Uses a separate project name. One seeded Program and current membership lookup. Keep its PostgreSQL volume if you need the data. |
| Test payments, refunds and provider failures | `python -m pytest e2e` with the E2E dependencies below | Resets its dedicated project and volumes at startup. Adds a test Payment Hub, fault proxy and WireMock. |
| Validate a bank profile | `python e2e/run_profiles.py --bank bank-a` | Creates an isolated project with synthetic credentials and removes its volumes on exit. Uses purchase-time membership. |
| Test BEP, IAM, multi-Program enrollment or recovery | [Bank lab matrix](../deployments/README.md#run-the-isolated-bank-labs) | Use a clean checkout, fresh reports and the same seven service image IDs across runs. |
| Deploy Engine or inspect an outstanding job | [Rochallor Engine runbook](workflow-engine.md) | Preserve `workflow-data` as well as the Loyalty volume. |
| Test a bank classifier or workflow failover | [Extension lab](../supporting-artifacts/extension-lab.md) | Adds a private runner and extra dependencies. Some scenarios deliberately interrupt services. |

Use one deployment per bank. Keep database volumes, broker access, identity namespaces, provider credentials and business calendars separate. A Compose project name isolates resources, but two projects may still compete for host ports or local image tags. Reserve the host for a build when verifying a release.

## 2. Prepare the tools and validate the profile

For local service builds use JDK 25 and the checked-in Gradle wrappers. The Docker build uses a JDK in its build stage. For these tools use Python 3.12, Docker with Compose v2, `curl` and `jq`. The bank runner requires Compose support for `!override`.

```bash
java -version
docker compose version
WORK=$(mktemp -d)
python3.12 -m venv "$WORK/venv"
source "$WORK/venv/bin/activate"
python -m pip install -r deployment/requirements.txt -r e2e/requirements.txt
python -m unittest discover -s deployment/tests -v
```

Start with the profile closest to your integration. The default profiles select a single default Program. The multi-Program runner provisions additional Programs in its own fixtures.

| Profile | Identity and business time | Ingress examples | Payout in base profile |
|---|---|---|---|
| [A](../deployments/bank-a/profile.json) | CIF, VND, Asia/Ho_Chi_Minh | Kafka | Synchronous, requires a reachable test Payment Hub and lookup |
| [B](../deployments/bank-b/profile.json) | RETAIL UUID, USD, America/New_York | REST and webhook | Disabled. Callback adapter available in the simulator lab. |
| [C](../deployments/bank-c/profile.json) | BRANCH text, THB, Asia/Bangkok | SOAP and SFTP | Disabled. Batch adapter available in the simulator lab. |

Validate and render A. The explicit `--bank` must match the file. Use a private working directory for rendered files and reports.

```bash
BANK=bank-a
PROFILE="docs/deployments/$BANK/profile.json"
python deployment/profiles/bank_profile.py "$PROFILE" --bank "$BANK" --render > "$WORK/$BANK.json"
jq -r '.services["loyalty-earning"].environment.SPRING_APPLICATION_JSON' \
  "$WORK/$BANK.json" | jq '.earning'
jq -r '.secrets[] | sub("^env:";"")' "$PROFILE"
```

Expect Program ID `1`, code `RDB_REWARDS` and `event-time-targets=true`. The last command lists the required environment variable names. Inject synthetic secrets through a private lab environment. For A they are `BANK_A_SELECTION_KEY`, `BANK_A_VOUCHER_KEY` and `BANK_A_CASHBACK_KEY`. Avoid printing the expanded configuration.

```bash
docker compose -f src/docker-compose.yml -f "$WORK/$BANK.json" config --quiet
```

A successful exit confirms Compose interpolation and structure. The override selects service settings. It cannot provision the bank gateway, populate a new tier ladder, enable IAM by itself or create a live provider. For example, A references `http://payment-hub:8080`, which base Compose does not supply. Run this managed lab for a working integration.

```bash
python e2e/run_profiles.py --bank bank-a
```

For all three profiles, a controlled release build and report verification, follow the [profile and packaging sequence](../deployments/README.md). A mismatch in bank ID, zone, Program code, currency or effective date warrants a configuration review before startup. Never repoint a different bank at an existing volume.

## 3. Check the service boundaries

Source settings live under `src/loyalty-<service>/src/main/resources/application.yml`. The local base file is `src/docker-compose.yml`. The generated profile uses `SPRING_APPLICATION_JSON`. When debugging overrides, check the final setting on the receiving service rather than editing the same key in multiple places.

| Service | Lab port | Required connections and first check |
|---|---:|---|
| Rochallor Engine | Private | `workflow-db`, `workflow-init` and the private endpoints used by Core and Redemption. Check readiness and definition versions. |
| Core | 8081 | `loyalty_core`, Kafka, Earning and Redemption. Verify Program, terms, tier ladder, business zone and enrollment. |
| Earning | 8082 | `loyalty_earning`, Kafka and `CORE_BASE_URL`. Confirm active source, rules, policy limits and queue age. |
| Redemption | 8083 | `loyalty_redemption`, Kafka, Core, Campaign and enabled providers. Verify payout lookup and voucher configuration before accepting orders. |
| Campaign | 8084 | `loyalty_campaign`, Kafka and `SELECTION_HMAC_SECRET`. Preserve the signing secret during an active draw. |
| Integration Bridge | 8085 | Kafka, Core identity resolution where required, mapped sources and `VOUCHER_WEBHOOK_HMAC_SECRET` for callbacks. Check rejected messages. |
| Mobile BFF | 8090 | Core, Redemption, Campaign and protected customer context. Check a permitted balance and an out-of-scope denial. |
| Admin BFF | 8091 | Core, Earning, Redemption, Campaign and employee context. Verify the correct Program catalogue and checker restrictions. |

Each stateful service owns one database and its Flyway migrations. Supply `DB_URL`, `DB_USER` and `DB_PASSWORD` separately. The five Kafka participants use `KAFKA_BOOTSTRAP_SERVERS`. Host-side clients use `localhost:29092` in base Compose. Containers use `kafka:9092`. Use service DNS names between containers. Inside a container, `localhost` refers to that container.

For protected routes, configure [IAM and provider verification](integration.md). Check keys for enabled extensions separately. Restrict internal APIs, databases, broker and management ports to trusted networks. Keep production values out of Compose samples, generated reports and command history.

## 4. Verify startup and migrations

For the base walkthrough, keep the original `LAB` project name. These read-only checks target its local database user. In another environment, use approved read access to the corresponding databases.

```bash
docker compose -p "$LAB" -f src/docker-compose.yml ps -a
docker compose -p "$LAB" -f src/docker-compose.yml logs workflow-init
for service in core earning redemption campaign; do
  docker compose -p "$LAB" -f src/docker-compose.yml exec -T postgres \
    psql -X -v ON_ERROR_STOP=1 -U loyalty -d "loyalty_$service" -c \
    "SELECT current_database(), version, success
       FROM flyway_schema_history WHERE version IS NOT NULL
       ORDER BY installed_rank DESC LIMIT 1"
done
```

Compare the installed migrations against the [data catalogue](../supporting-artifacts/data-catalogue.md#10-flyway-migrations) and the exact release. The current base migration heads are Core V28, Earning V16, Redemption V12 and Campaign V5. Profile or test locations can add migrations. On checksum errors, preserve the error and compare the applied file with the release artifact. Never alter a migration that has already run to make the check pass.

Follow the [upgrade reconciliation checks](consistency.md) before reopening writes. For a pending drawing entry, match its program, drawing, member, saga and original key to the Redemption order. Verify the Core debit before confirming a commit through [entry settlement](../openapi/internal/loyalty-campaign.yaml). Cancel only after confirming that the reservation was released. A missing HTTP reply alone cannot establish the outcome.

Verify connectivity in increasing order of impact.

1. Confirm PostgreSQL, Kafka, Engine and its database are healthy, `workflow-init` exited successfully, migrations completed and each `/actuator/health` returns `UP`.
2. Read the Program and rule catalogue through the intended BFF. Confirm correct identity scope and expected terms. Verify that missing credentials fail in protected mode.
3. Run a synthetic opt-in, a simulation, a settled purchase and one replay. Check the receipt and movement count. Use a fresh test identity.
4. In the provider lab, exercise a partial refund, a timeout followed by lookup, a decline and a duplicate callback. Reconcile independent evidence before permitting further traffic.

## 5. Trace a stuck event

Use this diagnostic on the same local lab as the [first purchase](first-transaction.md). `EVENT` holds the original purchase ID. The query reports state and timestamps without extracting customer payloads, authentication data or raw requests. Restrict log output to the incident window.

```bash
docker compose -p "$LAB" -f src/docker-compose.yml exec -T postgres \
  psql -X -v ON_ERROR_STOP=1 -U loyalty -d loyalty_earning -v event="$EVENT" <<'SQL'
BEGIN READ ONLY;
SELECT event_id, source, occurred_at, received_at, resolution, next_resolution
FROM earn_event_log WHERE event_id = :'event';
SELECT program_id, rule_id, state, evaluated_at
FROM policy_decision WHERE event_id = :'event' ORDER BY program_id;
SELECT program_id, processed_at, pending_request IS NOT NULL AS final_pending, next_attempt
FROM idempotency_key WHERE event_id = :'event' ORDER BY program_id;
COMMIT;
SQL
```

| Finding | What to inspect next |
|---|---|
| No source row | Verify settled status, adapter journal, broker acknowledgement, consumer group and ingress DLQ. Check the correct bank and original ID. |
| Source unresolved or `PLANNED` | Inspect membership history and missing facts per Program. A saved final request can retry without a new membership lookup. Already confirmed Programs stay complete. |
| `WAITING_FACTS` with no final key | Inspect the decision API for confirmed partial grants and delivery state. A final key is unnecessary while another group waits. |
| `final_pending=true` | Check Core connectivity, request receipt and next scheduled retry. Leave the stored payload and cap usage intact. |
| `TARGETS` and a final key | Check `final_pending` independently, especially in compatibility mode. Verify the actual receipt and outbox. |
| `NO_ELIGIBLE_MEMBERS` | Verify membership at the applicable time. A no-target receipt differs from a zero-grant receipt for an eligible Program. |

```bash
docker compose -p "$LAB" -f src/docker-compose.yml logs --since=10m --tail=100 \
  loyalty-integration-bridge loyalty-earning loyalty-core
```

Inspect these logs in a restricted console. Share only redacted excerpts. Restore the failed dependency and allow the scheduled worker to retry. Avoid setting status flags by hand or resetting an entire consumer group for a single event.

## 6. Monitor and reconcile

The sample thresholds in `deployment/monitoring/signals.py` are lab triggers. Choose production thresholds with the service owners. The lab exporter reports alerts locally.

| Trigger at or above | Owner | First response |
|---|---|---|
| Outbox age 60 s | Integration | Check the broker and unsent rows. Confirm broker acknowledgement before clearing the incident. |
| Unresolved source age 60 s | Earning | Inspect the snapshot, membership evidence and delivery per Program. |
| One expired hold, manual cashback or late voucher | Core, Payments or Rewards respectively | Check the reservation and independent provider status. Preserve uncertain orders. |
| One settlement difference or approval in review | Operations | Stop affected payouts or changes. Record a case and owner. |
| One blocked decision in five minutes | Identity | Inspect scope, decision proof binding and audit evidence. |
| One unhealthy dependency or a BFF probe of 1,500 ms | Platform | Check connectivity, health, connection pools and consumer lag. |

**Disposable E2E project only.** Free the host ports first. The managed suite resets its own volumes even with `E2E_KEEP_STACK=1`. The flag keeps the project after the tests. Do not run these commands against a shared bank deployment.

```bash
E2E_KEEP_STACK=1 python -m pytest -q e2e
python e2e/lab_signals.py
python e2e/reconcile.py
python e2e/reconcile.py
```

Stop new writes before reconciliation, leaving the services needed for reads available. Confirm both runs agree. Some failure tests deliberately leave operational alerts. For a bank-specific statement extract, independent closure and evidence retention, follow [settlement and exception handling](../deployments/README.md#investigate-a-stopped-flow). When done with the default E2E lab, run the following from the repository root. This command keeps named volumes.

```bash
E2E_WIREMOCK_MAPPINGS="$PWD/e2e/wiremock/mappings" \
  docker compose -p rochallor-loyalty-e2e --project-directory "$PWD/src" \
  -f "$PWD/src/docker-compose.yml" -f "$PWD/e2e/docker-compose.e2e.yml" down
```

## 7. Upgrade or roll back

| Phase | Maintainer action | Exit check |
|---|---|---|
| Before deployment | Record Git revision, seven application image IDs, Engine digest, workflow versions, profiles, adapter and SDK digests, applied migrations, topic positions, outstanding orders, approvals and held grants. Take protected backups and rehearse restore. | A second operator can locate artifacts, restore data and reproduce opening totals. |
| Prepare | Pause intake and new payouts. Drain safe work. Preserve remaining orders, reservations, deduplication keys, pending outbox rows and original workflow routes. | Backlog is accounted for and statement cutoff recorded. |
| Apply | Rehearse migrations against an isolated copy. Deploy compatible consumers and internal services before enabling new producer behavior. Verify gateway identity and provider access. | Schema, authorization, test credit, replay, refund and reconciliation checks pass. |
| Resume | Enable one agreed Program first. Watch queue age, duplicate postings, provider status and ledger totals before expanding. | Owners accept the evidence. |
| Stop or revert | Pause affected traffic on a scope leak, duplicate debit, missing receipt or unexplained mismatch. Keep the current compatible worker for pending requests. Revert binaries only if they can read the current schema and messages. | Original orders reconcile and outstanding items have owners. If compatibility fails, keep writes paused and use a reviewed forward repair. |

On the paused disposable default suite, `python e2e/restore_drill.py` checks four databases in a temporary PostgreSQL container. Back up and restore `workflow-db` separately. Compare instance IDs and states with the linked rule cases and orders before resuming workers. The application drill also excludes broker offsets, ShedLock leases and live cutover. A bank recovery plan also needs those dependencies, external statements and independent authorization to resume.

Drain prior Core writers and deploy V28 to every instance **before** Redemption V12.
The latter requeues exhausted pre-dispatch cashback orders with no known hold or decision.
Confirm that the order is fenced in Core, no payout was recorded and inventory returned
once. Preserve all fences on rollback. Do not let old Core writers bypass them.
For accepted card events keep an [independent source archive](integration.md#4-deliver-replay-and-reverse)
and record its checkpoint with the reconciled backup.
