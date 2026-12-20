# Loyalty end-to-end tests

## Policy regression

`test_policy.py` runs in the standard suite and checks preview, approval, real Kafka delivery, refunds and shared facts. The optional browser check uses the running isolated stack, Chrome and `playwright-core`. The test injects a synthetic read-only identity for calls to the local gateway.

```bash
E2E_KEEP_STACK=1 python -m pytest -q
npm install --no-save --prefix "${TMPDIR:-/tmp}/loyalty-ui" playwright-core
NODE_PATH="${TMPDIR:-/tmp}/loyalty-ui/node_modules" node policy_studio.cjs
```

Use the [operator instructions](../docs/dsl/business-policies.md) to exercise the editor. Each full run resets its dedicated Compose project.

To check delayed replies with Chrome alone, run these commands from `e2e/`. The test loads the local Studio page and supplies simulated API responses. It checks edits, overlapping previews and Program changes without credentials or a running gateway.

```bash
npm install --no-save --prefix "${TMPDIR:-/tmp}/loyalty-ui" playwright-core
NODE_PATH="${TMPDIR:-/tmp}/loyalty-ui/node_modules" node policy_studio_previews.cjs
```

Pytest starts seven Spring Boot services, PostgreSQL, Kafka, Rochallor Engine with private storage, WireMock and a test Payment Hub.
The test Payment Hub keeps a separate statement. A proxy injects failures at service boundaries. All test customers, accounts,
payments and provider references are synthetic.

## Run from the repository root

Use Python 3.12, Docker and Compose v2. Stop any other stack using the published ports first.

```sh
cd e2e
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -r requirements.txt
python -m pytest -v --tb=short
```

The harness resets **only** the `rochallor-loyalty-e2e` project with `down -v`, builds images,
starts the containers and waits for every service to report HTTP 200 and `UP` at
`/actuator/health`. WireMock must serve its mappings. Teardown removes the test volumes.
Run `test_full_flow.py` in order on fresh data. This file shares a member, base rule and balance.
The welcome bonus test loads the published `docs/dsl/examples/welcome-bonus-onetime.json` through Admin,
then posts two separate 10-unit purchases. Expect 20 qualifying and 1020 redeemable points in total
above the starting balances. The second purchase earns only the base grant.
The Payment Hub forwards the original journey to WireMock. Fault scenarios use a synthetic
customer and a separate SQLite volume. Inspect `GET http://127.0.0.1:9301/statement/{customerId}`
for booked instructions and request counts, including bookings made before a simulated disconnect.
The stub stores synthetic accounts for replay checks. Never send it real bank data.

| Variable | Behaviour |
|---|---|
| `E2E_KEEP_STACK=1` | Keep the test project and volumes after pytest exits for inspection. |
| `E2E_ASSUME_RUNNING=1` | Skip lifecycle commands and use an already running, fresh E2E stack. |
| `E2E_ALLOW_RESTART=1` | Permit the migration rehearsal and allow crash tests to kill and restart Redemption on a pre-started, disposable E2E stack. The default managed run already owns its stack. |
| `E2E_IMAGE_REPORT` | Optional path for the seven image IDs and Git revision on a managed run. Requires clean committed lab sources and the deployment dependencies. |
| `E2E_HOST` | Host for published HTTP ports, default `localhost`. |
| `E2E_KAFKA_BOOTSTRAP` | Kafka host listener, default `localhost:29092`. |

To inspect a retained stack and then clean it up, run these commands from `e2e/`.

```sh
export E2E_WIREMOCK_MAPPINGS="$PWD/wiremock/mappings"
docker compose -p rochallor-loyalty-e2e --project-directory ../src -f ../src/docker-compose.yml -f docker-compose.e2e.yml logs --no-color
docker compose -p rochallor-loyalty-e2e --project-directory ../src -f ../src/docker-compose.yml -f docker-compose.e2e.yml down -v
```

## Financial reconciliation

Run the suite with `E2E_KEEP_STACK=1`, then run `python reconcile.py` twice before cleanup.
CI compares the two reports. The script reads the E2E databases, Core projections and the
independent Payment Hub statement. It exits with code 1 for unexplained differences. Run it
after workers settle. A changing snapshot while transactions are in flight is inconclusive.

- Match each payout by order ID, including amount, currency, recipient, receipt and request
  count. The isolated Payment Hub self-test uses a reserved synthetic customer outside this check.
- Match each saga to the reservation, debit, stock, terminal event and idempotency key. Recompute
  available points and tier from ledger entries and live holds. Investigate any unsent outbox rows.
- The deliberately unreadable receipt stays with Payments Operations. Voucher Operations receives
  the late delivery. Refunds include intentional wrong-customer, currency, precision, over-refund
  and conflicting replay cases. Investigate each unexpected case before accepting a run.
