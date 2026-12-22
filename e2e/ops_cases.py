"""Short synthetic load and recovery drill against an isolated Bank B installation."""
from concurrent.futures import ThreadPoolExecutor
import json
import math
import os
from pathlib import Path
import subprocess
import time

from confluent_kafka import Consumer, Producer, TopicPartition

import config
from database import psql
from simulator_cases import HEADERS, card_rule, reconciled
from test_full_flow import timestamp

CUSTOMERS = ("db433e20-b5b3-4e31-8b2b-24dfaf5af1eb", "ef56604d-7b92-43de-a93e-39c281d3aea4")
TOPIC = "loyalty.earning.points_earned.v1"


def compose(*args):
    command = config.compose_cmd("-f", os.environ["E2E_SIMULATOR_OVERLAY"],
                                 "-f", os.environ["E2E_PORTS_OVERLAY"], *args)
    return subprocess.run(command, check=True, cwd=config.REPO_ROOT, env=config.compose_env(),
                          timeout=120, capture_output=True, text=True).stdout.strip()


def sample(label, rate, count, timeout=90, interrupt=None):
    consumer = Consumer({"bootstrap.servers": config.KAFKA_BOOTSTRAP, "group.id": "lab-ops-" + label,
                         "enable.auto.commit": False, "auto.offset.reset": "earliest"})
    consumer.subscribe([TOPIC])
    producer = Producer({"bootstrap.servers": config.KAFKA_BOOTSTRAP, "enable.idempotence": True})
    expected = {(f"load-{label}-{n}", p) for n in range(count) for p in range(1, 2 + n % 2)}
    sent, completed = {}, {}
    failed = []

    def receive():
        cutoff = time.monotonic() + timeout
        while len(completed) != len(expected) and time.monotonic() < cutoff:
            message = consumer.poll(0.5)
            if not message or message.error():
                continue
            result = json.loads(message.value())
            key = (result["sourceEventId"], result["programId"])
            if key in expected:
                assert result["totalRedeemableDelta"] == result["totalQualifyingDelta"] == 1
                completed.setdefault(key, time.monotonic())

    def ack(error, _):
        if error:
            failed.append(error.code())

    try:
        with ThreadPoolExecutor(max_workers=1) as pool:
            future = pool.submit(receive)
            begin = time.monotonic()
            for n in range(count):
                time.sleep(max(0, begin + n / rate - time.monotonic()))
                customer = CUSTOMERS[n % 2]
                key = f"load-{label}-{n}"
                event = {"schemaVersion": 2, "source": "RETAIL", "externalId": customer, "channel": "card_spend",
                         "event": {"eventId": key, "occurredAt": timestamp(), "amountMinor": 100, "currency": "USD"}}
                sent[key] = time.monotonic()
                producer.produce("loyalty.ingress.v2", key=customer, value=json.dumps(event), on_delivery=ack)
                producer.poll(0)
            assert producer.flush(15) == 0 and not failed
            end = time.monotonic()
            if interrupt:
                interrupt()
            future.result()
    finally:
        consumer.close()
    assert set(completed) == expected, f"{len(completed)} of {len(expected)} grants seen"
    elapsed = sorted(at - sent[key] for (key, _), at in completed.items())
    return {"offeredPerSecond": rate, "events": count, "acknowledgedPerSecond": round(count / (end - begin), 2),
            "grants": len(expected), "p95Seconds": round(elapsed[math.ceil(.95 * len(elapsed)) - 1], 3),
            "p99Seconds": round(elapsed[math.ceil(.99 * len(elapsed)) - 1], 3),
            "drainSeconds": round(max(0, max(completed.values()) - end), 3)}


