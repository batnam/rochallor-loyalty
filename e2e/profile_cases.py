"""Invoked explicitly for one isolated lab deployment by run_profiles.py."""
import json
import os
from pathlib import Path

from test_external_customer import exercise_customer, transfer_rule
from test_full_flow import admin


def test_configured_customer(http, bus, transfer_rule):
    doc = json.loads(Path(os.environ["E2E_BANK_PROFILE"]).read_text())
    sample = {
        "CIF": ("90001", "VND", 300, 100, 5000),
        "UUID": ("cc7983d4-7ae6-4622-9ed9-28d6bf6c28c0", "USD", 30015, 10005, 1234),
        "TEXT": ("C-00042", "THB", 30015, 10005, 3210)
    }
    customer, currency, original, refund, payout = sample[doc["identity"]["format"]]
    exercise_customer(http, bus, currency, original, refund, payout, doc["identity"]["source"], customer, doc)
    for resource in ("rules", "rewards", "campaigns"):
        items = admin(http, "GET", f"/programs/1/{resource}")
        assert items and all(row["programCode"] == doc["programs"][0]["code"] for row in items), resource
        samples = {"VND 50,000 Cashback", "Coffee Voucher", "Dining Double Points May"}
        assert all(row["status"] == "ARCHIVED" for row in items if row.get("name") in samples), resource


def test_legacy_cif_redemption_through_adapter(http):
    from uuid import uuid4
    import config
    from test_full_flow import active_reward, timestamp

    doc = json.loads(Path(os.environ["E2E_BANK_PROFILE"]).read_text())
    if doc["identity"]["source"] != "CIF":
        # Legacy enrolment is closed on external-only deployments.
        attempt = http.post(config.MOBILE_BFF + "/me/programs/1/opt-in",
                            json={"customerId": 90505, "tcsVersion": 1}, timeout=5)
        assert attempt.status_code == 409, attempt.text
        return
    customer = 90505
    http.post(config.MOBILE_BFF + "/me/programs/1/opt-in",
              json={"customerId": customer, "tcsVersion": 1}, timeout=5).raise_for_status()
    member = admin(http, "GET", f"/members?customerId={customer}", checker=True)[0]["memberId"]
    http.post(config.CORE + "/ledger/earn", json={
        "memberId": member, "programId": 1, "sourceRef": str(uuid4()), "earnSourceCode": "CARD_SPEND",
        "redeemableDelta": 100, "qualifyingDelta": 100, "currency": "VND", "occurredAt": timestamp(),
    }, timeout=10).raise_for_status()
    reward = active_reward(http, "CASHBACK", {"amount": 5000, "currency": "VND"}, inventory=1)
    http.put(f"{config.PAYMENT_HUB}/scenario/{customer}", json={"source": "CIF", "externalId": str(customer),
             "accountNumber": "00005", "mode": "paid"}, timeout=3).raise_for_status()
    response = http.post(config.MOBILE_BFF + "/redemptions", headers={"Idempotency-Key": str(uuid4())},
                         json={"customerId": customer, "programId": 1, "rewardId": reward, "accountNumber": "00005"},
                         timeout=10)
    assert response.status_code == 200 and response.json()["status"] == "COMPLETED", response.text
    rows = http.get(f"{config.PAYMENT_HUB}/statement/{customer}", timeout=3).json()
    assert [(r["amount"], r["requests"]) for r in rows] == [(5000, 1)]
