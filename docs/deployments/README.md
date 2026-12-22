# Bank deployment profiles

Each deployment serves one bank. Its databases, Kafka, identities and operating calendar are isolated.
The three sample profiles use synthetic data in a lab. A valid profile describes the requested
configuration. Connector certification, identity checks and production credentials require separate evidence.

## Workflow infrastructure

Each bank runs its own [Rochallor Engine and database](../guides/workflow-engine.md).
The base Compose file declares `workflow-db`, the pinned GHCR image and the one-shot
`workflow-init` publisher. Verify all three definitions before accepting new orders.
Use a dedicated database, private network and authenticated ingress per bank. Store
the Engine database backup alongside the recovery plan for the four application databases.

Bank profiles set `BANK_WORKFLOW_OBSERVE_PROGRAM=0`. Select a rule route explicitly
after configuring the protected Admin BFF. The profile leaves the independent Redemption
worker enabled for new third-party vouchers. Payment and partner endpoints still need
bank configuration.

## Configuration inventory

Paths start in `src/loyalty-<service>`. Each service reads `src/main/resources/application.yml`.
The deployment team owns ports, internal service URLs, Kafka bootstrap servers, database coordinates
and secret injection. Keep those environment-specific values outside the bank profile. The four
stateful services use `DB_URL`, `DB_USER`, `DB_PASSWORD` and Flyway. The five Kafka participants
use `KAFKA_BOOTSTRAP_SERVERS`. The BFFs call internal HTTP endpoints.

| Service | Owner | Current settings, types and consumers | Defaults and constraints to check |
|---|---|---|---|
| Core | Membership and Ledger | `program` and `tier` tables supply numeric ID, string code, qualifying metric, expiry months and thresholds. `core.reservation.default-ttl-seconds` is an integer. Expiry, tier and terms jobs use cron strings. | V2 seeds program 1, `RDB_REWARDS`, rolling 12 months, expiry 24 months. Qualifying years, cohort expiry and cron jobs use the business zone with UTC fallback. Ledger timestamps stay UTC. |
| Earning | Rewards policy | `earning.default-program-id` is a long read by `EarnEventConsumer`. `CORE_BASE_URL` routes member lookups and batch grants. Rules and caps live in PostgreSQL. | Default ID 1. YAML also declares a program code. V2 seeds earn sources. `CapWindow` uses local business days and months with UTC fallback. DSL `perAmount` uses the source currency unit. |
| Redemption | Payments Operations | `CORE_BASE_URL`, `CAMPAIGN_BASE_URL`, `PAYMENT_HUB_BASE_URL`, `VOUCHER_PARTNER_BASE_URL` are URLs. Reservation TTL is seconds. Cashback key is a secret. Retry delay is an ISO duration and max checks is an integer. | Default program ID 1. `CashbackProcessor` uses VND if v1 omits currency. `CashbackRecovery` defaults to 10 checks 30 seconds apart. Missing account key blocks new cashback. Compose supplies a local test key. |
| Campaign | Campaign Operations | `campaign.default-program-code` is copied to new campaigns by `CampaignService`. Drawing uses a cron string and a secret from `SELECTION_HMAC_SECRET`. | Defaults 1 and `RDB_REWARDS`. V3 aligns the sample program code. Campaigns persist scheduled instants. Do not change the secret for a drawing in progress. |
| Integration Bridge | Integration | `bridge.topics` contains topic strings. `bridge.payment` maps provider types to earn sources. Velocity limits are integers. Voucher authentication uses `VOUCHER_WEBHOOK_HMAC_SECRET`. | v1 schemas accept numeric customer IDs. Card spend and payments allow USD and VND. Check each source contract before enabling a currency or connector. |
| Mobile BFF | Mobile and IAM | `CORE_BASE_URL`, `REDEMPTION_BASE_URL`, `CAMPAIGN_BASE_URL` route HTTP calls. `SERVER_PORT` is an integer, default 8090. | The local fixture accepts numeric CIF. With IAM enabled use the seven v2 operations, bearer and matching identity headers. Resolve ownership and scope separately from the payout account. |
| Admin BFF | Operations and IAM | Same backend URLs plus `EARNING_BASE_URL`. Port defaults to 8091. Admin operations take program or resource IDs and actor context. | IAM supplies actor, roles and programs. Supplying actor or role query parameters in protected mode is forbidden. A live rollout needs bank identity and proof verification. |

