# Deploy and operate Rochallor Engine

Rochallor Loyalty 1.0.0 runs **Rochallor Engine as its own service**. It keeps workflow history, waits for a result and dispatches settlement jobs. Core remains responsible for approvals, reservations and the points ledger. Redemption owns inventory, partner evidence and order status.

Start here if you run a deployment, change a workflow or need to explain a pending voucher. For a first local run, use the [prebuilt release](release.md). For a bank rollout, also read the [bank deployment profile](../deployments/README.md).

## What runs where

```mermaid
flowchart TB
    subgraph Apps["Loyalty services"]
        C["Core · rule approval and ledger"]
        R["Redemption · voucher relay and SDK worker"]
        R -->|Commit or release a reservation| C
    end
    subgraph Private["Private workflow network"]
        P["workflow-init · one-shot publisher"]
        E["rochallor-engine · v1.3.1"]
        P -->|Publish and verify versions| E
    end
    D[("workflow-db · PostgreSQL 16")]
    F["Versioned JSON definitions"] --> P
    C -->|Start, inspect history, signal decision| E
    R -->|Start, signal outcome, poll for jobs| E
    E -->|History, waits and job state| D
    E -.->|Commit or release job| R
```

| Component | Source and responsibility |
|---|---|
| `rochallor-engine` | [Engine v1.3.1](https://github.com/batnam/rochallor-engine/releases/tag/engine-v1.3.1). Compose pulls `ghcr.io/batnam/rochallor-engine:v1.3.1` pinned to the multi-platform digest in [src/docker-compose.yml](https://github.com/batnam/rochallor-loyalty/blob/main/src/docker-compose.yml). |
| `workflow-db` | Engine's PostgreSQL database `workflow` on the private `workflow-storage` network, with the named volume `workflow-data`. Only Engine connects to it in the running stack. The four Loyalty databases remain on `postgres`. |
| `workflow-init` | [Publisher](https://github.com/batnam/rochallor-loyalty/blob/main/deployment/rochallor-engine/publish.py) on Python 3.12. Reads the [workflow files](https://github.com/batnam/rochallor-loyalty/tree/main/workflows) mounted read-only, checks each deployed version and exits. |
| Core | `WorkflowRelay` uses the `WorkflowEngine` port and `RochallorEngineAdapter` to find, start, inspect and signal rule instances over REST. |
| Redemption | `RochallorVoucherAdapter` uses REST for instance operations and the [Java worker SDK 1.1.3](https://github.com/batnam/rochallor-engine/releases/tag/sdk-java-v1.1.3) for polling, handling and acknowledging jobs. The worker runs inside Redemption. |

The Loyalty release contains the Java dependency, publisher and workflow files. Docker pulls the released Engine image. No Engine checkout, Go toolchain or local Engine build is needed on any deployment host.

## Start and verify

From a Loyalty checkout, use the same project name and Compose file on every command. The build step compiles the seven Loyalty applications. For the extracted release, run `docker compose up -d` in its directory and replace `docker compose -f src/docker-compose.yml` with `docker compose` below.

```bash
docker compose -f src/docker-compose.yml config --quiet
docker compose -f src/docker-compose.yml pull workflow-db rochallor-engine workflow-init
docker compose -f src/docker-compose.yml up -d --build
docker compose -f src/docker-compose.yml ps -a workflow-db rochallor-engine workflow-init
docker compose -f src/docker-compose.yml logs workflow-init
docker compose -f src/docker-compose.yml exec -T rochallor-engine wget -qO- http://127.0.0.1:8080/readyz
```

Wait for two healthy services and `workflow-init` in `Exited (0)`. Its log should contain all three lines below. Application health alone cannot confirm that the correct definitions are available.

```text
Verified loyalty-rule v1
Verified loyalty-rule v2
Verified loyalty-voucher v1
```

Recheck a running deployment after a restart or a configuration change. Run one publisher at a time. A second run against matching versions leaves them unchanged.

```bash
docker compose -f src/docker-compose.yml run --rm --no-deps workflow-init
docker compose -f src/docker-compose.yml exec -T rochallor-engine wget -qO- \
  http://127.0.0.1:8080/v1/definitions/loyalty-voucher/versions/1
```

The publisher checks versions in numeric order. Only a missing version (HTTP 404) triggers a publish. Engine assigns the version. The publisher reads it back and fails on a gap, an unexpected number or different content. If it fails, stop new workflow intake, check the selected bank and release, and compare the stored definition with the corresponding JSON file. Preserve active instances and their history.

## Rule activation

The files `workflows/rule-activation/v1.json` and `v2.json` both use `loyalty-rule`. A case waits at `decision` until Core sends the verified result. Core pins the owner, definition version, business key and first wait execution. Earning owns the activation receipt. A completed instance alone cannot activate a rule.

| Route | What the operator sees |
|---|---|
| `OFF` | No new workflow for that Program. An explicit route overrides the Compose default. |
| `OBSERVE` | The checker can proceed during an outage. The relay compares the decision, receipt and workflow history later. Base Compose uses this for Program 1 with v1. |
| `COORDINATE` | Core requires a live, matching wait before accepting the first decision. Enabling this requires `BANK_WORKFLOW_ALLOW_COORDINATION=true` and a previous observed, applied and matched approval in the same bank and Program. |
| `PAUSED` | New rule proposals are blocked. Existing cases stay with their assigned owner and version. |

The bank profile renderer sets `BANK_WORKFLOW_OBSERVE_PROGRAM=0`. Set an explicit route for each participating Program through the [protected Admin BFF](../supporting-artifacts/extension-lab.md). Start with observation and test a rejected proposal as well as an approved one. The bank BPM option requires a gateway implementing the same instance and history contract. These routes apply only to rule activation.

After [your first points transaction](first-transaction.md), use a read-only session on `loyalty_core`. On a busy system, filter by the approval request ID.

```sql
SELECT w.request_id, w.program_id, w.mode, w.owner, w.definition_version,
       w.instance_id, w.state, a.status AS approval, w.last_error
FROM rule_workflow w
JOIN approval_request a ON a.approval_request_id = w.request_id
ORDER BY w.request_id DESC LIMIT 10;
```

For an approved observation, expect `APPLIED` and eventually `MATCHED`. A rejected decision can also match. A queued request has no instance yet. For `START_UNKNOWN`, search by the original business key and compare history before taking action. For `REVIEW`, preserve evidence and pause new work on that route. Do not manually start a replacement instance.

## Third-party voucher settlement

A customer can receive HTTP 202 while a reservation is held. Use the returned redemption ID to look up the original order. A retry must reuse its idempotency key.

```mermaid
flowchart TD
    A["Reserve points and allocate stock"] --> B["Persist order and workflow reference"]
    B --> C["Request voucher from provider"]
    B --> D["Start or find loyalty-voucher v1"]
    C --> E["Verified callback or provider lookup"]
    E --> F["Store evidence in Redemption"]
    D --> W["Wait for outcome"]
    F --> W
    T["Core releases an expired hold"] --> X["Redemption returns stock once"]
    X --> W
    W --> S{"Engine decision"}
    S -->|ISSUED| J["SDK worker commits the hold"]
    S -->|DECLINED| K["SDK worker releases the hold and restores stock"]
    S -->|EXPIRED| Z["Finish without a settlement job"]
    J --> H["Terminal order and outbox"]
    K --> H
```

`workflows/voucher-redemption/v1.json` declares the wait, decision and two service tasks. Redemption stores the first terminal result locally and sends an opaque reference and outcome to Engine. The voucher code stays in Redemption. A worker verifies the reference, linked instance and expected outcome before settling a locked saga. A repeated job leaves a committed order unchanged.

If the hold expires first, Core releases it independently. Redemption returns inventory and records late delivery for review if the provider reports success after release. Check `GET /reconciliation/vouchers?after=0` before contacting the provider. Avoid copying voucher codes into tickets.

Cashback retains its protected hold, single payment dispatch and bank status reconciliation. A workflow retry must never initiate a payment. Other reward adapters continue to follow their existing paths.

Run this read-only query in `loyalty_redemption` to distinguish a pending partner from a stalled relay or worker.

```sql
SELECT s.saga_id, s.status, s.reservation_id, w.reference, w.definition_version,
       w.instance_id, w.outcome, w.next_attempt, w.signalled_at
FROM voucher_workflow w JOIN redemption_saga s USING (saga_id)
ORDER BY s.saga_id DESC LIMIT 10;
```

| Evidence | First check |
|---|---|
| No instance ID | Check Engine readiness, publication and the Redemption relay logs. A claim has a ten-second retry lease. The relay searches by definition and business key before starting an instance. |
| Instance present, no outcome | Check provider status and the signed callback path through Bridge and Kafka. Verify the Core hold and expiry before acting. |
| Outcome present, no signal timestamp | Inspect the recorded wait and instance variables. The relay can recognize a previously accepted signal after a lost response. |
| Signal sent, order still pending | Check the Engine job and Redemption worker. Each settlement task declares `retryCount=3`. For an exhausted job, compare ledger, reservation, inventory and partner evidence before recovery. A signal timestamp alone does not prove settlement. |
| Order terminal, unexpected delivery | Preserve the original release and investigate the late voucher. Avoid a second debit or another provisioning request. |

## Deployment settings and access

| Setting | How to use it |
|---|---|
| `WE_POSTGRES_DSN` | Engine's own PostgreSQL connection. Replace the local user, password and development TLS settings in a bank environment. |
| `WE_DISPATCH_MODE=polling` and `WE_ORDERED_BRANCH_WRITES=true` | Keep both settings for the deployed SDK worker and ordered decision transitions. |
| `BANK_WORKFLOW_KEY` | Shared by Admin BFF and Core for internal workflow operations. Inject a distinct secret for each deployment. |
| `BANK_WORKFLOW_ROCHALLOR` and `BANK_WORKFLOW_ROCHALLOR_KEY` | Core's Engine URL and outbound service key. The local URL is `http://rochallor-engine:8080`. An optional BPM route has its own `BANK_WORKFLOW_BPM` and `BANK_WORKFLOW_BPM_KEY`. |
| `REDEMPTION_WORKFLOW_URL` | Redemption's Engine endpoint. Compose sets it for new partner vouchers. A standalone service started without this setting uses local settlement for new orders. Keep the worker running until every linked order has drained. |
| `ENGINE_URL` | Publisher endpoint, defaulting to the same private Engine address. |

Local Compose uses trusted development networks and sample credentials. Engine has no published host port. Its HTTP listener does not enforce Core's `X-Service-Key` by itself. In a bank, restrict ingress to authenticated callers through a gateway or service mesh. Separate publisher permissions from worker and relay permissions. Protect the storage network, isolate each bank, encrypt traffic and store secrets outside the repository. Limit operations access to logs and history.

## Upgrade, restart and rollback

1. Pause new submissions and inventory pending approvals, active holds, unresolved payments, outbox entries and existing Engine instances. Take consistent backups of the four application databases, any existing Engine database, definitions and recovery identifiers. Record Kafka offsets separately.
2. Rehearse the upgrade on a copy. Release archives use version-specific Compose project names. Point the new deployment at the intended restored data before interpreting empty results. Never attach two active deployments to the same bank data.
3. Start Engine and verify the definitions. Redemption V9 creates `voucher_workflow`. Existing pre-V9 orders have no row and retain their previous path. Check one observed activation, one issued voucher, one decline and one expiry in a disposable lab.
4. For an Engine outage, restore its database and service first, verify readiness and rerun the publisher. Confirm outstanding waits and jobs against their existing identifiers. Resume the relays and workers, then reconcile before reopening intake. Republishing JSON alone cannot restore instance history.
5. To roll back, pause new proposals and voucher intake. Drain or reconcile linked cases with the compatible workers still running. Before switching workers, verify that the replacement supports every active definition version and job type. Restore a consistent checkpoint only after reviewing external side effects with the bank. Keep volumes and payment identifiers intact.

The [E2E suite](https://github.com/batnam/rochallor-loyalty/tree/main/e2e) checks matching rule history and the issued, declined and expired voucher paths against the real Engine. The automated Loyalty database restore drill covers the four application databases. Rehearse Engine database restore separately and compare instance IDs, versions, waits and completed jobs before allowing writes.

## Change a workflow

1. Copy the latest definition to the next consecutive `vN.json` in its directory. Retain every published version. Check the ID, wait names, signal fields and job types against the consumer.
2. For rules, keep the `decision` and `done` history contract unless the Core adapter and reconciliation tests change together. Publish first, observe the new version in a test Program, then route new requests. Keep old cases pinned.
3. For vouchers, deploy handlers before enabling a new job type. Update the version chosen by `VoucherWorkflows.open` for new orders and preserve handlers for outstanding versions. Schema changes must keep stored evidence readable.
4. Repeat publication, replay callbacks and jobs, interrupt the Engine and compare the ledger, inventory and outbox after recovery. Use the [extension lab](../supporting-artifacts/extension-lab.md) for route changes, lost replies and bank BPM comparisons.

The Gradle dependency in `src/loyalty-redemption/infra/build.gradle.kts` comes from [Maven Central](https://repo.maven.apache.org/maven2/io/github/batnam/workflow-sdk-java/1.1.3/).

```kotlin
repositories { mavenCentral() }

dependencies {
    implementation("io.github.batnam:workflow-sdk-java:1.1.3")
}
```

Spring Kafka and the worker SDK bring in two providers of `org.lz4:lz4-java`. The resolution rule in `src/loyalty-redemption/build.gradle.kts` selects the higher version, so Redemption packages only `at.yawk.lz4:lz4-java:1.12.1`.

The Java worker SDK and Engine have independent versions. Check the published artifacts, supported host platforms, instance API, worker protocol and recovery tests together before changing either pin.
