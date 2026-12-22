# Prepare the 24-hour earn run

The plan needs only Python 3.12. It never connects to a broker, writes a fixture or starts a timer.

```bash
python deployment/soak.py --seconds 86400
```

At 100 card events per second the test generates 8,640,000 inputs and expects 12,960,000
PointsEarned notifications. There are 432 inputs per customer for 20,000 fresh customers.
Measure bytes per event on an isolated short trial. Budget for data, indexes, WAL,
Kafka replicas, outboxes, audit logs, metrics and the independent source copy. Include
existing retention and growth until cleanup. Verify free space and alert delivery first.

## Before sending traffic

1. Select a dedicated test cluster with synthetic data and no live payout route. Record
   revision, image digests, bank, run owner, stop conditions and a tested recovery point.
   Verify the [HA checks](ha/README.md) and the [capacity profile](../docs/deployments/README.md#optional-earning-capacity-profile).
   Check four healthy Earning instances, twelve assigned translated partitions, one-second
   outbox scheduling and the 400-row batches. Keep the previous deployment available.
2. Prepare a separate Bank A fixture with two programs (IDs 1 and 2), VND, CIF and
   an approved RATE rule paying one redeemable and one qualifying point per 1 VND
   in each. Check tier multipliers, caps, expiry and effective dates for the whole run.
   Enrol a contiguous range of test CIFs in Program 1. Enrol only indices 1, 3, 5, …
   relative to the first CIF in Program 2. Verify a purchase for each case using
   separate identities. Seed the topics and drain all queues. Keep background writers
   separate so that grants from other tests can be identified.
3. Install `e2e/requirements.txt` in an isolated environment. Use a restricted producer
   for `loyalty.ingress.v2` and read access to `loyalty.earning.points_earned.v1` plus
   metadata access to `loyalty.earn.translated.v1`. For remote brokers use a private
   librdkafka JSON configuration with `security.protocol` set to `SSL`, trusted CA and
   client certificate/key locations. The Java properties file uses a different format.
4. Prevent sleep on the load generator. Establish external one-second probes of Mobile,
   Core and the provider simulator, plus broker offset age, DB pools, memory, disk and
   outbox age. Save the baseline bank statement, balances, offsets and replay checkpoints.
   The load driver measures synthetic card notifications only. It does not attest to
   endpoint availability or customer-visible cashback latency.

## Separate execution step

After the environment is released for testing, use an explicit short trial on the test
fixture. This command writes to the configured Kafka cluster. Leave out `--execute` to plan.

```bash
python deployment/soak.py --bootstrap "$TEST_KAFKA" --client-config "$TEST_CLIENT_JSON" \
  --first-cif "$FIRST_SYNTHETIC_CIF" --customers 20000 --seconds 60 --execute
```

Only after a successful short trial and approval of the window, select a fresh fixture
and set the duration to 86400. Retain stdout as JSON lines, stderr separately and the
process exit code. Each report is cumulative. A missing final record, clock jump,
unconfirmed write, outstanding input aged 60 seconds, generator lag over one second
or nonzero exit invalidates the run. Pause on unexplained loss, conflicting data or
resource alarms. Preserve evidence and outstanding IDs. Restart with a new run ID
rather than stitching partial trials together.

## Acceptance and separate failover rehearsal

- Verify all 8,640,000 acknowledgements and 12,960,000 grants. Require zero missing,
  unexpected or duplicate outcomes. Check ID, program, member, amount and ledger balance
  in bounded partitions using the run prefix. Do not load millions of ledger rows into
  the disposable E2E reconciliation script. Reconcile again after queues have drained.
- Require notification p95 below 10 s and p99 below 30 s, earn consumer lag below 60 s,
  sync cashback p95 below 1.5 s and adapter failures below 1% per 5-minute window.
  Check system availability against the agreed 99.95% measurement period separately.
- Schedule failover in a separate approved window. Measure a steady baseline, then lose
  one Earning instance, one Kafka leader and one RDS writer **one at a time**. Restore
  replication and reconcile before advancing. Record first successful operations,
  affected-partition percentiles, HTTP errors, acknowledgements, retry results, lag and
  how long it takes to catch up. Never issue a second payout to clear an ambiguous result.
- For cross-region DR, isolate the former writer, restore the correlated database and
  Kafka cut, replay from the independent bank archive and reconcile in-flight approvals
  and bank orders. Include detection, infrastructure recovery and routing in RTO.
  Require RPO at most 15 minutes and RTO at most 60 minutes. Verify a fresh transaction
  and a safe return path before authorizing normal traffic.
