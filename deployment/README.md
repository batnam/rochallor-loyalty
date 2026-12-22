# Deployment tools

Run commands from the repository root. The [bank lab guide](../docs/deployments/README.md)
contains the sample profiles, required environment variables and rollout checks.
The base stack lives in [src/docker-compose.yml](../src/docker-compose.yml).

## Find a tool

| Task | Entry point |
|---|---|
| Validate a bank profile or render a Compose override | [profiles/bank_profile.py](profiles/bank_profile.py) reads the [schema and sample profiles](../docs/deployments/). |
| Run four Earning replicas in an isolated lab | Render the profile with `--capacity` and apply [compose/capacity-ports.yml](compose/capacity-ports.yml) last. See the [capacity settings](../docs/deployments/README.md#optional-earning-capacity-profile). |
| Prepare PostgreSQL and Kafka on AWS | [infrastructure/aws/](infrastructure/aws/README.md) contains CloudFormation templates, RDS checks and the Kafka topic tool. |
| Publish workflow definitions | The Compose job `workflow-init` runs [workflows/publish.py](workflows/publish.py) against the versioned [workflow definitions](../workflows/). |
| Run a bank classifier | [module-runner/](module-runner/) builds the private WebAssembly worker used in the [extension lab](../docs/supporting-artifacts/extension-lab.md). |
| Investigate an alert | [monitoring/signals.py](monitoring/signals.py) defines thresholds and owners for the [lab exporter](../e2e/lab_signals.py). |
| Compare orders with a bank statement | [reconciliation/settlement.py](reconciliation/settlement.py) compares frozen extracts and records review cases. It never changes money or points. |
| Plan the 24-hour load test | [performance/soak.md](performance/soak.md) covers sizing, prerequisites, the short trial and acceptance criteria. |
| Rehearse a failure | [disaster-recovery/](disaster-recovery/README.md) covers regional failover and cross-region recovery in a separate window. |
| Package a tested lab | [packaging/release.py](packaging/release.py) verifies reports, image IDs and the SDK. The [GitHub release script](../.github/scripts/package_release.py) packages the seven service JARs and both SDKs. |
| Run offline checks | [tests/](tests/) contains the Python tests and the [Kafka topology test](infrastructure/aws/README.md#offline-validation). |

## Check a checkout

Use Python 3.12 in a virtual environment. These checks validate Bank A and print
the load plan without starting services or sending events.

```sh
python -m pip install -r deployment/requirements.txt
python -m unittest discover -s deployment/tests -v
python deployment/profiles/bank_profile.py docs/deployments/bank-a/profile.json --bank bank-a
python deployment/performance/soak.py --seconds 86400
```

Keep generated lab bundles under `deployment/build/`. Git ignores this directory.
