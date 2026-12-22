# Bank Integration SDK 1.0.0

This lab release contains a dependency-free Java 25 library, a Java HTTP adapter and a Python 3.12
contract kit. All examples use synthetic data. Use an isolated test endpoint and disposable storage.
The kit emits payment requests. Keep it away from bank networks and live credentials.

## Install and run

From the repository root, build the local distribution with this command. The included Gradle
wrapper needs Java 25. Skip the build if you received the archive.

```sh
python3 sdk/package.py
tar -xzf sdk/build/distributions/bank-integration-sdk-1.0.0.tar.gz
cd bank-integration-sdk-1.0.0
```

From the extracted folder, run the wire tests. The kit starts the packaged Java adapter on
loopback and uses its own HTTP bank fixture. It does not require Docker, Gradle or the seven
services. The distribution includes the runtime jars and sources under `lib/`.

```sh
python3.12 -m venv .venv
.venv/bin/python -m pip install -r sdk/contract-test-kit/requirements.txt
.venv/bin/python -m pytest sdk/contract-test-kit -q --junitxml=report-a.xml
.venv/bin/python -m pytest sdk/contract-test-kit -q --profile docs/deployments/bank-b/profile.json --capabilities card --junitxml=report-b.xml
.venv/bin/python -m pytest sdk/contract-test-kit -q --profile docs/deployments/bank-c/profile.json --capabilities card --junitxml=report-c.xml
```

The Bank A profile requires card and payout. B and C exercise card mapping only. The batch test
runs with C. A skipped capability is unverified. Requesting payout on a card-only adapter fails
the capability check. In the source repository `test_contracts.py` also compares the versioned
baseline, the five Bridge records and JSON Schemas, AsyncAPI and the gateway's OpenAPI fields.

The archive includes the Mobile and bank adapter OpenAPI 3.0.3 files and the internal Core and Redemption OpenAPI 3.1.0 files. Use a 3.1-capable client generator for internal contracts. The bank adapter is the external integration boundary. The package also includes the v1 and v2 ingress definitions. Rebuild the SDK when the included contracts change and retain its SHA-256 digest alongside test reports.

## Map a purchase

Preserve the transaction time and original event ID on initial send, retry and replay. The sample bank profiles exclude purchases before enrollment, even on late delivery. An exception requires both bank permission and an approved policy effective at purchase time. The adapter must preserve the event in either case. Never replace the purchase time with the file arrival time. Keep the external ID as text and the payout account separate.

In a separate terminal run the packaged adapter. The last two arguments select the synthetic
upstream hub and the local port. The kit will serve its fixture at port 19081 when invoked below.

```sh
adapters/java-reference/build/install/java-reference/bin/java-reference docs/deployments/bank-a/profile.json http://127.0.0.1:19081 19080
```

```sh
curl --fail -H 'Content-Type: application/json' --data @adapters/samples/card.json http://127.0.0.1:19080/map/card
.venv/bin/python -m pytest sdk/contract-test-kit/test_adapter.py -q --adapter-url http://127.0.0.1:19080 --hub-port 19081
```

Expect `event.eventId=purchase-001`, `externalId=00123`, `currency=VND` and `amountMinor=50000`.
Preserve the original Unicode `transactionId` as `event.eventId` in the JSON body, including on replay.
The Java SDK accepts up to 220 UTF-16 code units and rejects blank IDs and ISO control characters.
Register the identity through Mobile opt-in before publishing to `loyalty.ingress.v2`.
Do not send names, PANs or account data on an event. The partition key must be stable for a
customer. Propagate the provider name and trace context in the `source` and `traceparent` headers.

| Boundary | Required fields and rules | Response or error |
|---|---|---|
| Card stage | `transactionId`, `stage`, UTC `occurredAt`, profile `source`, original string `externalId`, decimal string `amount`, `currency` | Only SETTLED maps to 200. Initiated, authorised and cancelled stages return 204. A 400 identifies the invalid field. |
| Kafka v1 | Non-negative int64 CIF, stable event ID, time and schemaVersion 1. Card, payment and term deposit carry decimal currency units. Payment adds paymentType, deposit adds termMonths. | Missing required fields go to the channel DLQ. A malformed refund amount may require Core review. |
| Kafka v2 | Version 2, source, externalId, channel and event. Payment, card, deposit and reversal require positive int64 minor units and currency. Reversals need originalEventId and reversalEventId. Lifecycle needs lifecycleType and omits money. | Invalid identity, envelope or business fields go to `loyalty.ingress.v2.dlq`. Preserve the original ID on replay. |
| Payout | POST `/v2/disbursements` with the fields in `adapters/samples/payout.json`. Set Idempotency-Key to orderId. The bank verifies the separate account, deduplicates by ID and rejects content changes. | A matching PAID needs an externalRef. A matching DECLINED has no ref. Transport failure or incomplete evidence returns 202 PENDING. Resolve via GET `/disbursements/{orderId}`. Never resend on timeout. |
| Voucher | Optional provider GET `/provision/{ref}`. Enable `redemption.voucher-partner.lookup-enabled` only for a provider that supports it. | Internal POST `/reconciliation/vouchers/{id}/lookup` handles a matching READY with code or FAILED without code. Missing evidence leaves the saga pending. Disabled lookup returns 409. |

