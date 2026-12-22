# Policy Studio, Bank Module SDK and workflow lab

Use disposable Host Bank profiles and synthetic identities. The extension lab is separate from the release gate for the seven services. It has no production route or credentials. See [measured results and rollout decisions](extension-verification.md) for the verified versions and remaining limits.

## Approval responsibilities

| Stage | Accountable party | Required evidence |
|---|---|---|
| Proposal | BEP maker, verified by IAM and scoped by Admin BFF | Program, rule ID, immutable revision, policy fingerprint and submission key |
| PENDING | Independent checker via BEP | Authorization bound to maker, checker, request, decision, Program, payload and target version |
| APPLYING | Core | Verified decision fingerprint. The same checker retries with the original evidence after losing a response. |
| APPLIED | Core and Earning | One matching activation receipt at the rule owner. Compare with the transaction result. |
| REJECTED | Core | Verified rejection and no activation |
| REVIEW | Operations | Preserve the case and investigate conflicting receipts or stale content before resubmission |

The engine coordinates one WAIT for the result. The current BEP flow owns decisions during observation. A timer cannot approve a request. Cancellation, a missing link or ambiguous evidence requires reconciliation. Pause new proposals for the affected Program. Keep pending work with its original owner.

## Lab acceptance budgets

These are engineering thresholds for the synthetic experiment, subject to Host Bank validation. Run the same cases with routing off, observing and coordinating. Collect the maximum number waiting, the time to submit, the time to reconcile, and elapsed service time per request as a local cost proxy. No currency figure is inferred.

- With six concurrent proposals, p95 submission time must be below five seconds. Drain all six within 30 seconds of the last decision. An unresolved request is overdue after four seconds in the accelerated lab.
- After connectivity returns, reconcile the affected case within 30 seconds. No duplicate activation or ledger discrepancy is allowed. A normal earn must be visible within 20 seconds during an outage.
- Compare the same synthetic card events for correct balances while the engine is disabled, observing and coordinating. Report the measured latency alongside the existing Bank B load drill. Hardware saturation, live BPM availability and monetary cost remain deployment-specific.

## Running the experiment

Use a separate Docker project for each profile. The harness creates them and removes their volumes.
Install Chrome, Docker Compose with support for `!override` and Python 3.12.
Run from a clean, committed Loyalty checkout. The lab uses the same [released Engine and workflow files](../guides/workflow-engine.md) as the base stack.

```sh
python3.12 -m venv /tmp/loyalty-lab
. /tmp/loyalty-lab/bin/activate
python -m pip install -r e2e/requirements.txt -r e2e/requirements-extensions.txt -r deployment/requirements.txt -r simulators/requirements.txt
python sdk/bank-module-sdk/package.py
docker compose -f src/docker-compose.yml pull rochallor-engine workflow-db workflow-init
python e2e/run_profiles.py --extensions --reports /tmp/extension-reports
```

Add `--bank bank-b` for a single three-Program run.
The harness unpacks the SDK outside the tree and executes its tests, starts the seven real services,
PostgreSQL, Kafka, a private Wasm runner and the pinned Rochallor Engine image. A lab proxy injects
faults. IAM, BEP shell and the alternative bank BPM use synthetic fixtures. Two Chrome sessions
use the embedded Studio. Missing Chrome fails the run. Keep credentials and unredacted browser
traces out of reports. The resulting JSON and JUnit files describe this lab only.

## Routing and recovery

Set `bank.workflow.key` on Admin BFF and Core through a secret store. Core's
`bank.workflow.rochallor` and `bank.workflow.bpm` are trusted gateway base URLs.
Keep providers private. Use distinct `bank.workflow.rochallor-key` and `bank.workflow.bpm-key` credentials for the two outbound routes.
The fixture credential is separate from all service keys. Production requires authenticated transport and separate deployments.
The voucher worker uses the Java SDK on the private Engine network. The rule REST adapter uses instance start, search by business key, instance details, history
and a signal. REST makes these reads and fault injection testable with the existing HTTP client.
The rule definition uses WAIT and END only. It has no worker job. The independent voucher definition uses SERVICE_TASK and the Java 1.1.3 worker SDK.

An administrator with Program scope sends `PUT /programs/{programId}/workflows` with
`{"mode":"OBSERVE","owner":"ROCHALLOR","version":1}`. Publish the matching
`loyalty-rule` definition first. It must have the WAIT step `decision` followed by
END `done`. The publisher verifies versions 1 and 2 for pinning checks. The extension fixture alone adds version 3 with a four-second interrupting timer.

| Mode | Effect on new proposals |
|---|---|
| OFF or missing bank profile route | Existing Core approval only. Base Compose falls back to observation for Program 1 unless explicitly routed. |
| OBSERVE | Record the outbox item in the proposal transaction. Continue when the engine is down. |
| COORDINATE | Require a verified live WAIT at the assigned provider before the initial checker decision. |
| PAUSED | Reject new submissions. Existing cases keep their original mode, definition and owner. |

