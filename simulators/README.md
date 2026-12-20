# Three synthetic bank journeys

Run from the repository root with Java 25, Docker Compose and a Python 3.12 virtual environment.
Use Docker Compose 2.24.4 or later for `!override`. Each run creates and removes its own project
and volumes. Only loopback ports are published, offset from the E2E defaults by 10000 (A),
15000 (B) or 20000 (C). Use synthetic records only.

```sh
python -m pip install -r e2e/requirements.txt -r deployment/requirements.txt -r simulators/requirements.txt
python sdk/package.py
python -m pytest simulators -q
python e2e/run_profiles.py --simulators --reports /tmp/loyalty-sim
python e2e/run_profiles.py --multiprogram --reports /tmp/loyalty-programs
python e2e/run_profiles.py --simulators --bank bank-c --reports /tmp/loyalty-sim-c
```

The runner builds the seven service images once and compares their IDs across runs. A separate
SQLite database holds bank orders. The profile check without `--simulators` still refuses B and C
payouts. Only the simulator overlay points Redemption at the synthetic callback or file adapter,
with a separate disposable database and short recovery intervals. No setting here enables a live bank.

| Bank | Inbound purchase | Payout recovery |
|---|---|---|
| A | Kafka lifecycle stages, the Java mapper and a journaled delivery to Bridge | The bank records a VND credit but drops the response. The Java SDK and Redemption look up the same order. |
| B | HTTP mapping with a UUID and USD minor units | A lab adapter returns pending. After its restart, a test driver delivers a callback, a duplicate and a conflicting decision. Confirmation is checked against the bank. |
| C | A SOAP lookup and a closed THB file transferred over loopback SFTP with an ephemeral host key and a temporary directory | The test driver transfers the pending instruction and the result as JSON arrays over SFTP. The adapter matches the order and checks the bank statement. |

The fixture under each bank directory defines the expected amounts without using the platform's DSL
or ledger. A valid purchase earns 1,000, cashback spends 300 and a 20% reversal takes back 200.
The final balances must be 500 redeemable and 800 qualifying. Duplicate orders and repeated refunds
must leave one bank credit. The file contains 97 valid transactions, two duplicates and one invalid
customer. Its first valid transaction drives the main journey. The other 96 credit a second customer.
The report files contain image IDs, elapsed ingestion time, balances, totals and reconciliation results.

These are local protocol tests. The test driver controls timing and delivery of callbacks and files.
The simulated partner has no independent real-time scheduler, external identity provider or real funds.
Do not use fixture credentials, direct identity headers or lab adapter routes in production.

With `--multiprogram`, the runner generates additional program fixtures in a temporary directory
and enables the same event-time membership policy for all three deployments. A has one program,
B has three and C has two. Each bank delivers a purchase from the previous day after enrollment, replays it and sends a refund. The expected result is zero points, a no-target receipt and `NO_POINTS` on the refund. For B and C the proxy
interrupts P2, the test sends a refund and restarts Earning. Only P2 resumes and P3 receives nothing.
The original profiles and base E2E stack are unchanged. The fixtures use synthetic lab identity headers.

The quote test keeps the original 300-point order at revision 1 after the reward
is repriced to 450 points. A new order quoting revision 1 must return HTTP 409
`QUOTE_CHANGED`. Refresh the catalogue and confirm revision 2 before retrying.

Use `--controls` for a separate run with synthetic IAM, independent account ownership checks,
quote-bound step-up, maker/checker decisions, recovery after a lost activation response and bank-day settlement.
`--ops-smoke` runs a short Bank B load exercise with a worker failure and broker restart.
Rebuild the SDK after changing packaged contracts. Pass `--image-lock` with a previous report from the same clean commit to keep all seven
service images fixed. See the [lab runbook](../docs/deployments/README.md) for commands,
expected results, alert routing, restore checks and release limitations.