The base Compose file sets service DNS names. The E2E overlay overrides TTL, polling, velocity
and two caps. `e2e/config.py` reserves program 1 and customer 90001 for the v1 journey.
Use those values only to check backwards compatibility. Keep the numeric customer ID distinct
from the generated membership ID. Never use a payout account as a customer key.

### Upgrade and access checks

Compare Flyway history against the [data catalogue](../supporting-artifacts/data-catalogue.md) in each database. The current versions are Core V28, Earning V16, Redemption V12 and Campaign V5. Drain previous Core writers and in-flight reserve calls and deploy Core V28 everywhere before Redemption V12. Verify existing grants, partially delivered targets, reward prices and open approvals before enabling new writes.

Check Core V26 allocations for open holds and Core V27 reviews for previously posted awards. Preserve unmatched voucher callbacks and pending drawing deliveries in Redemption. Campaign V5 leaves entries in open drawings pending. Reconcile those entries against the original sagas and Core outcomes before winner selection can resume.

| Boundary | Deployment check |
|---|---|
| Protected Mobile | Test opt-in, opt-out, balance, transactions, eligible rewards, placement and order status with the same verified identity. Bind step-up to the accepted quote and account. |
| Protected Admin | Check the actor, role and program independently. Expose Policy Studio through the authenticated gateway. Confirm a rule submission retry returns its original request. |
| Trusted Core evidence | Configure separate `bank.expiry.notice-key` and `bank.identity.reverification-key` values for the notice and identity providers. Verify the receipt against the original cohort or closure. |
| Optional modules | Admin and Earning share `bank.modules.key`. Only Earning calls the private runner using `bank.modules.runner-key`. Verify the selected program grant, version and digest. |
| Rule workflow route | Admin and Core share `bank.workflow.key`. Configure independent provider credentials and observe a matched approval before coordination. Preserve the route on open requests. |

The [extension lab](../supporting-artifacts/extension-lab.md) adds the module runner, protected routes and a workflow fault proxy. Never include service credentials in browser requests or reports.

## Validate and render a lab profile

Use Python 3.12 in a virtual environment. From the repository root, run the commands below.
The explicit bank ID protects against rendering a profile into the wrong deployment.

```sh
python -m pip install -r deployment/requirements.txt
python -m unittest discover -s deployment/tests -v
python deployment/profiles/bank_profile.py docs/deployments/bank-a/profile.json --bank bank-a --render > /tmp/bank-a.json
docker compose -f src/docker-compose.yml -f /tmp/bank-a.json config --quiet
```

The last command requires the environment variables named by the profile. Supply them from the
lab secret store. The generated overlay holds Compose interpolation expressions and no secret
values. Avoid printing resolved Compose configuration. Keep each bank in a separate deployment.
Use `--bank bank-b` or `--bank bank-c` and the corresponding profile path for the other labs.

| Fields in [profile v1](profile.schema.json) | Owner and meaning |
|---|---|
| `bankId`, `environment`, `version`, `zone` | Deployment team. Bank namespace, lab environment, integer schema version and IANA business zone. |
| `identity`, `channels`, `currencies` | Integration team. Source namespace and external format, ingress protocols, currency to minor-unit exponent. |
| `programs` | Product. Unique integer IDs and codes, currency and effective date. The first program supplies legacy defaults. |
| `payout`, `operations` | Payments Operations. Enabled flag, adapter mode, lookup, endpoint, read timeout and polling delays in seconds. Escalate to the owner on the first scan after max checks. |
| `security`, `secrets` | IAM. Auth mechanism, role source, approval protocol and environment references. Only the relevant service receives each secret reference. |

[Bank A](bank-a/profile.json) targets the synchronous test Payment Hub. [Bank B](bank-b/profile.json)
and [Bank C](bank-c/profile.json) disable payout unless the runner adds a synthetic callback or batch adapter.
The override supplies service inputs through Spring application JSON. Security modes and channel
lists describe connector requirements. They do not configure a real gateway. Each base profile selects a default program. The lab runner can provision
one, three and two programs respectively. Changing a profile alone does not migrate program data or certify a bank connection.