def recreate_broker():
    """Assert both retained data and a committed group offset survive a new container."""
    topic = "lab.broker.recreation"
    client = {"bootstrap.servers": config.KAFKA_BOOTSTRAP}
    group = {**client, "group.id": "lab-recreation", "enable.auto.commit": False}
    producer = Producer(client)
    producer.produce(topic, value=b"before-recreation", partition=0)
    assert producer.flush(15) == 0
    consumer = Consumer(group)
    try:
        consumer.assign([TopicPartition(topic, 0, 0)])
        marker = consumer.poll(15)
        assert marker and not marker.error() and marker.value() == b"before-recreation"
        consumer.commit(message=marker, asynchronous=False)
    finally:
        consumer.close()
    before = compose("ps", "-q", "kafka")
    compose("up", "-d", "--no-deps", "--force-recreate", "--wait", "kafka")
    assert before and compose("ps", "-q", "kafka") != before
    resumed = Consumer(group)
    try:
        offset, = resumed.committed([TopicPartition(topic, 0)], timeout=20)
        assert offset.offset == marker.offset() + 1
        resumed.assign([TopicPartition(topic, 0, marker.offset())])
        retained = resumed.poll(15)
        assert retained and not retained.error() and retained.value() == marker.value()
    finally:
        resumed.close()


def test_short_load_and_restart(http, card_rule):
    assert os.environ["E2E_PROJECT"].startswith("loyalty-lab-bank-b-")
    for n, customer in enumerate(CUSTOMERS):
        for program in range(1, 2 + n):
            response = http.post(config.MOBILE_BFF + f"/v2/me/programs/{program}/opt-in",
                                 headers={**HEADERS, "X-External-Customer-Id": customer},
                                 json={"tcsVersion": 1}, timeout=6)
            response.raise_for_status()
    docker = json.loads(subprocess.check_output(["docker", "info", "--format", "{{json .}}"]))
    rows = {"warmup": sample("warm", 2, 2)}
    primary = compose("ps", "-q", "loyalty-earning")
    assert primary and len(primary.splitlines()) == 1

    def interrupt():
        subprocess.run(["docker", "kill", primary], check=True, capture_output=True, timeout=20)
        remaining = 150 - int(psql("core", "SELECT count(*) FROM payment_earn WHERE event_id LIKE 'load-burst-%'"))
        assert remaining > 0, "the burst had already cleared before the worker stopped"
        rows["pendingGrantsAfterKill"] = remaining

    worker = compose("run", "-d", "--no-deps", "loyalty-earning")
    try:
        for _ in range(60):
            ready = subprocess.run(["docker", "logs", "--tail", "250", worker],
                                   capture_output=True, text=True, timeout=10)
            if "Started EarningApplication" in ready.stdout:
                break
            time.sleep(1)
        else:
            raise RuntimeError("second earning worker did not start")
        rows["baseline"] = sample("base", 100, 100)
        rows["burst"] = sample("burst", 500, 100, interrupt=interrupt)
        assert subprocess.check_output(["docker", "inspect", "--format", "{{.State.Running}}", primary]).strip() == b"false"
    finally:
        compose("start", "loyalty-earning")
        subprocess.run(["docker", "rm", "-f", worker], check=True, capture_output=True, timeout=60)

    # Keep the acknowledged events queued across the broker restart.
    def interrupt_broker():
        assert psql("core", "SELECT count(*) FROM payment_earn WHERE event_id LIKE 'load-after-%'") == "0"
        rows["pendingEventsBeforeBrokerRestart"] = 10
        recreate_broker()
        compose("unpause", "loyalty-earning")

    compose("pause", "loyalty-earning")
    try:
        rows["brokerRecovery"] = sample("after", 5, 10, interrupt=interrupt_broker)
    finally:
        if subprocess.check_output(["docker", "inspect", "--format", "{{.State.Paused}}", primary]).strip() == b"true":
            compose("unpause", "loyalty-earning")
    totals = psql("core", """SELECT program_id, count(*), sum(redeemable_delta) FROM point_ledger
                           WHERE entry_type='Earned' GROUP BY program_id ORDER BY program_id""")
    assert totals.splitlines() == ["1|212|212", "2|106|106"]
    result = {"measurements": rows, "reconciliation": reconciled(), "workerCount": 2,
              "dockerCpus": docker["NCPU"], "dockerBytes": docker["MemTotal"],
              "database": psql("core", "SHOW server_version"), "hotCustomers": len(CUSTOMERS)}
    Path(os.environ["E2E_SIMULATOR_REPORT"]).write_text(json.dumps(result))
