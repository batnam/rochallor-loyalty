"""One economic journey over three bank transports. Run through run_profiles.py --simulators."""
import json
import os
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

import pytest
import requests
from confluent_kafka import Consumer

import config
from test_full_flow import active_reward, admin, decide, poll, timestamp

ROOT = config.REPO_ROOT
sys.path[:0] = [str(ROOT / "adapters"), str(ROOT / "simulators")]
from bank_io import file_roundtrip, soap_identity
from ingress import Journal, SourceArchive, import_batch, receive_kafka

PROFILE = Path(os.environ["E2E_BANK_PROFILE"])
BANK = json.loads(PROFILE.read_text())
BANK_ID = BANK["bankId"]
DATA = json.loads((ROOT / "simulators" / BANK_ID / "journey.json").read_text())
IDENTITY = {key: DATA[key] for key in ("source", "externalId")}
HEADERS = {"X-Identity-Source": IDENTITY["source"], "X-External-Customer-Id": IDENTITY["externalId"]}
MODE = BANK["payout"]["mode"]
ADAPTER = f"http://{config.HOST}:{9303 + config.PORT_OFFSET}"
MOBILE = config.MOBILE_BFF + "/v2/me/programs/1"
CARD = "card-" + BANK_ID


@pytest.fixture(scope="module")
def mapper():
    executable = ROOT / "adapters/java-reference/build/install/java-reference/bin/java-reference"
    with subprocess.Popen([executable, PROFILE, config.PAYMENT_HUB, "0"], stdout=subprocess.PIPE, text=True) as child:
        try:
            endpoint = child.stdout.readline().strip()
            assert endpoint.startswith("http://127.0.0.1:")
            yield endpoint
        finally:
            child.terminate()
            child.wait(timeout=10)


@pytest.fixture(scope="module")
def card_rule(http):
    rules = [activate_rule(http, program["id"]) for program in BANK["programs"]]
    yield rules
    for rid in rules:
        admin(http, "PATCH", f"/rules/{rid}", {"status": "ARCHIVED"})


def activate_rule(http, program):
    source = next(s for s in admin(http, "GET", f"/programs/{program}/earn-sources") if s["earnSourceCode"] == "CARD_SPEND")
    rule = {"dslVersion": 1, "earnSource": "CARD_SPEND",
            "rows": [{"when": {"amount": "*"}, "earn": {"type": "RATE", "perAmount": 1, "points": 1}}]}
    rid = admin(http, "POST", f"/programs/{program}/rules", {"earnSourceId": source["earnSourceId"],
                "dslJson": rule, "effectiveFrom": timestamp(-2)}, expected=201)["ruleId"]
    pending = admin(http, "PATCH", f"/rules/{rid}", {"status": "ACTIVE"}, expected=202)
    assert decide(http, pending, "APPROVED")["appliedRef"] == rid
    return rid


def restart(service):
    command = config.compose_cmd("-f", os.environ["E2E_SIMULATOR_OVERLAY"],
                                 "-f", os.environ["E2E_PORTS_OVERLAY"], "restart", service)
    subprocess.run(command, cwd=ROOT, env=config.compose_env(), check=True, timeout=60)


def read_json(url):
    try:
        response = requests.get(url, timeout=4)
        response.raise_for_status()
        return response.json()
    except requests.RequestException:
        return None


def pending_ids():
    return poll(lambda: read_json(ADAPTER + "/pending"), lambda rows: rows is not None and len(rows) == 1,
                timeout_s=12, interval=0.2, what="one pending bank order")