The archive contains `docs/openapi/bank-adapter.yaml` and `docs/asyncapi/loyalty-ingress.yaml`.
The Bank A adapter also accepts legacy POST `/disbursements` for numeric CIFs and whole VND.
Voucher providers must correlate a lost response with the submitted `customerRef` and Idempotency-Key.
If no lookup is available, check the provider's statement before resolving an uncertain delivery. There is no FX conversion.
VND has scale zero. USD and THB have scale two. No rounding is allowed at the bank boundary.

## Transport checkpoints and rollback

`adapters/ingress.py` accepts a Kafka record from a consumer with auto-commit disabled or a decoded
card via `Journal.receive`. The mapper's HTTP result alone is insufficient to acknowledge delivery.
Keep one journal per bank on persistent storage. A single worker calls `Journal.deliver` with a
publish function accepting the event and the saved headers. Wait for broker acknowledgement before returning. On a timeout, stop the worker and replay
from the same file. A crash after Kafka acknowledges can repeat a message with its original ID.

### Recover a lost card delivery journal

Provision a separate, protected bank volume for the archive. On the first run only, use
`with SourceArchive.create(source_path, profile) as source:` in place of the first context
manager below. Save the initial checkpoint before importing events. Reopen the original file
on subsequent starts. Use a single writer. Enabling the archive on an existing
journal copies the queued and delivered events before accepting new ones. The journal then
requires that same archive. The adapter stores the validated v2 card envelope, source and trace
headers before it commits the native Kafka offset. A conflict blocks delivery. A source record
can survive a failed local journal commit, so the next attempt must keep its ID and contents.

```python
from ingress import Journal, SourceArchive

with SourceArchive(source_path, profile) as source:
    with Journal(queue_path, mapper_url, profile, archive=source) as journal:
        journal.receive(card, headers=headers)
        journal.deliver(publish)
        # Only after intake stops, all targets settle and reconciliation passes.
        cut = source.checkpoint()
```

Retain the cut with the matching database and Kafka backup. Freeze input during recovery.
If uncertain about the cut, use an earlier reconciled one. Capture the end once and retain it
across retries. The callback must publish to the recovered bank's `loyalty.ingress.v2` keyed
by the exact external customer ID and return only after a broker acknowledgement.

```python
with SourceArchive(source_path, profile) as source:
    end = source.checkpoint()
    source.replay(publish, after=cut, through=end)
```

Replay preserves ID, order, amount, original time and saved headers. It does not reset the
delivery flags. Check the original receipts, grant counts, ledger, consumer offsets and
DLQs before reopening intake. This SQLite example covers mapped cards including the file
and Kafka examples. Place storage outside the primary failure domain and verify an offsite
restore. Keep separate source records for other channels, bank orders and approval evidence.
Do not resubmit a payout during event recovery.

`lookup_customer` reads the SOAP response in `adapters/samples/lookup.xml` only for the expected
reference. `import_batch` accepts a completed UTF-8 CSV such as `adapters/samples/bank-c.csv`.
The header contains batch ID, local business day and currency. Detail rows carry event ID, original
customer ID, integer minor units and timestamp. The trailer repeats the ID, row count and raw total.
Missing trailers, changed batch contents, mismatched totals and business-day errors stop the file.
Inspect `line` for each outcome and `dlq` for rejected lab input. Both contain sensitive test data.
There is no production SFTP client or production authentication in this example.

To switch adapters, stop intake, count pending records and capture the bank statement. Retain the
journal, original order IDs and outstanding lookups. Start the compatible mapper and drain.
Use a previous version only for fields and currencies it understands. Keep a compatible consumer
for pending v2 records until the queue and the bank statement agree.

## Bank Module SDK

The separate Bank Module SDK (in `sdk/bank-module-sdk` in the repository) builds pure merchant classifiers for the extension lab. Its versions and distribution are independent of this integration SDK.