### Optional Earning capacity profile

For a fresh, isolated lab, add `--capacity` when rendering the bank profile. The example
uses Bank B and its normal secret references. Keep the last override so each Earning
replica gets a separate loopback port. Docker Compose must support `!override`.

```sh
python deployment/profiles/bank_profile.py docs/deployments/bank-b/profile.json \
  --bank bank-b --capacity --render > /tmp/bank-b-capacity.json
docker compose -p capacity-b -f src/docker-compose.yml -f /tmp/bank-b-capacity.json \
  -f deployment/compose/capacity-ports.yml config --quiet
docker compose -p capacity-b -f src/docker-compose.yml -f /tmp/bank-b-capacity.json \
  -f deployment/compose/capacity-ports.yml up -d
docker compose -p capacity-b -f src/docker-compose.yml -f /tmp/bank-b-capacity.json \
  -f deployment/compose/capacity-ports.yml port --index 1 loyalty-earning 8082
```

| Setting | Standard bank profile | Capacity profile |
|---|---:|---:|
| Earning replicas | 1 | 4 |
| `loyalty.earn.translated.v1` partitions | Broker default | 12 |
| Core and Earning outbox batch size | 100 | 400 |
| Earning consumer session timeout | 12,000 ms | 6,000 ms |
| Earning heartbeat interval | Kafka default | 1,500 ms |

The `translated-topic` job creates the topic on the lab broker or verifies that it already
has 12 partitions. Both Bridge and Earning wait for a successful exit. If the count differs,
the job stops without altering the topic. Changing partition counts can move a customer's
events across partitions and break their ordering. Use a new isolated lab or plan a migration
that drains existing records and verifies consumer offsets before resuming traffic.

The local broker still uses one replica per partition. Killing an Earning worker tests
consumer reassignment. Measure its effect on end-to-end p95 and consumer lag separately
from steady traffic. A six-second session timeout alone cannot guarantee recovery within
ten seconds. To return to one worker, stop the capacity deployment and render the ordinary
profile without the port override. Keep existing topics and offsets intact.

## Customer identity and migration

Core V10 backfills one `CIF` row per distinct v1 customer and preserves existing memberships.
The v1 HTTP and Kafka boundaries require a non-negative int64 CIF. Before an upgrade,
check for negative historical CIFs and resolve those mappings with the bank before moving traffic.
Keys allocated for opaque identities are private to the platform. Only the v2 route may resolve them.
The internal key is independent of the generated member ID. Canonical non-negative numeric CIFs
keep their original number. Other identifiers receive a negative sequence value. The original
string is matched exactly within its namespace. There is no case folding or removal of leading zeros.
A configured deployment binds its bank ID, identity source, format and business zone in Core V11. Back up the mapping
with the member data. Changing or removing the bound identity requires an explicit migration.

Only trusted internal callers should access Core's identity endpoints. The lab Mobile routes take
`X-Identity-Source` and `X-External-Customer-Id`. Only opt-in registers a new identity.
Admin lookup requires an existing member-read role. The Bridge resolves the same pair for
`loyalty.ingress.v2`. Keep original event IDs across the migration. Investigate the v2 DLQ before
replaying missing identities. Treat the envelope and the DLQ as restricted customer data.

For opaque customer keys, Redemption retrieves the external pair before submitting to
`POST /v2/disbursements`. The bank adapter must check account ownership before booking.
A separate test beneficiary registry exercises this check. Preserve order IDs during recovery.
On rollback, stop v2 ingestion, keep the mapping and preserve pending orders for reconciliation.
Never pass a generated negative key to a v1 bank payout endpoint.

## Money at connector boundaries

Use integer `amountMinor` plus `currency` on v2 ingress and v2 cashback rewards. A refund is the
amount of that individual refund. For example, 12.34 USD becomes 1234 and 5000 VND stays 5000.
The configured currency list restricts both versions. No FX conversion is performed. THB uses v2 exclusively.
The v1 purchase and reversal contracts retain their original major-unit meaning. Their values must be
exactly representable as positive signed int64 minor units. Cross-version replay is tested with a numeric CIF
by comparing the two independently translated messages before checking the final balance.