def complete_async(key, tmp_path):
    if MODE == "batch":
        instruction = read_json(ADAPTER + "/outgoing/" + key)
        assert instruction["externalId"] == IDENTITY["externalId"]
        assert instruction["amountMinor"] == DATA["payoutMinor"]
        received = json.loads(file_roundtrip(tmp_path, "orders.json", json.dumps([instruction]).encode()))
        result = requests.post(config.PAYMENT_HUB + "/v2/disbursements", headers={"Idempotency-Key": key},
                               json=received[0], timeout=5)
        result.raise_for_status()
        receipt, = json.loads(file_roundtrip(tmp_path, "results.json", json.dumps([result.json()]).encode()))
    else:
        receipt = read_json(config.PAYMENT_HUB + "/disbursements/" + key)
    assert receipt["status"] == "PAID" and receipt["orderId"] == key
    endpoint = ADAPTER + "/" + MODE
    assert requests.post(endpoint, json={**receipt, "orderId": "unknown"}, timeout=4).status_code == 409
    for attempt in range(2):
        response = requests.post(endpoint, json=receipt, timeout=4)
        assert response.status_code == 200, response.text
        # A poll may already have recovered a missed Bank B callback.
        if attempt or MODE == "batch":
            assert response.json()["applied"] is (attempt == 0)
    assert requests.post(endpoint, json={"orderId": key, "status": "DECLINED"}, timeout=4).status_code == 409


def receive_stages(bus, journal, inputs):
    if MODE == "sync":
        topic = "bank.lab.card"
        for card in inputs:
            bus.produce_json(topic, IDENTITY["externalId"], card, headers={"source": BANK_ID})
        consumer = Consumer({"bootstrap.servers": config.KAFKA_BOOTSTRAP, "group.id": "raw-" + BANK_ID,
                             "enable.auto.commit": False, "auto.offset.reset": "earliest"})
        consumer.subscribe([topic])
        try:
            started = time.monotonic()
            outcomes = [receive_kafka(journal, consumer, consumer.poll(12)) for _ in inputs]
        finally:
            consumer.close()
    else:
        started = time.monotonic()
        outcomes = [journal.receive(card, headers={"source": BANK_ID}) for card in inputs]
    assert outcomes == ["IGNORED", "IGNORED", "ACCEPTED", "DUPLICATE"]
    return started


def receive_file(tmp_path, journal, when):
    external = soap_identity("branch-ref", IDENTITY["externalId"])
    day = datetime.fromisoformat(when).astimezone(ZoneInfo(BANK["zone"])).date()
    rows = [f"D,{CARD},{external},{DATA['purchaseMinor']},{when}"]
    # A hundred lines in the same business file, with 96 other transactions for a second member.
    rows.extend(f"D,batch-{i},C-00044,100,{when}" for i in range(96))
    rows += rows[:2] + [f"D,missing,,100,{when}"]
    lines = [f"H,close-1,{day},THB", *rows, "T,close-1,100,209800"]
    with pytest.raises(ValueError):
        import_batch(journal, "\n".join(lines[:-1]))
    assert journal.pending() == 0
    text = file_roundtrip(tmp_path, "settlements.csv", "\n".join(lines).encode()).decode()
    started = time.monotonic()
    for _ in range(2):
        assert import_batch(journal, text) == {
            "ACCEPTED": 97, "DUPLICATE": 2, "REJECTED": 1, "acceptedMinor": 109600}
    return started


