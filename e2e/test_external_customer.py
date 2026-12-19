"""The bank identity must survive every boundary without treating a customer number as a member."""
from uuid import uuid4

import pytest

import config
from test_full_flow import active_reward, admin, decide, poll, timestamp


@pytest.fixture(scope="module")
def transfer_rule(http):
    source = next(s for s in admin(http, "GET", "/programs/1/earn-sources") if s["earnSourceCode"] == "FUND_TRANSFER")
    rule = {"dslVersion": 1, "earnSource": "FUND_TRANSFER",
            "rows": [{"when": {"amount": "*"}, "earn": {"type": "RATE", "perAmount": 1, "points": 1}}]}
    rid = admin(http, "POST", "/programs/1/rules", {"earnSourceId": source["earnSourceId"],
                "dslJson": rule, "effectiveFrom": timestamp(-1)}, expected=201)["ruleId"]
    pending = admin(http, "PATCH", f"/rules/{rid}", {"status": "ACTIVE"}, expected=202)
    assert decide(http, pending, "APPROVED")["appliedRef"] == rid
    yield rid
    admin(http, "PATCH", f"/rules/{rid}", {"status": "ARCHIVED"})


@pytest.mark.parametrize("currency,original,refund,payout", [
    ("VND", 300, 100, 5000), ("USD", 30015, 10005, 1234), ("THB", 30015, 10005, 3210)])
def test_one_external_customer_across_mobile_admin_and_kafka(http, bus, transfer_rule, currency, original, refund, payout):
    exercise_customer(http, bus, currency, original, refund, payout, "RETAIL", str(uuid4()))


def exercise_customer(http, bus, currency, original, refund, payout, source, external, profile=None):
    identity = {"source": source, "externalId": external}
    headers = {"X-Identity-Source": source, "X-External-Customer-Id": external}
    mobile = config.MOBILE_BFF + "/v2/me/programs/1"
    response = http.post(mobile + "/opt-in", headers=headers, json={"tcsVersion": 1}, timeout=8)
    assert response.status_code == 200, response.text
    if profile:
        assert response.json()["programCode"] == profile["programs"][0]["code"]
    member = admin(http, "POST", "/v2/members/lookup", identity, checker=True)
    assert len(member) == 1
    internal = member[0]["customerId"]
    assert internal != member[0]["memberId"]
    assert http.post(mobile + "/opt-in", headers=headers,
                     json={"customerId": 90001, "tcsVersion": 1}, timeout=5).status_code == 400
    assert http.get(mobile + "/balance", headers={**headers, "X-Identity-Source": "OTHER"},
                    timeout=5).status_code == (409 if profile else 404)

    def balance():
        response = http.get(mobile + "/balance", headers=headers, timeout=5)
        response.raise_for_status()
        return response.json()["redeemableBalance"]

    def send(channel, event):
        bus.produce_json("loyalty.ingress.v2", str(internal),
                         {"schemaVersion": 2, **identity, "channel": channel, "event": event})

    event_id = str(uuid4())
    purchase = {"eventId": event_id, "occurredAt": timestamp(), "paymentType": "FUND_TRANSFER",
                "amountMinor": original, "currency": currency}
    send("payment", purchase)
    poll(balance, lambda n: n == 300, timeout_s=18, what="v2 accrual")
    if source == "CIF" and external == str(internal) and currency != "THB":
        translated = bus.await_message(config.TOPIC_EARN_TRANSLATED,
                                       lambda item: item["eventId"] == event_id, timeout_s=10)
        legacy = {k: v for k, v in purchase.items() if k != "amountMinor"}
        legacy.update(customerId=internal, schemaVersion=1, amount=300 if currency == "VND" else 300.15)
        bus.produce_json("loyalty.ingress.payment.v1", external, legacy, headers={"source": "CIF-REPLAY"})
        replay = bus.await_message(config.TOPIC_EARN_TRANSLATED, lambda item: item["eventId"] == event_id,
                                   source="CIF-REPLAY", timeout_s=10)
        assert replay == translated
    rid = str(uuid4())
    send("reversal", {"eventId": rid, "reversalEventId": rid, "originalEventId": event_id,
                      "amountMinor": refund, "currency": currency, "occurredAt": timestamp()})
    poll(balance, lambda n: n == 200, timeout_s=15, what="refund and v1 replay")

    account = "00005"
    http.put(f"{config.PAYMENT_HUB}/scenario/{internal}",
             json={**identity, "accountNumber": account, "mode": "paid"}, timeout=3).raise_for_status()
    reward = active_reward(http, "CASHBACK", {"amountMinor": payout, "currency": currency}, inventory=1)
    enabled = not profile or profile["payout"]["enabled"]
    for target, state in [("wrong-account", "FAILED"), (account, "COMPLETED")]:
        result = http.post(config.MOBILE_BFF + "/v2/redemptions",
                           headers={**headers, "Idempotency-Key": str(uuid4())},
                           json={"programId": 1, "rewardId": reward, "accountNumber": target}, timeout=10)
        if enabled:
            assert result.status_code == 200 and result.json()["status"] == state, result.text
        else:
            assert result.status_code == 409 and result.json()["code"] == "CASHBACK_DISABLED", result.text
    assert balance() == (100 if enabled else 200)
    bank = http.get(f"{config.PAYMENT_HUB}/statement/{internal}", timeout=3).json()
    if enabled:
        assert sorted(row["status"] for row in bank) == ["DECLINED", "PAID"]
        assert {(row["amount"], row["currency"]) for row in bank} == {(payout, currency)}
    else:
        assert bank == []
    send("customer_lifecycle", {"eventId": str(uuid4()), "occurredAt": timestamp(),
                                "lifecycleType": "CUSTOMER_CLOSED"})
    poll(lambda: http.get(config.CORE + f"/members/{member[0]['memberId']}/programs/1/projection",
                          timeout=5).json()["status"], lambda state: state == "CLOSED", timeout_s=15,
         what="closure for the same external customer")
    retry = http.post(mobile + "/opt-in", headers=headers, json={"tcsVersion": 1}, timeout=8)
    assert retry.status_code == 409 and retry.json()["code"] == "REVERIFICATION_REQUIRED", retry.text


def test_canonical_cif_is_identical_on_both_versions(http, bus, transfer_rule):
    exercise_customer(http, bus, "USD", 30015, 10005, 1234, "CIF", str(uuid4().int % 10**14))


def test_v2_quarantines_invalid_money_and_conflicting_identity(http, bus):
    identity = {"source": "BRANCH", "externalId": "C-" + str(uuid4())}
    response = http.post(config.CORE + "/v2/customer-identities", json=identity, timeout=5)
    response.raise_for_status()
    customer = response.json()["customerId"]
    problems = [{"amountMinor": 0}, {"amountMinor": -1}, {"amountMinor": 1.1}, {"amountMinor": 2**63},
                {"amount": 123}, {"currency": "EUR"}, {"customerId": customer}, {"currency": None}]
    for override in problems:
        event_id = str(uuid4())
        event = {"eventId": event_id, "occurredAt": timestamp(), "currency": "USD", "amountMinor": 5, **override}
        message = {"schemaVersion": 2, **identity, "event": event, "channel": "card_spend"}
        bus.produce_json("loyalty.ingress.v2", str(customer), message)
        dead = bus.await_message("loyalty.ingress.v2.dlq", lambda item: item["event"]["eventId"] == event_id,
                                 timeout_s=10)
        assert dead == message
