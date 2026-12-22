"""Wire-level contract checks. All identifiers, payment requests and bank responses are synthetic."""
import pytest
import requests


@pytest.fixture
def card(profile):
    source = profile["identity"]
    value = {"CIF": "00123", "UUID": "01234567-89ab-4cde-8f01-0123456789ab", "TEXT": "A-00042"}
    currency = next(iter(profile["currencies"]))
    return {"source": source["source"], "externalId": value[source["format"]], "stage": "SETTLED",
            "transactionId": "txn-001", "currency": currency, "amount": "1234" if currency == "VND" else "12.34",
            "occurredAt": "2026-02-28T23:58:59Z", "futureField": 42}


def check_event(card, result):
    assert type(result["schemaVersion"]) is int and type(result["event"]["amountMinor"]) is int
    assert result == {"schemaVersion": 2, "channel": "card_spend", "source": card["source"],
                      "externalId": card["externalId"], "event": {"eventId": card["transactionId"],
                      "occurredAt": card["occurredAt"], "amountMinor": 1234, "currency": card["currency"]}}


def test_declared_capabilities(adapter, required):
    capabilities = requests.get(adapter + "/capabilities", timeout=3).json()["capabilities"]
    assert required <= set(capabilities)


@pytest.mark.parametrize("transaction_id", ["txn-001", "review-ĐàNẵng"])
def test_settlement_and_replay(adapter, required, card, transaction_id):
    card["transactionId"] = transaction_id
    if "card" not in required:
        pytest.skip("card not selected")
    for stage in ("INITIATED", "AUTHORISED", "SETTLED", "AUTHORISED", "SETTLED"):
        response = requests.post(adapter + "/map/card", json={**card, "stage": stage}, timeout=4)
        if stage != "SETTLED":
            assert response.status_code == 204
        else:
            assert response.status_code == 200
            check_event(card, response.json())


@pytest.mark.parametrize("field,value", [("source", "WRONG"), ("externalId", None), ("externalId", 123),
                                         ("currency", "EUR"), ("occurredAt", "oops"), ("amount", "1.005"),
                                         ("amount", "0"), ("amount", "9223372036854775808"),
                                         ("transactionId", ""), ("stage", "UNKNOWN")])
def test_invalid_input(adapter, required, card, field, value):
    if "card" not in required:
        pytest.skip("card not selected")
    response = requests.post(adapter + "/map/card", json={**card, field: value}, timeout=4)
    assert response.status_code == 400
    assert response.json() == {"code": "INVALID_FIELD", "field": field}


@pytest.mark.parametrize("order,outcome", [("ok", "PAID"), ("decline", "DECLINED"), ("lost", "PENDING"),
                                           ("temporary", "PENDING"), ("wrong", "PENDING"), ("partial", "PENDING")])
def test_payout_and_lookup(adapter, required, bank, card, order, outcome):
    if "payout" not in required:
        pytest.skip("payout not selected")
    body = {k: card[k] for k in ("source", "externalId", "currency")}
    body.update(accountNumber="000042", orderId=order, amountMinor=1234)
    offset = len(bank.bookings)
    response = requests.post(adapter + "/v2/disbursements", json=body, headers={"Idempotency-Key": order}, timeout=5)
    assert response.status_code == (202 if outcome == "PENDING" else 200)
    expected = {"status": outcome, "orderId": order}
    if outcome == "PAID":
        expected["externalRef"] = "ref-" + order
    assert response.json() == expected
    if order == "lost":
        for _ in range(2):
            result = requests.get(adapter + "/disbursements/" + order, timeout=5).json()
            assert result == {"orderId": order, "status": "PAID", "externalRef": "ref-" + order}
        assert bank.lookups[-2:] == ["/disbursements/lost"] * 2
    assert bank.bookings[offset:] == [("/v2/disbursements", order, body)]


@pytest.mark.parametrize("field,bad", [("eventId", "random-replay-id"), ("amountMinor", 12), ("amountMinor", 1234.0)])
def test_kit_rejects_broken_mapping(card, field, bad):
    result = {"schemaVersion": 2, "channel": "card_spend", "source": card["source"],
              "externalId": card["externalId"], "event": {"eventId": "txn-001", "occurredAt": card["occurredAt"],
              "amountMinor": 1234, "currency": card["currency"]}}
    check_event(card, result)
    result["event"][field] = bad
    with pytest.raises(AssertionError):
        check_event(card, result)


def test_legacy_cif_payout_uses_same_order_and_vnd_units(adapter, required, bank):
    if "payout" not in required:
        pytest.skip("payout not selected")
    body = {"orderId": "legacy", "customerId": 123, "accountNumber": "000042", "amount": 5000, "currency": "VND"}
    response = requests.post(adapter + "/disbursements", json=body,
                             headers={"Idempotency-Key": "legacy"}, timeout=5)
    assert response.status_code == 200
    assert response.json() == {"status": "PAID", "orderId": "legacy", "externalRef": "ref-legacy"}
    assert bank.bookings[-1] == ("/v2/disbursements", "legacy", {"orderId": "legacy", "source": "CIF",
                                 "externalId": "123", "accountNumber": "000042", "amountMinor": 5000,
                                 "currency": "VND"})