def test_bank_journey(http, bus, card_rule, mapper, tmp_path):
    def opt_in(headers):
        response = http.post(MOBILE + "/opt-in", headers=headers, json={"tcsVersion": 1}, timeout=5)
        response.raise_for_status()

    def balances(headers=HEADERS):
        response = http.get(MOBILE + "/balance", headers=headers, timeout=5)
        response.raise_for_status()
        body = response.json()
        return body["redeemableBalance"], body["qualifyingBalance"]

    opt_in(HEADERS)
    assert balances() == (0, 0)
    owner = DATA["bankCustomer"]
    scenario = {**IDENTITY, "accountNumber": DATA["accountNumber"], "mode": {"sync": "disconnect", "callback": "malformed", "batch": "paid"}[MODE]}
    url = f"{config.PAYMENT_HUB}/scenario/{owner}"
    http.put(url, json=scenario, timeout=4).raise_for_status()
    if MODE == "batch":
        second = {**HEADERS, "X-External-Customer-Id": "C-00044"}
        opt_in(second)
    when = timestamp()
    with Journal(tmp_path / "events.sqlite", mapper, BANK) as journal:
        if MODE == "batch":
            started = receive_file(tmp_path, journal, when)
        else:
            inputs = [{**IDENTITY, "currency": DATA["currency"], "stage": stage, "transactionId": CARD,
                       "amount": "1000", "occurredAt": when} for stage in ("INITIATED", "AUTHORISED", "SETTLED", "SETTLED")]
            started = receive_stages(bus, journal, inputs)
        journal.deliver(lambda event, headers: bus.produce_json("loyalty.ingress.v2", event["externalId"],
                                                                 event, headers={"source": BANK_ID, **headers}))
        assert journal.pending() == 0
    poll(balances, lambda b: b == (1000, 1000), timeout_s=25, what="one 1000-point accrual")
    if MODE == "batch":
        poll(lambda: balances(second), lambda b: b == (96, 96), timeout_s=60, what="96 other batch effects")
    elapsed = time.monotonic() - started
    from database import snapshot
    grants = snapshot("core", """
        SELECT g.event_id, l.redeemable_delta AS points, l.qualifying_delta AS tier
        FROM payment_grant g JOIN point_ledger l USING(entry_id)
        WHERE g.event_id LIKE 'batch-%' OR g.event_id LIKE 'card-bank-%'
    """)
    expected = [(CARD, 1000, 1000)]
    if MODE == "batch":
        expected.extend((f"batch-{i}", 1, 1) for i in range(96))
    assert sorted((r["event_id"], r["points"], r["tier"]) for r in grants) == sorted(expected)
    reward = active_reward(http, "CASHBACK", {"amountMinor": DATA["payoutMinor"], "currency": DATA["currency"]},
                           inventory=1, cost=300)
    catalogue = config.MOBILE_BFF + "/v2/me/programs/1/rewards"
    offers = http.get(catalogue, headers=HEADERS, timeout=6).json()["items"]
    quote = next(item for item in offers if item["rewardId"] == reward)
    assert (quote["pointCost"], quote["rewardRevision"]) == (300, 1)
    body = {"rewardId": reward, "programId": 1, "accountNumber": DATA["accountNumber"],
            "rewardRevision": quote["rewardRevision"]}

    def redeem():
        return http.post(config.MOBILE_BFF + "/v2/redemptions",
                         headers={**HEADERS, "Idempotency-Key": "payout-" + BANK_ID}, json=body, timeout=10)

    submitted = redeem()
    assert submitted.status_code == 202, submitted.text
    sid = submitted.json()["redemptionId"]
    assert redeem().json()["redemptionId"] == sid
    # Pause while Core is holding 300. Only future orders may use the new price.
    path = f"/rewards/{reward}"
    pause = {"status": "DRAFT", "pointCost": 450, "expectedVersion": 1}
    revised = admin(http, "PATCH", path, pause)
    assert (revised["status"], revised["rewardRevision"], revised["pointCost"]) == ("DRAFT", 2, 450)
    assert redeem().json()["redemptionId"] == sid
    pending = admin(http, "PATCH", path, {"status": "ACTIVE"}, expected=202)
    assert decide(http, pending, "APPROVED")["appliedRef"] == reward
    admin(http, "PATCH", path, pause, expected=409)
    stale = http.post(config.MOBILE_BFF + "/v2/redemptions", headers={**HEADERS, "Idempotency-Key": "stale-quote"},
                      json=body, timeout=6)
    assert stale.status_code == 409 and "QUOTE_CHANGED" in stale.text, stale.text
    if MODE == "sync":
        http.put(url, json={"mode": "paid"}, timeout=4).raise_for_status()
    else:
        key, = pending_ids()
        restart("bank-adapter")
        assert pending_ids() == [key]
        if MODE == "callback":
            http.put(url, json={"mode": "paid"}, timeout=4).raise_for_status()
        complete_async(key, tmp_path)
    poll(lambda: read_json(config.MOBILE_BFF + f"/redemptions/{sid}"),
         lambda r: r and r["status"] == "COMPLETED", timeout_s=30, what="confirmed payout")
    assert balances() == (700, 1000)
    assert snapshot("redemption", f"SELECT reward_revision, point_cost FROM redemption_saga WHERE saga_id={sid}") == [
        {"reward_revision": 1, "point_cost": 300}]
    assert snapshot("redemption", f"SELECT reward_revision, point_cost FROM reward WHERE reward_id={reward}") == [
        {"reward_revision": 2, "point_cost": 450}]
    assert redeem().json()["redemptionId"] == sid
    refund = {"schemaVersion": 2, "channel": "reversal", **IDENTITY,
              "event": {"eventId": "refund-" + BANK_ID, "reversalEventId": "refund-" + BANK_ID,
                        "originalEventId": CARD, "amountMinor": DATA["refundMinor"],
                        "currency": DATA["currency"], "occurredAt": timestamp()}}
    for _ in range(2):
        bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], refund)
    poll(balances, lambda b: b == (500, 800), timeout_s=20, what="one 20% refund")
    statement = f"{config.PAYMENT_HUB}/statement/{owner}"
    rows = read_json(statement)
    assert [(row["requests"], row["amount"], row["currency"], row["status"]) for row in rows] == [
        (1, DATA["payoutMinor"], DATA["currency"], "PAID")]
    restart("payment-hub")
    poll(lambda: read_json(statement), lambda value: value == rows, interval=0.2, what="durable bank statement")
    assert balances() == (500, 800)
    result = {"bank": BANK_ID, "mode": MODE, "ingressSeconds": round(elapsed, 3),
              "points": balances(), "orders": len(rows), "payoutMinor": rows[0]["amount"],
              "currency": rows[0]["currency"], "profileVersion": BANK["version"],
              "input": f"simulators/{BANK_ID}/journey.json",
              "accruals": len(grants), "reconciliation": reconciled()}
    Path(os.environ["E2E_SIMULATOR_REPORT"]).write_text(json.dumps(result))