The Bridge converts to an exact decimal for the existing DSL. `perAmount` remains in currency units.
The interpreter applies the tier multiplier and rounds once per matching row. Core records the
original minor-unit amount. Redemption V6 snapshots the payout unit before sending. Legacy integer
VND rewards can be used with an external identity because VND has scale zero. The Payment Hub
receives `orderId`, `source`, `externalId`, `accountNumber`, `amountMinor` and `currency` on its v2
endpoint. Its status lookup still uses the order ID. No account numbers are returned in reports.

## Verification and rollback

For a lab deployment the reviewed profile supplies the expected program IDs, codes and currency
settings. Core checks IDs and codes against its local program registry. V12 pins the active program
list, currencies and effective dates on the first configured start. A changed policy requires a reviewed
data migration. The matrix also compares each running service's profile to the generated configuration.
Core keeps the tier ladder, terms and expiry policy. The profile compiler feeds the matching default
to Earning, Redemption and Campaign. The profile tests compare the program codes returned by each
service. Provision the approved registry before changing a program ID or code. The base samples use the seeded registry. Each bank profile
resolves membership at the transaction’s `occurredAt` instant. When first preparing a target,
Earning selects rules currently `ACTIVE` whose effective window covers that instant. A rule archived
before the first evaluation is excluded. After a snapshot is saved, retries use its original rules. A purchase
made before enrollment earns no points in that program even when the bank first sends it after
enrollment. Duplicate deliveries and refunds cannot create a grant. Earning stores the target
list and rule versions before delivery. Review gaps in historical data before retrying an unresolved source.
The standard bank profile sets a 12-second Earning session timeout. Unconfigured consumers retain the Kafka default.

The bank overlays enable an additional Flyway location in Campaign and Redemption. On fresh
catalogues it archives the unchanged demonstration rewards and campaign, and voids the empty
sample draw. The ordinary local stack keeps the original v1 fixtures. A populated deployment
needs an inventory review before enabling a profile. Do not apply a different profile to the
same data volume as a rollback strategy.

Run the following only on disposable E2E infrastructure. Install both Python requirements files.
The script starts a fresh `loyalty-lab-<bank>-<random>` Compose project with loopback ports and
**removes that project's volumes** on exit. It builds the images once and compares seven image IDs
before each test. It creates synthetic
lab secret values in the child process environment. Do not pass real credentials.

```sh
python -m pip install -r deployment/requirements.txt -r e2e/requirements.txt
python e2e/run_profiles.py --bank bank-a
python e2e/run_profiles.py
```

Run the normal E2E suite separately to compare the legacy v1 events with v2 replays. For profiles
B and C the matrix expects a rejection before any payout. Successful local synchronous disbursements
with USD and THB in the unrestricted test harness only verify money handling.

## Run the isolated bank labs

Keep the following Kafka loopback ports free for the selected profile. The harness
sets the advertised listener and test client together. The base stack keeps port 29092.

| Profile | Journey and simulator runs | Controls and extensions |
|---|---:|---:|
| Bank A | 20092 | 21092 |
| Bank B | 25092 | 26092 |
| Bank C | 30092 | 31092 |

Use a clean checkout, Python 3.12 in a virtual environment, JDK 25, Docker and Compose with
`!override` support. Run from the repository root. Use a fresh reports directory for each build.
The first command below supplements the dependencies installed above.

```sh
python -m pip install -r simulators/requirements.txt
python sdk/package.py
python e2e/run_profiles.py --with-sdk --reports reports/profiles
python e2e/run_profiles.py --multiprogram --image-lock reports/profiles/bank-a.json --reports reports/banks
python e2e/run_profiles.py --controls --image-lock reports/profiles/bank-a.json --reports reports/controls
python e2e/run_profiles.py --ops-smoke --image-lock reports/profiles/bank-a.json --reports reports/load
python deployment/packaging/release.py --reports reports/banks --controls reports/controls --include-images deployment/build/lab
```

For a first transaction, run the multiprogram command with `--bank bank-a` and check the Bank A
report for a single payment, 500 spendable points, 800 qualifying points and no reconciliation
issues. Run all three banks before packaging. Switching banks changes the profile, adapter and
transport fixtures. The platform image IDs must stay fixed.