Keep `bank.workflow.allow-coordination=false` until the Program has passed operational review.
The lab opts in explicitly. Core also requires a reconciled APPLIED observation for that Program.
Use `BPM` only against a compatible adapter. Never redirect an open case on outage.
When retrying a proposal, preserve the original `Idempotency-Key` and `expectedVersion`.
A new proposal after rejection needs a fresh key. The old key resolves the original outcome.

Inspect `GET /programs/{programId}/workflows/{requestId}` through Admin BFF. An unrouted request returns `404 NO_WORKFLOW`. Compare Core's `decision` with the provider reconciliation `state`. The default `bank.workflow.alert-seconds` is 3,600. The lab sets it to four. An overdue alert grants no decision rights.

| State | Next check |
|---|---|
| `QUEUED` | Restore connectivity. The outbox retains the proposal. |
| `STARTING` | Search by the original business key, including closed instances. Never send a second start after an ambiguous response. |
| `WAITING` | Verify the pinned instance and WAIT step. After a lost signal, check step history. For `APPLYING` the original checker can retry with the same proof. |
| `MATCHED` | Check the final Core decision. For `APPLIED` verify the Earning receipt on the pinned rule and revision. |
| `REVIEW` | Pause new proposals, preserve the IDs and inspect ambiguous links, cancellation, unexpected history or conflicting receipts. Reconcile before reopening. |

A missing workflow service key also blocks new coordinated submissions with `WORKFLOW_PAUSED`. Restore credentials for the existing provider. Keep the owner, definition version and request unchanged.

## Bank Module SDK 0.1.0

For a guided example, [choose the appropriate SDK](../guides/bank-sdks.md), [build a custom classifier](../guides/bank-module.md) and [verify an award and rollback](../guides/bank-module-rollout.md).

The sample merchant category predicate could be enumerated in DSL. The additional capability
is a bank-owned, separately versioned algorithm whose internal logic stays outside the policy.
Choose the narrowest mechanism that fits.

| Mechanism | Data and resources | Latency and stop procedure |
|---|---|---|
| DSL v2 | Typed, bounded expressions over available facts | Local evaluation. Replace the policy under approval. |
| Observation connector | Allowlisted field, type, unit, Program and service key | As-of snapshot, optional bounded fetch. Withdraw the source grant. |
| Module function | Wasm built from WAT, one MCC input, typed group and reason | One local HTTP call per evaluation. Retire or revoke the specific Program grant. |

The first module contract supports CARD_SPEND only. Binary size is limited to 16 KiB,
requests to 32 KiB and each call to 10,000 fuel. The private non-root runner has a
read-only filesystem, no external network, 128 MiB, half a CPU and a 32-process limit.
Earning sets 200 ms connect and 500 ms read timeouts. Use 500 ms as the lab execution
budget and 20 seconds for a normal earn. Fuel and elapsed time are recorded per decision.
The runner logs only the digest of successfully classified packages. Comparing the count before and after revocation checks that historical reads and replays generate no new classifications. The single runner is a shared failure domain. Capacity sizing, signing and provenance
policy, resource isolation between untrusted tenants, an independent security assessment
and bank UAT are prerequisites for a real pilot.

Set `bank.modules.key` on Admin BFF and Earning, `bank.modules.runner` and
`bank.modules.runner-key` on Earning and the matching `RUNNER_KEY` on the private runner.
These are separate secrets. Only Earning calls the runner. Use the README in the distributed
archive to build and verify the sample. The digest covers code, vectors, identity, permissions,
labels and limits. Earning verifies locally submitted packages again at the runner.

A campaign manager submits the package through BEP. A separate checker approves and an
administrator grants it to the selected Program. A new Program needs a separate decision. A blocked review retains its actor, Program, operation, digest and service error code in the Earning audit trail.
A changed binary or contract needs a new version. Use the approved reference in an earning
rule and obtain an independent rule activation. Compare two granted versions on the same
samples before scheduling the successor. Keep the original cap epoch unless an explicit
reset has been approved.

RETIRE prevents new references. REVOKE prevents execution. Check dependent rules and
outstanding cases first. A timeout holds affected benefits, including shared competitors.
Independent groups may settle once. Recovery uses the original frozen target. A revoked
version stays under review. To roll back, approve a successor referencing a known good grant.
Inspect old results by event and Program using stored evidence. Do not execute retired code
to reconstruct history.

The final drill deliberately retains one unresolved event after revocation. Expect one
`unresolved earn source` warning and compare the held decision, both balances, grant totals
and receipts twice. Any additional difference blocks reopening. This exception belongs only
to the destructive lab drill. The normal release reconciliation must remain clean.