def test_archive_recovers_an_unpublished_purchase_once(http, bus, card_rule, mapper, tmp_path):
    customer = {"bank-a": "99013", "bank-b": "93b13680-c233-409a-a57b-100000000002", "bank-c": "C-00048"}[BANK_ID]
    headers = {**HEADERS, "X-External-Customer-Id": customer}
    http.post(MOBILE + "/opt-in", headers=headers, json={"tcsVersion": 1}, timeout=6).raise_for_status()
    state, source = tmp_path / "delivery", tmp_path / "source"
    with SourceArchive.create(source, BANK) as archive, Journal(state, mapper, BANK, archive=archive) as journal:
        start = archive.checkpoint()
        card = {**IDENTITY, "externalId": customer, "transactionId": "recovered-" + BANK_ID,
                "currency": DATA["currency"], "amount": "37", "stage": "SETTLED", "occurredAt": timestamp()}
        assert journal.receive(card, headers={"source": BANK_ID}) == "ACCEPTED"
        end = archive.checkpoint()
    state.unlink()

    def publish(event, metadata):
        bus.produce_json("loyalty.ingress.v2", event["externalId"], event, headers=metadata)

    with SourceArchive(source, BANK) as archive:
        for _ in range(2):
            archive.replay(publish, after=start, through=end)
    poll(lambda: http.get(MOBILE + "/balance", headers=headers, timeout=5).json(),
         lambda result: result["redeemableBalance"] == result["qualifyingBalance"] == 37,
         timeout_s=20, what="one recovered purchase")
    reconciled()