- For mismatches, preserve the statement, order, saga, reservation and ledger IDs. Stop affected
  submissions and compare the bank evidence before resuming. Never repair a mismatch by resending
  a payment, releasing an unresolved hold, editing a ledger row or resetting an idempotency key.

The E2E-only proxy on loopback port 9302 pauses one successful Core response. Tests kill Redemption
after the hold, bank booking, Core debit and outbox insert. The latter checks a persisted pending
event before restart and a broker acknowledgment afterwards. Kafka consumers deduplicate by event ID.
The migration tests run the old and new SQL inside a separate schema and roll back the transaction.

## Coverage

- The Admin BFF creates draft rules and rewards. Activation returns HTTP 202. A different operator
  confirms the change with a synthetic BEP reference. Tests cover rejection, role checks, duplicate
  decisions and drafts archived before approval.
- The Mobile BFF enrols customer 90001, whose generated loyalty member ID differs. Checks include
  terms acceptance, tier, expiring points, pagination, opt-out and reactivation.
- Kafka ingress drives card spend, term deposits and reversals. Tests verify exact clawback,
  partial source caps, dry-run totals and the fraud alert read by Fraud Ops.
- Redemption covers synchronous cashback, the signed voucher webhook, timeout compensation,
  tier boost, unavailable providers, idempotency, stock and scheduled sweepstakes selection.

The E2E overlay shortens reservation and drawing timers, lowers the velocity threshold and mounts
a Flyway fixture limiting term-deposit points to 30 per day. These settings apply only to the test
project. Production gateway authentication, BEP verification and external settlement are outside
this local suite.

## Repeat a bank lab build

Use a clean checkout and a fresh output directory outside the source folders. From the repository
root, in the activated Python environment, run the following on a disposable host.

```sh
python -m pip install -r e2e/requirements.txt -r deployment/requirements.txt -r simulators/requirements.txt
mkdir -p reports
E2E_IMAGE_REPORT="$PWD/reports/images.json" E2E_KEEP_STACK=1 python -m pytest e2e --junitxml=reports/e2e.xml
python e2e/reconcile.py > reports/settled.json
python e2e/reconcile.py > reports/repeated.json
diff -u reports/settled.json reports/repeated.json
python e2e/lab_signals.py > reports/signals.json
python e2e/restore_drill.py > reports/restore.json
python sdk/package.py
python e2e/run_profiles.py --with-sdk --image-lock reports/images.json --reports reports/profiles
python e2e/run_profiles.py --multiprogram --image-lock reports/images.json --reports reports/banks
npm install --no-save --prefix "${TMPDIR:-/tmp}/loyalty-ui" playwright-core
export NODE_PATH="${TMPDIR:-/tmp}/loyalty-ui/node_modules"
E2E_POLICY_BROWSER=1 python e2e/run_profiles.py --controls --image-lock reports/images.json --reports reports/controls
python e2e/run_profiles.py --ops-smoke --image-lock reports/images.json --reports reports/load
```

Keep the default stack quiescent until the restore check completes. Use the cleanup commands
above from `e2e/` afterwards. Profiles use separate projects with disposable data. The three
journeys submit yesterday's pre-enrollment purchase twice and then refund it. Expect no
grants and a `NO_POINTS` receipt. B and C additionally interrupt the second program, refund
and recover only the missing work. The access suite verifies restricted readers, independent
checker approval, lost-response recovery, account ownership, step-up and settlement.

Each bank journey tests changing the catalogue price while an accepted payout is pending,
rejecting a stale quote and replaying the original order. It also switches one program from
shadow to live and back, then replays the original events in reverse order. Controls cover
concurrent makers, re-enrollment and reverification. With Chrome installed and
`E2E_POLICY_BROWSER=1`, controls also compare the standalone and embedded editor with scoped
employee credentials. The embedding page is a fixture. Omitting the flag skips this browser case.

The Bank B smoke test stops one worker with outstanding grants and restarts the broker with
acknowledged events queued. It verifies 212 input events and 318 grants. Report observed
latency and drain time separately. A short demonstration cannot establish a sustained SLA.
[Operations and release instructions](../docs/deployments/README.md) cover the bundle and limitations.

## Bank modules and workflow

The ordinary suite requires `workflow-init` to publish the checked-in definitions.
It checks rule reconciliation and verifies the real Engine step history for issued,
declined and expired vouchers. See [Engine operations](../docs/guides/workflow-engine.md).

Follow the [extension lab runbook](../docs/supporting-artifacts/extension-lab.md). The separate `--extensions` matrix requires Chrome, the SDK archive and the same pinned GHCR Engine image. It uses disposable profiles and intentionally stops the runner and restarts services.

Keep the extension reports separate from the journey and controls reports. Schedule one
suite at a time for a given bank because its local ports overlap. The final revocation
drill leaves one held source per profile. Verify the saved decision, balances and
receipts twice. Any other discrepancy requires investigation. The ordinary release
checks still require a clean reconciliation.
