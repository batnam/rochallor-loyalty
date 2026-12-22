# Run a packaged release

Use the **service archive** if you want to try the seven services without compiling Java. You need Docker with Compose v2, Bash, `curl` and `jq`. Docker downloads the Java 25 runtime, PostgreSQL, Kafka, Python and Rochallor Engine images on first use. Use an isolated development host and synthetic identities. The archive uses development credentials and binds host ports to loopback.

## Download and verify

Open [GitHub Releases](https://github.com/batnam/rochallor-loyalty/releases) and select the version you want. Download the three archives and `SHA256SUMS` into an empty directory. The example below uses Loyalty 1.0.0. If you have an earlier download with the same filename, replace all three archives and the checksum file together. The two bank SDKs keep their own versions.

| Asset | Purpose |
|---|---|
| `rochallor-loyalty-1.0.0.tar.gz` | Executable service JARs, Compose configuration, PostgreSQL initialization, workflow publisher and definitions |
| `bank-integration-sdk-1.0.0.tar.gz` | Java adapter, wire contracts and integration tests |
| `bank-module-sdk-0.1.0.tar.gz` | Optional WebAssembly classifier builder and tests |
| `SHA256SUMS` | SHA-256 digests of the three archives |

```bash
shasum -a 256 -c SHA256SUMS
tar -xzf rochallor-loyalty-1.0.0.tar.gz
cd rochallor-loyalty-1.0.0
docker compose config --quiet
docker compose up -d
docker compose ps -a
docker compose logs workflow-init
```

On Linux you can use `sha256sum --check SHA256SUMS`. Check for three `OK` results before extraction. The SDKs are separate distributions. Leave them archived until you need their tools.

## Check startup

Keep ports 5432, 29092, 8081–8085, 8090 and 8091 free. Wait for the databases and broker to start, then check the application health endpoints. Run the loop again if a service is still starting.

```bash
for port in 8081 8082 8083 8084 8085 8090 8091; do
  printf '%s ' "$port"
  curl -fsS "http://127.0.0.1:$port/actuator/health" | jq -er '.status'
done
```

Use `docker compose up -d` and check readiness per service. A project-wide `--wait` can report failure when the one-shot `workflow-init` container exits successfully. Expect seven `UP` results. Also check for healthy `workflow-db` and `rochallor-engine` services and `workflow-init` in `Exited (0)`. The log should confirm `loyalty-rule` v1 and v2 plus `loyalty-voucher` v1. Engine v1.3.1 is pulled from GHCR by digest. The Java worker SDK 1.1.3 is included in Redemption. No Engine source is required.

Use [Deploy and operate Rochallor Engine](https://batnam.github.io/rochallor-loyalty/guides/workflow-engine.html) to inspect the private endpoint, recheck definitions or diagnose a pending settlement. On failure inspect `docker compose logs --tail 80` in a private terminal. The base stack uses a single seeded Program. A bank IAM service, Payment Hub, partner voucher service and private module runner require separate setup.

Follow [Run your first points transaction](https://batnam.github.io/rochallor-loyalty/guides/first-transaction.html) from the second shell block of step 1. Stay in this extracted directory. Replace each `docker compose -p "$LAB" -f src/docker-compose.yml` with `docker compose`. Skip the source build. Verify the award and replay before proceeding to refunds.

## Stop and recover

Run `docker compose down` from the extracted directory. Keep the PostgreSQL, workflow and Kafka data volumes to resume. Avoid `down -v`. The release uses a version-specific project name. A new version starts with separate storage by default. For an upgrade, rehearse migrations and restore on a copy, preserve event and payout identifiers and reconcile pending orders before switching intake. See the [maintainer guide](https://batnam.github.io/rochallor-loyalty/guides/maintainer.html).

### Replacing an earlier installation

Extract the release into an empty directory. If an earlier build used the same Compose project name, Docker may reuse its volumes. Record the current project and volume names before starting the new stack. Use a separate project and free ports for a clean trial.

Before removing a broker container that used `/tmp/kafka-logs`, pause traffic and preserve
its logs, KRaft metadata, cluster identity and consumer offsets. Rehearse recovery on a copy.
A new volume at `/var/lib/kafka/data` starts empty. The Compose cluster ID is for a fresh lab.
Verify message and offset continuity before allowing producers and consumers to resume.

Before switching deployments, pause new orders and approvals. Back up the four application databases, any existing Engine state and broker positions. Rehearse the migration on a copy. Redemption V9 links new third-party voucher orders to Engine. Older orders keep their original handling. Keep compatible workers running until every linked case has settled or been reconciled. Review the [upgrade and recovery steps](https://batnam.github.io/rochallor-loyalty/guides/workflow-engine.html#upgrade-restart-and-rollback).

Drain older Core writers and outstanding reserve calls. Deploy Core V28 everywhere before installing Redemption V12. Preserve cashback fences across restores and check requeued orders against payout records. Install Campaign V5 before resuming drawing entries. Follow the [upgrade reconciliation checklist](https://batnam.github.io/rochallor-loyalty/guides/consistency.html) before reopening writes.

## Publish a new version

Maintainers update the service and subproject Gradle versions together, add English notes at `releases/vX.Y.Z.md` and verify CI, E2E and the documentation deployment on the intended commit. Create a new stable tag matching the service version on that commit. Pushing the tag starts the **Release** workflow. It runs CI again on the tagged source, packages the tested application JARs and both SDKs, checks the Compose model and publishes the GitHub Release with checksums.

A missing JAR matching the tag blocks packaging. SDKs keep their own versions. Inspect the failed job and the tag before retrying. If the source must change after publication, publish a new patch version and keep the existing release intact.