def test_other_channels_and_account_closure(http, bus):
    customer = {"bank-a": "99005", "bank-b": "49fcad1d-fca0-4d7c-b0a3-4baef4c843e5", "bank-c": "C-00045"}[BANK_ID]
    headers = {**HEADERS, "X-External-Customer-Id": customer}
    http.post(MOBILE + "/opt-in", headers=headers, json={"tcsVersion": 1}, timeout=6).raise_for_status()
    identity = {"source": DATA["source"], "externalId": customer}
    member = admin(http, "POST", "/v2/members/lookup", identity, checker=True)[0]

    def send(channel, suffix, **fields):
        identifier = BANK_ID + "-" + suffix
        message = {"schemaVersion": 2, "channel": channel, **identity,
                   "event": {"eventId": identifier, "occurredAt": timestamp(), **fields}}
        bus.produce_json("loyalty.ingress.v2", customer, message, headers={"source": BANK_ID})
        return identifier

    invalid = send("term_deposit", "invalid", termMonths=0, amountMinor=1, currency=DATA["currency"])
    bus.await_message("loyalty.ingress.v2.dlq", lambda m: m["event"]["eventId"] == invalid, timeout_s=10)
    for channel, field in [("payment", {"paymentType": "TOPUP"}), ("term_deposit", {"termMonths": 6})]:
        key = send(channel, channel, amountMinor=DATA["purchaseMinor"], currency=DATA["currency"], **field)
        translated = bus.await_message(config.TOPIC_EARN_TRANSLATED, lambda m: m["eventId"] == key, timeout_s=10)
        assert translated["customerId"] == member["customerId"]
    from database import snapshot
    poll(lambda: snapshot("core", f"SELECT count(*) AS total FROM payment_earn WHERE member_id={member['memberId']}"),
         lambda result: result[0]["total"] == 2, timeout_s=15, what="two zero-grant receipts")
    send("customer_lifecycle", "closed", lifecycleType="CUSTOMER_CLOSED")
    state = config.CORE + f"/members/{member['memberId']}/programs/1/projection"
    poll(lambda: read_json(state), lambda m: m and m["status"] == "CLOSED" and m["redeemableBalance"] == 0,
         timeout_s=15, what="closed membership")


    reconciled()


def reconciled():
    from reconcile import report

    result = poll(report, lambda r: not r["issues"], timeout_s=25, what="ledger to bank statement")
    assert result == report()
    return result


