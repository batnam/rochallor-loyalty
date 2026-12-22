# Private PostgreSQL and Kafka failover on AWS

These opt-in CloudFormation stacks follow the [service boundaries](../../../docs/c4/level-2-containers.md). Each bank runs five independent PostgreSQL writers. The bank platform team owns MSK. Use its existing cluster when it meets the checks below. Use `msk.yaml` only to provision a new cluster. The local Compose stack and `--capacity` profile are disposable labs.

## Before any change

Use a change set with replacement protection on stateful resources. Start with a non-production environment. Record the approved account, region, VPC, private subnet routing, distinct availability zones, security groups, SNS topic permissions and incident subscriptions. Keep service and operator credentials out of templates, reports and shell history. Plan capacity and costs for five standby pairs, three brokers and the full retention window. Review the instance classes, storage and supported versions in the selected region.

For a populated installation, fence **all** writers including workers, schedulers, Engine and external ingress during the final handoff. Take a restorable snapshot of all five databases at a consistent cutoff. Save topic IDs, partition assignments, high watermarks and consumer offsets. Preserve the bank's source journal and statement independently. Confirm a restore and reconcile ledger, holds, payouts, workflow waits and outboxes. Keep the original data and writers fenced until the target is verified. If the target accepted writes, reconcile the delta before allowing any rollback.

## PostgreSQL

Use `postgres.yaml` once per row with the indicated `Database`, the owning `ServiceGroup`, `VpcId`, two private subnets in different AZs and `AlertsTopic`. RDS Multi-AZ automatically promotes the synchronous standby and switches the writer DNS record on failover. This stack covers writes. Separate reporting replicas require their own capacity plan.

| Database | Owner | Runtime settings |
|---|---|---|
| `loyalty_core` | Core | `DB_URL`, `DB_USER`, `DB_PASSWORD` |
| `loyalty_earning` | Earning | Same keys with its own URL and identity |
| `loyalty_redemption` | Redemption | Same keys with its own URL and identity |
| `loyalty_campaign` | Campaign | Same keys with its own URL and identity |
| `workflow` | Rochallor Engine | `WE_POSTGRES_DSN` |

1. For existing RDS instances use the current infrastructure owner to convert eligible writers in place after backup. Check replication state and pending modifications. A new stack starts **empty**. A move from another host requires a tested data migration including all sequences and Flyway history before starting services.
2. Retrieve the managed operator secret using `OperatorSecretArn` only from a controlled database administration job. Provision a distinct login for each workload in its own database. Restrict schema and data access to that database. Provide the schema owner to Flyway via `SPRING_FLYWAY_USER` and `SPRING_FLYWAY_PASSWORD` if the runtime login lacks migration privileges. Account for Engine's own schema migrations. Inject workload secrets through the bank secret store and rotate them separately from the managed operator password.
3. Mount the current RDS CA bundle at `/run/secrets/rds-ca.pem`. Use the stack's `JdbcUrl` output as `DB_URL`. For Engine inject `postgresql://USER:PASSWORD@WRITER_DNS:5432/workflow?sslmode=verify-full&sslrootcert=/run/secrets/rds-ca.pem` with URL-encoded credentials. Preserve [Engine routing and publisher settings](../../../docs/guides/workflow-engine.md). Set the JVM security property `networkaddress.cache.ttl` to 30 seconds. Allow connections to be re-established after [DNS failover](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Concepts.MultiAZ.Failover.html). Retry ambiguous writes only with their original business identities.
4. Before opening traffic run `python3 preflight.py /path/to/bank-exports` on **fresh** JSON exports from the same bank environment. Supply one RDS `DescribeDBInstances` response per database as `DATABASE.json` and a full `DescribeDBParameters` response per referenced group as `GROUP.parameters.json`. The check reads local files. Confirm from each actual workload session that the following returns its expected database and user, a writable server and TLS. Check the latest restorable time and test the backup separately.

```sql
SELECT current_database(), current_user, NOT pg_is_in_recovery() AS writer, ssl, version
FROM pg_stat_ssl WHERE pid = pg_backend_pid();
```

## MSK

