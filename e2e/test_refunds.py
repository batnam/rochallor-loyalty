"""Refunds are amounts per event, in the same currency as the original earn."""
from uuid import uuid4

import pytest

import config
from test_full_flow import admin, decide, poll, timestamp


def activate_topup(http):
    source = next(s for s in admin(http, "GET", "/programs/1/earn-sources") if s["earnSourceCode"] == "TOPUP")
    rule = {"dslVersion": 1, "earnSource": "TOPUP",
            "rows": [{"when": {"amount": "*"}, "earn": {"type": "RATE", "perAmount": 3, "points": 10}}]}
    result = admin(http, "POST", "/programs/1/rules",
                   {"earnSourceId": source["earnSourceId"], "dslJson": rule,
                    "effectiveFrom": timestamp(-1)}, expected=201)
    rid = result["ruleId"]
    approval = admin(http, "PATCH", f"/rules/{rid}", {"status": "ACTIVE"}, expected=202)
    assert decide(http, approval, "APPROVED")["appliedRef"] == rid
    return rid


@pytest.fixture(scope="module")
def topup_rule(http):
    rid = activate_topup(http)
    yield rid
    admin(http, "PATCH", f"/rules/{rid}", {"status": "ARCHIVED"})


@pytest.fixture
def payment(http, topup_rule):
    customer = uuid4().int % 10**14
    http.post(config.MOBILE_BFF + "/me/programs/1/opt-in",
              json={"customerId": customer, "tcsVersion": 1}, timeout=10).raise_for_status()
    return {"customerId": customer, "eventId": str(uuid4()), "occurredAt": timestamp(),
            "schemaVersion": 1, "amount": 3, "currency": "VND", "paymentType": "TOPUP"}


def send(bus, topic, event):
    bus.produce_json(f"loyalty.ingress.{topic}.v1", str(event["customerId"]), event,
                     headers={"source": "e2e-harness"})


def refund(payment, amount, **overrides):
    rid = str(uuid4())
    return {"eventId": rid, "reversalEventId": rid, "originalEventId": payment["eventId"],
            "customerId": payment["customerId"], "occurredAt": timestamp(),
            "schemaVersion": 1, "amount": amount, "currency": payment["currency"], **overrides}


def points(http, payment):
    result = http.get(config.MOBILE_BFF + "/me/programs/1/balance",
                      params={"customerId": payment["customerId"]}, timeout=5).json()
    return result["redeemableBalance"], result["qualifyingBalance"]


def test_cumulative_thirds_reclaim_3_3_4_with_replay(http, bus, payment):
    send(bus, "payment", payment)
    poll(lambda: points(http, payment), lambda b: b == (10, 10), timeout_s=15, what="10 granted points")
    for remaining, debit in [(7, 3), (4, 3), (0, 4)]:
        part = refund(payment, 1)
        send(bus, "reversal", part)
        event = bus.await_message("loyalty.ledger.points_clawed_back.v1",
                                  lambda e: e.get("reversalEventId") == part["reversalEventId"], timeout_s=15)
        assert event["reversedRedeemable"] == event["reversedQualifying"] == -debit
        send(bus, "reversal", part)
        assert points(http, payment) == (remaining, remaining)


def refund_case(http, reversal_id):
    response = http.get(config.CORE + "/reconciliation/refunds", timeout=3)
    response.raise_for_status()
    return next((row for row in response.json() if row["reversalId"] == reversal_id), None)


def test_early_refund_waits_for_complete_grants(http, bus, payment):
    early = refund(payment, 2)
    send(bus, "reversal", early)
    poll(lambda: refund_case(http, early["reversalEventId"]), lambda r: r and r["status"] == "WAITING",
         timeout_s=15, what="refund persisted before original")
    send(bus, "reversal", early)
    send(bus, "payment", payment)
    received = bus.await_message("loyalty.ledger.points_clawed_back.v1",
                                 lambda e: e.get("reversalEventId") == early["reversalEventId"], timeout_s=15)
    assert received["reversedRedeemable"] == -6 and len(received["entryIds"]) == 1
    assert points(http, payment) == (4, 4)
    assert refund_case(http, early["reversalEventId"]) is None


def test_invalid_and_conflicting_refunds_never_debit_again(http, bus, payment):
    send(bus, "payment", payment)
    poll(lambda: points(http, payment), lambda b: b == (10, 10), timeout_s=15, what="original earn")
    for part, reason in [(refund(payment, 2, currency="USD"), "CURRENCY_MISMATCH"),
                         (refund(payment, 1, customerId=payment["customerId"] + 1), "CUSTOMER_MISMATCH"),
                         (refund(payment, 4), "EXCEEDS_ORIGINAL"),
                         (refund(payment, 0.5), "INVALID_AMOUNT_OR_CURRENCY")]:
        send(bus, "reversal", part)
        poll(lambda: refund_case(http, part["reversalEventId"]), lambda r: r and r["reason"] == reason,
             timeout_s=10, interval=0.2, what=reason)
        assert points(http, payment) == (10, 10)
    for amount in (0, -1):
        invalid = refund(payment, amount)
        send(bus, "reversal", invalid)
        dead = bus.await_message("loyalty.ingress.reversal.v1.dlq",
                                 lambda e: e.get("eventId") == invalid["eventId"], timeout_s=10)
        assert dead == invalid and points(http, payment) == (10, 10)
    valid = refund(payment, 1)
    send(bus, "reversal", valid)
    send(bus, "reversal", {**valid, "eventId": str(uuid4()), "amount": 2})
    poll(lambda: refund_case(http, valid["reversalEventId"]), lambda r: r and r["conflictingReplay"],
         timeout_s=10, interval=0.2, what="conflicting replay")
    assert points(http, payment) == (7, 7)


def test_multiple_rules_use_post_cap_grants_without_restoring_cap(http, bus, payment):
    second = activate_topup(http)
    try:
        send(bus, "payment", payment)
        poll(lambda: points(http, payment), lambda b: b == (15, 15), timeout_s=15, what="source cap")
        part = refund(payment, 1)
        send(bus, "reversal", part)
        event = bus.await_message("loyalty.ledger.points_clawed_back.v1",
                                  lambda e: e.get("reversalEventId") == part["reversalEventId"], timeout_s=15)
        assert event["reversedRedeemable"] == event["reversedQualifying"] == -4
        assert len(set(event["entryIds"])) == 2
        assert points(http, payment) == (11, 11)
        # An early refund exposes when the zero-point evaluation really finished.
        another = {**payment, "eventId": str(uuid4())}
        early = refund(another, 3)
        send(bus, "reversal", early)
        poll(lambda: refund_case(http, early["reversalEventId"]), bool, timeout_s=10, what="early refund")
        send(bus, "payment", another)
        poll(lambda: refund_case(http, early["reversalEventId"]), lambda r: r is None,
             timeout_s=15, what="no-grant completion")
        assert points(http, payment) == (11, 11)
    finally:
        admin(http, "PATCH", f"/rules/{second}", {"status": "ARCHIVED"})