def test_historical_targets_and_refund(http, bus, card_rule):
    count = len(BANK["programs"])
    from database import psql, snapshot

    customer = {"bank-a": "99009", "bank-b": "89f1113a-509b-4757-89a4-dea581d22a21", "bank-c": "C-00046"}[BANK_ID]
    identity = {**IDENTITY, "externalId": customer}
    headers = {**HEADERS, "X-External-Customer-Id": customer}
    base = config.MOBILE_BFF + "/v2/me/programs/"

    def join(n):
        resp = http.post(base + str(n) + "/opt-in", headers=headers, json={"tcsVersion": 1}, timeout=6)
        assert resp.status_code == 200 and resp.json()["programCode"] == BANK["programs"][n-1]["code"], resp.text

    def balances(n):
        result = []
        for program in range(1, n+1):
            response = http.get(base + str(program) + "/balance", headers=headers, timeout=5)
            response.raise_for_status()
            balance = response.json()
            assert balance["redeemableBalance"] == balance["qualifyingBalance"]
            result.append(balance["redeemableBalance"])
        return result

    earlier = timestamp(days=-1)
    enrolled = min(count, 2)
    for n in range(1, enrolled + 1):
        join(n)
    message = {"schemaVersion": 2, "channel": "card_spend", **identity, "event": {
        "eventId": "before-enrollment", "amountMinor": DATA["purchaseMinor"], "currency": DATA["currency"],
        "occurredAt": earlier}}
    for _ in range(2):
        bus.produce_json("loyalty.ingress.v2", customer, message)
    bus.produce_json("loyalty.ingress.v2", customer, {
        "schemaVersion": 2, "channel": "reversal", **identity, "event": {
            "eventId": "before-refund", "reversalEventId": "before-refund",
            "originalEventId": "before-enrollment", "amountMinor": DATA["purchaseMinor"],
            "currency": DATA["currency"], "occurredAt": timestamp()}})
    poll(lambda: psql("core", "SELECT reason FROM payment_refund WHERE reversal_id='before-refund'"),
         lambda value: value == "NO_POINTS", timeout_s=25, what="late pre-enrollment event")
    assert psql("earning", "SELECT resolution FROM earn_event_log WHERE event_id='before-enrollment'") == "NO_ELIGIBLE_MEMBERS"
    assert psql("core", "SELECT count(*) FROM payment_earn WHERE event_id='before-enrollment'") == "0"
    assert balances(enrolled) == [0] * enrolled
    reconciled()
    evidence = {"priorDay": True, "deliveries": 2, "balances": balances(enrolled), "refund": "NO_POINTS"}
    Path(os.environ["E2E_SIMULATOR_REPORT"]).with_name("eligibility.json").write_text(json.dumps(evidence))
    if count == 1:
        return

    psql("earning", """
        INSERT INTO earn_source_cap(program_id, earn_source_code, daily_cap)
        VALUES (1,'CARD_SPEND',200),(2,'CARD_SPEND',40)
    """)
    fault = config.CORE_PROXY + "/fault/split-event/"
    http.put(fault + "p2", timeout=5).raise_for_status()
    event = {"schemaVersion": 2, "channel": "card_spend", **identity,
             "event": {"eventId": "split-event", "occurredAt": timestamp(),
                       "amountMinor": 10000, "currency": DATA["currency"]}}
    bus.produce_json("loyalty.ingress.v2", customer, event)
    translated = bus.await_message(config.TOPIC_EARN_TRANSLATED, lambda m: m["eventId"] == "split-event", timeout_s=15)
    poll(lambda: http.get(fault + "p2", timeout=3).status_code, lambda status: status == 200,
         timeout_s=16, what="P2 rejected while P1 succeeds")
    assert balances(2) == [100, 0]
    if count == 3:
        join(3)
    bus.produce_json(config.TOPIC_EARN_TRANSLATED, customer, translated)
    refund = {"schemaVersion": 2, "channel": "reversal", **identity,
              "event": {"eventId": "split-half", "reversalEventId": "split-half", "originalEventId": "split-event",
                        "occurredAt": timestamp(), "amountMinor": 5000, "currency": DATA["currency"]}}
    bus.produce_json("loyalty.ingress.v2", customer, refund)
    poll(lambda: balances(2), lambda value: value == [50, 0], timeout_s=20, what="P1 refunded before P2 posts")
    assert psql("core", "SELECT status FROM payment_refund WHERE reversal_id='split-half'") == "WAITING"
    http.put(fault + "clear", timeout=5).raise_for_status()
    restart("loyalty-earning")
    for _ in range(2):
        bus.produce_json(config.TOPIC_EARN_TRANSLATED, customer, translated)
        bus.produce_json("loyalty.ingress.v2", customer, refund)
    expected = [50, 20, 0][:count]
    poll(lambda: balances(count), lambda value: value == expected, timeout_s=55, what="only P2 resumes")
    grants = snapshot("core", """
        SELECT p.program_id, l.redeemable_delta AS grant, d.redeemable_delta AS reversal
        FROM payment_grant p JOIN point_ledger l USING(entry_id)
        JOIN payment_clawback c ON c.original_entry_id=l.entry_id
        JOIN point_ledger d ON d.entry_id=c.reversed_entry_id AND d.member_id=l.member_id
        WHERE p.event_id='split-event' ORDER BY p.program_id
    """)
    assert [(v["program_id"], v["grant"], v["reversal"]) for v in grants] == [(1, 100, -50), (2, 40, -20)]
    assert psql("earning", """
        SELECT c.remaining FROM cap_counter c JOIN idempotency_key k USING(member_id,program_id)
        WHERE k.event_id='split-event' AND c.program_id=1 AND c.rule_id < 0
    """) == "100"
    result = {"grants": grants, "balances": balances(count), "reconciliation": reconciled()}
    Path(os.environ["E2E_SIMULATOR_REPORT"]).with_name("split.json").write_text(json.dumps(result))