Use three private subnets in **three different AZs**, one standard broker per AZ and a dedicated [AWS Private CA for client certificates](https://docs.aws.amazon.com/msk/latest/developerguide/msk-authentication.html). The `BrokerNodeGroupInfo` security group is exclusive to brokers. Supply separate `OperatorGroup` and `WorkloadGroup`, `ClientCaArn`, `ClusterName`, `VpcId` and `AlertsTopic`. For shared MSK, have the platform team validate equivalent isolation and [broker configuration](https://docs.aws.amazon.com/msk/latest/developerguide/msk-configuration-properties.html) without replacing or reconfiguring the cluster blindly.

The template uses [3.9.x.kraft](https://docs.aws.amazon.com/msk/latest/developerguide/zk-to-kraft-migration.html). A phase change from Bootstrap to Locked updates only the configuration's `ServerProperties` and the [attached revision](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-msk-cluster-configurationinfo.html). CloudFormation can update these in place, but plan for rolling broker work. Changing `Name` or `KafkaVersionsList` would [replace the configuration](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-msk-configuration.html). Use a distinct name on replacement.

1. Start a **new** stack with `AccessPhase=Bootstrap`. Only the isolated administration job can reach the mTLS listener. Keep the issuing CA under operator control. In this phase unclaimed resources are accessible to authenticated principals with network access. Establish the administrator's cluster, topic and group ACLs first, including create and describe-configs permissions. Assign each application a distinct certificate DN and [scope ACLs](https://docs.aws.amazon.com/msk/latest/developerguide/msk-acls.html) by topic and group. Use literal topic names from `Topics.java`.
2. Update to `Locked`. Wait for MSK to apply the new configuration revision. Verify `allow.everyone.if.no.acl.found=false` on the active MSK revision, continued operator access and denied unauthorized reads and writes. Keep workloads disconnected while checking or provisioning topics.
3. Use the private **BootstrapBrokerStringTls** endpoints on port 9094 returned by MSK for `KAFKA_BOOTSTRAP_SERVERS`. Include multiple broker DNS names. Mount a rendered [client properties file](client.properties.example) per process and set `KAFKA_COMMAND_CONFIG` to its absolute path. Put trusted broker CAs in the truststore and the client's private key and certificate chain in its keystore. Protect both files, rotate by rolling restart and keep hostname checks enabled. Give the operator command its own file. The four business services and Bridge load these settings. The BFFs and Engine do not need Kafka credentials.
4. Use the approved Kafka protocol cluster ID, obtained independently from the operator inventory. It differs from the MSK ARN. Run the **read-only** command below. For a new empty installation only, the operator can replace `check` with `create-new` to validate and submit creation of all 27 channels. It refuses existing `loyalty.*` topics and never alters topics or resets offsets. Creation can complete partially. If interrupted, inspect the inventory, resolve missing topics explicitly and rerun `check` after all replicas catch up.
5. Only after checks pass, update to `Serving` to open the workload SG. Recheck from the service network with each service identity. Keep the bootstrap phase disabled for the lifetime of a serving cluster.

```sh
java --class-path "$KAFKA_HOME/libs/*" Topics.java check "$EXPECTED_KAFKA_CLUSTER_ID"
```

| Principal | Read topics and consumer groups | Write topics |
|---|---|---|
| Bridge | Ingress on `loyalty-integration-bridge`, translated events on `loyalty-integration-bridge-velocity` | Ingress DLQs, translated events, payment reversals, lifecycle, fraud alerts, fulfillment resume |
| Core | Lifecycle, fraud alerts and payment reversals on `loyalty-core` | Ledger, member, cap release and clawback |
| Earning | Translated events and cap releases on `loyalty-earning` | Points earned |
| Redemption | Ledger and fulfillment resume on `loyalty-redemption` | Completed and failed redemptions |
| Campaign | None | Drawing and winner events |

Give producers the required idempotent-write permission. Restrict bank adapters to their own ingress channels. Keep producer acknowledgements at `all`. The broker configuration requires three replicas and two in sync, including group offsets and transaction state. The checker requires all three replicas healthy in different racks **before rollout**, even though one broker can subsequently fail. It checks `__consumer_offsets` and also `__transaction_state` when initialized. Verify broker rack-to-AZ mapping with the platform team.

Velocity reads only `loyalty.earn.translated.v1`. Its 12 partitions retain uncompacted events for 31 days to cover the default 30-day window. Increase retention before increasing that window. Inactive consumer offsets expire separately after 31 days. Ingress and other topics inherit the bank's record retention. Set and verify their recovery windows against the bank's independent journal before rollout.

Other new channels start with three partitions. Existing channels preserve their partition counts except that translated must already have 12 to pass. For incorrect replica placement or factor, use a throttled bank-managed reassignment, including internal topics, verify full ISR and only then require two in-sync replicas. A broker default change does not repair existing topics.

Never expand a live keyed translated stream in place. A partition-count change can move customer keys and split velocity history. Plan a fenced migration with a retained history backfill, deterministic customer partitioning, explicit consumer offset translation and reconciliation. Validate Bridge reconstruction without historical alert publication and Earning replay without duplicate grants. Old offsets are meaningful only in the original log. A missing topic or an unexpected alias requires an explicit rollout decision.

## Operational checks

RDS publishes failover, availability, failure and low-storage events to SNS. Alarms cover free storage, [offline Kafka partitions and sustained under-replication](https://docs.aws.amazon.com/msk/latest/developerguide/metrics-details.html). Verify SNS delivery. Monitor under-minimum ISR, storage, consumer lag, oldest unsent outbox, unavailable connections, waiting approvals and unresolved payouts. In an isolated bank rehearsal fail over each writer and interrupt one broker. Validate reconnects, group progress, unchanged balances after replay, new earning, a pending approval and a payout against the bank statement. Record actual loss and recovery times. Multi-AZ does not provide cross-region recovery.

For the rehearsal sequence and recovery targets, follow the [failover and recovery plan](../../disaster-recovery/README.md).

## Offline validation

Run from the repository root with Python 3.12, PyYAML, cfn-lint, JDK 25 and the Kafka distribution's libraries. These checks make no deployment calls.

```sh
python3 -m unittest -v deployment.tests.test_ha
cd deployment/infrastructure/aws
cfn-lint --regions ap-southeast-1 --template postgres.yaml msk.yaml
out=$(mktemp -d)
javac -cp "$KAFKA_HOME/libs/*" -d "$out" Topics.java ../../tests/TopicsTest.java
java -cp "$out:$KAFKA_HOME/libs/*" TopicsTest
```