For each bank, verify that the late purchase, duplicate delivery and refund leave the newly joined program at zero. A no-target receipt covers the entire purchase. A zero-grant receipt belongs to a specific program. Compare each program independently during recovery.

The controls run configures both BFFs, Core and Redemption with `bank.iam.base-url` and
`BANK_IAM_SERVICE_KEY`. The enrollment, employee, approval and step-up proofs come from a
disposable lab provider. The fixture endpoint has a separate credential. The legacy local stack
accepts test identity headers. Keep it off untrusted networks. A partner needs an authenticated
gateway, protected service links, secret rotation and its own authority for identity, account
ownership, step-up and approval. A decision response exposes only `approval-<id>`. Retry an
interrupted activation with the original proof and checker. Inspect `REVIEW` before resubmitting.

The load exercise uses two synthetic customers, two Earning workers and short bursts. It kills
one worker with outstanding grants, checks completion before restarting it, restarts Kafka with queued events and
compares ledger totals. Separate the interruption window from normal latency. This sample
cannot establish sustained capacity or availability.

The release command checks committed sources, the SDK, profiles, adapter checksums, paired
journey and controls reports, and seven local image IDs. It packages the lab sources, SDK,
bank profiles and reports. The optional image archive contains the seven services for the
build host's platform. Keep the manifest separately and verify its SHA-256 entries before use.
For a rerun use the same clean Git revision, load the archive with `docker image load -i images.tar`,
install the packaged SDK and Java adapter under the build locations used above and pass the
manifest to `--image-lock`. Infrastructure images and development tools are separate prerequisites.
A lab bundle has no production approval.

**Rebuilding after contract changes.** Rebuild the SDK before running the bank suites. Use a new report directory and output bundle for each commit. Reports from another commit, a different SDK digest or another set of service images cannot attest to the current bundle. Compare the manifest to the checked-out API contracts, DSL examples, schema and [Flyway scripts](../supporting-artifacts/data-catalogue.md#10-flyway-migrations).

## Investigate a stopped flow

For the ordinary local suite, use `E2E_KEEP_STACK=1 python -m pytest e2e` on a disposable host.
This suite recreates the fixed `rochallor-loyalty-e2e` project. Stop writers after it finishes.
Run `python e2e/lab_signals.py` for local routing and `python e2e/reconcile.py` for evidence.
The thresholds and owners are in `deployment/monitoring/signals.py`. These commands do not page people.

| Signal | Initial check and recovery |
|---|---|
| Unhealthy dependency or slow BFF | Check the failing service's health and pool availability. Repeat probes after recovery. |
| Outbox or unresolved source age | Inspect unsent rows and the source event's target snapshot. Restore the consumer and verify each receipt before replay. |
| Expired hold, manual payout or late voucher | Trace the same order, reservation and ledger source. Check the independent statement before releasing points. Never create a replacement order for an unknown outcome. |
| Approval in review or blocked decisions | Check actor, program, draft revision and activation receipt. Preserve the audit trail and exclude credentials from reports. |
| Settlement difference | Stop affected payouts, retain the extract and assign an owner. Require an independent reviewer and matching clean evidence to close. |

On a configured bank lab, run `e2e/settlement_export.py --bank BANK --zone ZONE` with
the project's matching E2E environment and save the result outside the repository. The export
checks Core's deployment identity. Compare the frozen extract with
`python deployment/reconciliation/settlement.py extract.json --cases cases.db --owner operator`. Keep the
SQLite history and each original snapshot. After correction, use a new clean extract, a
different owner and `--close CASE_ID --evidence REFERENCE`. This records review only.
Never edit past ledger rows.

Use `python e2e/restore_drill.py` on the paused default project to restore four dumps in an
isolated PostgreSQL container. The script checks row counts, table checksums and reconciliation
against the original projections and bank. It removes its temporary container. It excludes
ShedLock leases, broker offsets and service cutover. For rollback, pause intake, check schema
compatibility, preserve deduplication and in-flight workers, and reconcile before resuming.
Keep payouts paused if the old version cannot read the current schema.