def test_program_cutover_preserves_other_programs_and_original_receipts(http, bus, card_rule):
    from database import snapshot
    from test_policy import publish

    customer = {"bank-a": "99011", "bank-b": "93b13680-c233-409a-a57b-100000000001", "bank-c": "C-00047"}[BANK_ID]
    headers = {**HEADERS, "X-External-Customer-Id": customer}
    programs = [p["id"] for p in BANK["programs"]]
    for program in programs:
        http.post(config.MOBILE_BFF + f"/v2/me/programs/{program}/opt-in", headers=headers,
                  json={"tcsVersion": 1}, timeout=5).raise_for_status()
    policy = {"dslVersion": 2, "earnSource": "CARD_SPEND", "groups": {"base": "STACK"},
              "benefits": [{"key": "bonus", "group": "base", "priority": 1, "balance": "BOTH",
                            "when": "true", "points": "amount * 2"}]}
    query = """SELECT g.event_id, g.program_id, g.entry_id, l.redeemable_delta AS points
               FROM payment_grant g JOIN point_ledger l USING (entry_id)
               WHERE g.event_id LIKE 'cutover-%' ORDER BY g.event_id, g.program_id"""
    messages = []
    for stage, shadow in enumerate((True, False, True), start=1):
        revision = publish(http, dict(policy, shadow=shadow))
        policy["previousRuleId"] = revision
        key = f"cutover-{stage}"
        message = {"schemaVersion": 2, "channel": "card_spend", "source": IDENTITY["source"],
                   "externalId": customer, "event": {"eventId": key, "occurredAt": timestamp(),
                   "amountMinor": DATA["purchaseMinor"] // 100, "currency": DATA["currency"]}}
        bus.produce_json("loyalty.ingress.v2", customer, message)
        messages.append(bus.await_message(config.TOPIC_EARN_TRANSLATED, lambda m: m["eventId"] == key, timeout_s=15))
        rows = poll(lambda: snapshot("core", query), lambda data: len(data) == stage * len(programs),
                    timeout_s=20, what="one award per enrolled program")
        trace = admin(http, "GET", "/programs/1/policies/decisions?eventId=" + key)
        assert trace["ruleId"] == revision and trace["state"] == ("SHADOW" if shadow else "APPLIED")
        assert trace["result"]["grants"] == {"bonus": 20}
        assert [(r["program_id"], r["points"]) for r in rows if r["event_id"] == key] == [
            (p, 20 if p == 1 and not shadow else 10) for p in programs]
    for message in reversed(messages):
        bus.produce_json(config.TOPIC_EARN_TRANSLATED, customer, message)
    # Same Kafka partition and key. Wait for a new receipt behind all replays.
    marker = {**messages[-1], "eventId": "replay-fence", "occurredAt": timestamp()}
    bus.produce_json(config.TOPIC_EARN_TRANSLATED, customer, marker)
    poll(lambda: snapshot("core", "SELECT program_id FROM payment_earn WHERE event_id='replay-fence'"),
         lambda data: len(data) == len(programs), timeout_s=20, what="all replays consumed")
    assert snapshot("core", query) == rows
    path = Path(os.environ["E2E_SIMULATOR_REPORT"])
    report = json.loads(path.read_text())
    report.update(cutover=rows, reconciliation=reconciled())
    path.write_text(json.dumps(report))
