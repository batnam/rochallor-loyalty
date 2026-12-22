# Failover and disaster recovery

Run these rehearsals on production-equivalent staging in a separate approved window
from the [24-hour load test](../performance/soak.md). Complete the
[infrastructure checks](../infrastructure/aws/README.md#before-any-change) first.

## Failover within a region

1. Record normal throughput, latency, replication state, consumer lag and balances.
2. Simulate losing one Earning instance, one Kafka leader and one RDS writer
   **one at a time**. Restore replication and reconcile before moving to the next failure.
3. For each failure, record the first successful operations, latency percentiles for the
   affected partitions, HTTP errors, acknowledgements, retry results, lag and time to catch up.
   Check balances after replay, a new earning, a pending approval and a payout against
   the bank statement. Never issue a second payout to clear an ambiguous result.

## Cross-region recovery

The recovery point objective (RPO) is at most **15 minutes**. The recovery time
objective (RTO) is at most **60 minutes**, including detection, infrastructure recovery
and traffic routing.

1. Isolate the former writer. Restore databases and Kafka offsets to a consistent point.
2. Replay events from the independent bank archive. Reconcile in-flight approvals and
   bank orders using the [consistency checklist](../../docs/guides/consistency.md).
3. Record actual data loss and elapsed recovery time. Verify a fresh transaction and a
   safe return path before authorizing normal traffic.
