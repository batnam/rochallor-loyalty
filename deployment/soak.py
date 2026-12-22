"""Plan or drive the two-program, 100 card events/s run on a dedicated test cluster."""
import argparse
import json
import math
import time
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from uuid import uuid4

RATE = 100
INGRESS = "loyalty.ingress.v2"
TRANSLATED = "loyalty.earn.translated.v1"
EARNED = "loyalty.earning.points_earned.v1"


class Receipts:
    """One byte per source for the whole run. Keep timestamps only until both grants arrive."""

    def __init__(self, prefix, count):
        self.prefix = prefix + "-"
        self.seen = bytearray(count)
        self.pending = {}
        self.latency = Counter()
        self.expected = self.received = self.invalid = self.duplicates = 0

    def sent(self, index, now):
        self.pending[index] = now
        self.expected += 1 + index % 2

    def observe(self, event, now):
        key = event.get("sourceEventId")
        if not isinstance(key, str) or not key.startswith(self.prefix):
            return
        index = int(key[len(self.prefix):])
        program = event["programId"]
        if (not 0 <= index < len(self.seen) or program not in (1, 2) or program == 2 and index % 2 == 0
                or event["totalRedeemableDelta"] != 1 or event["totalQualifyingDelta"] != 1):
            self.invalid += 1
        elif self.seen[index] & program:
            self.duplicates += 1
        else:
            self.seen[index] |= program
            self.received += 1
            self.latency[math.ceil((now - self.pending[index]) * 1000)] += 1
            if self.seen[index] == (3 if index % 2 else 1):
                del self.pending[index]

    def summary(self):
        def percentile(p):
            rank = math.ceil(self.received * p / 100)
            for ms in sorted(self.latency):
                rank -= self.latency[ms]
                if rank <= 0:
                    return ms

        return dict(received=self.received, missing=self.expected - self.received, duplicates=self.duplicates,
                    invalid=self.invalid, p95ms=percentile(95), p99ms=percentile(99))

    def passed(self):
        stats = self.summary()
        return (self.received > 0 and not (self.invalid or self.duplicates or self.pending)
                and stats["p95ms"] < 10000 and stats["p99ms"] < 30000)


def run(args):
    from confluent_kafka import Consumer, Producer, TopicPartition

    client = json.loads(args.client_config.read_text()) if args.client_config else {}
    if args.bootstrap.startswith("127.0.0.1:") and args.bootstrap.split(":", 1)[1].isdecimal():
        client["broker.address.family"] = "v4"
    else:
        if (client.get("security.protocol") != "SSL" or client.get("enable.ssl.certificate.verification", True) is not True
                or client.get("ssl.endpoint.identification.algorithm", "https") != "https"):
            raise ValueError("remote test clusters require verified SSL")
    client["bootstrap.servers"] = args.bootstrap
    prefix = "load" + uuid4().hex
    count = args.seconds * RATE
    receipts = Receipts(prefix, count)
    producer = Producer({**client, "enable.idempotence": True, "acks": "all", "linger.ms": 1})
    consumer = Consumer({**client, "group.id": prefix, "enable.auto.commit": False, "fetch.wait.max.ms": 25})
    acks = 0

    def ack(error, _):
        nonlocal acks
        if error:
            raise RuntimeError("unconfirmed Kafka publication")
        acks += 1

    try:
        topics = consumer.list_topics(timeout=10).topics
        for topic in (INGRESS, TRANSLATED, EARNED):
            if topic not in topics or topics[topic].error or not topics[topic].partitions:
                raise RuntimeError(f"missing topic {topic}, seed and warm up the stack first")
        if len(topics[TRANSLATED].partitions) != 12:
            raise RuntimeError("capacity profile requires 12 translated partitions")
        parts = [TopicPartition(EARNED, p) for p in topics[EARNED].partitions]
        for part in parts:
            part.offset = consumer.get_watermark_offsets(part, timeout=10)[1]
        consumer.assign(parts)
        print(json.dumps(dict(run=prefix, start=datetime.now(timezone.utc).isoformat())), flush=True)
        start = time.monotonic()
        wall = time.time()
        sent = 0
        report_at = 60
        drained = None
        while True:
            elapsed = time.monotonic() - start
            if abs(time.time() - wall - elapsed) > 2:
                raise RuntimeError("clock discontinuity, discard this run")
            if receipts.pending and time.monotonic() - next(iter(receipts.pending.values())) >= 60:
                raise RuntimeError(f"oldest outstanding input reached 60 seconds: {receipts.summary()}")
            if sent < count and elapsed >= sent / RATE:
                if elapsed - sent / RATE > 1:
                    raise RuntimeError("load generator fell behind by over one second")
                customer = str(args.first_cif + sent % args.customers)
                event = dict(eventId=receipts.prefix + str(sent), amountMinor=1, currency="VND",
                             occurredAt=datetime.now(timezone.utc).isoformat())
                body = dict(schemaVersion=2, source="CIF", externalId=customer, channel="card_spend", event=event)
                receipts.sent(sent, time.monotonic())
                producer.produce(INGRESS, key=customer, value=json.dumps(body), on_delivery=ack)
                sent += 1
            producer.poll(0)
            wait = min(.05, max(0, sent / RATE - (time.monotonic() - start))) if sent < count else .05
            msg = consumer.poll(wait)
            if msg is not None:
                if msg.error():
                    raise RuntimeError("measurement consumer failed")
                receipts.observe(json.loads(msg.value()), time.monotonic())
            if elapsed >= report_at:
                print(json.dumps(dict(seconds=report_at, sent=sent, acks=acks, **receipts.summary())), flush=True)
                report_at += 60
            if sent == count and acks == count and not receipts.pending:
                if drained is None:
                    drained = elapsed
                if elapsed - drained >= 2:
                    break
            if elapsed > args.seconds + 65:
                raise RuntimeError("failed to drain")
        print(json.dumps(dict(run=prefix, final=True, sent=sent, acks=acks, **receipts.summary())), flush=True)
        return receipts.passed()
    finally:
        consumer.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=int, default=60)
    parser.add_argument("--customers", type=int, default=20000)
    parser.add_argument("--first-cif", type=int)
    parser.add_argument("--bootstrap")
    parser.add_argument("--client-config", type=Path, help="private librdkafka client JSON file")
    parser.add_argument("--execute", action="store_true", help="send only to an isolated synthetic fixture")
    args = parser.parse_args()
    if not 1 <= args.seconds <= 86400 or args.customers < 2 or args.customers % 2:
        parser.error("use 1..86400 seconds and an even number of customers")
    count = RATE * args.seconds
    print(json.dumps(dict(execute=args.execute, seconds=args.seconds, customers=args.customers,
                          events=count, grants=count * 3 // 2, maxPerCustomer=math.ceil(count / args.customers))), flush=True)
    if args.execute:
        if not args.bootstrap or args.first_cif is None or args.first_cif <= 0:
            parser.error("--execute requires an explicit test --bootstrap and --first-cif")
        return 0 if run(args) else 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
