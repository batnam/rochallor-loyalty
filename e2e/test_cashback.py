"""FIN-T1–T3. Each case owns a member, reward, request key and synthetic bank statement."""
import os
import time
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4

import pytest
import requests

import config
from conftest import _compose, _wait_healthy
from database import snapshot
from test_full_flow import active_reward, poll, timestamp


@pytest.fixture
def cashback(http):
    customer = uuid4().int % 10**14
    http.post(config.MOBILE_BFF + "/me/programs/1/opt-in",
              json={"customerId": customer, "tcsVersion": 1}, timeout=10).raise_for_status()
    member = http.get(config.CORE + "/members/lookup", params={"programId": 1, "customerId": customer},
                      timeout=5).json()["memberId"]
    http.post(config.CORE + "/ledger/earn", json={
        "memberId": member, "programId": 1, "sourceRef": str(uuid4()), "earnSourceCode": "CARD_SPEND",
        "redeemableDelta": 100, "qualifyingDelta": 100, "currency": "VND", "occurredAt": timestamp(),
    }, timeout=10).raise_for_status()
    rid = active_reward(http, "CASHBACK", {"amount": 5000, "currency": "VND"}, inventory=1)
    return {"customerId": customer, "programId": 1, "accountNumber": "000001", "rewardId": rid}


def scenario(payment, mode):
    requests.put(f"{config.PAYMENT_HUB}/scenario/{payment['customerId']}", json={"mode": mode},
                 timeout=3).raise_for_status()


def submit(payment, key):
    return requests.post(config.MOBILE_BFF + "/redemptions", headers={"Idempotency-Key": key},
                         json=payment, timeout=15)


def statement(payment):
    return requests.get(f"{config.PAYMENT_HUB}/statement/{payment['customerId']}", timeout=3).json()


def balance(payment):
    result = requests.get(config.MOBILE_BFF + "/me/programs/1/balance",
                          params={"customerId": payment["customerId"]}, timeout=5).json()
    return result["redeemableBalance"], result["effectiveRedeemableBalance"]


def test_missing_hold_is_cancelled_before_a_late_reserve_can_arrive(cashback):
    scenario(cashback, "paid")
    fault = f"{config.CORE_PROXY}/fault/{cashback['customerId']}"
    requests.put(fault + "/before-hold", timeout=3).raise_for_status()
    key = str(uuid4())
    started = submit(cashback, key)
    assert started.status_code == 202
    result = poll(lambda: submit(cashback, key).json(), lambda r: r["status"] == "FAILED",
                  timeout_s=15, what="cancel missing reservation")
    assert result["redemptionId"] == started.json()["redemptionId"]
    assert requests.put(fault + "/resume-hold", timeout=5).status_code == 409
    assert submit(cashback, key).json() == result
    assert balance(cashback) == (100, 100) and statement(cashback) == []
    assert requests.get(f"{config.MOBILE_BFF}/rewards/{cashback['rewardId']}",
                        timeout=5).json()["inventoryRemaining"] == 1


def test_disconnect_after_booking_keeps_hold(cashback, http):
    scenario(cashback, "disconnect")
    key = str(uuid4())
    response = submit(cashback, key)
    bank = statement(cashback)
    assert len(bank) == 1 and bank[0]["status"] == "PAID", (response.text, bank, balance(cashback))
    assert response.status_code == 202, (response.text, bank, balance(cashback))
    assert response.json()["status"] == "PENDING"
    assert submit(cashback, key).json()["redemptionId"] == response.json()["redemptionId"]
    alternative = active_reward(http, "CASHBACK", {"amount": 5000, "currency": "VND"}, inventory=1)
    time.sleep(14)  # E2E hold TTL is 12s, Core sweeps once a second.
    assert balance(cashback) == (100, 0)
    assert submit({**cashback, "rewardId": alternative}, str(uuid4())).status_code == 409
    assert statement(cashback) == bank
    scenario(cashback, "paid")
    completed = wait_for_payment(response.json()["redemptionId"])
    assert submit(cashback, key).json() == completed
    assert balance(cashback) == (0, 0)
    assert statement(cashback) == bank


def wait_for_payment(saga_id):
    return poll(lambda: requests.get(f"{config.MOBILE_BFF}/redemptions/{saga_id}", timeout=3).json(),
                lambda result: result["status"] == "COMPLETED", timeout_s=15, what="payout reconciliation")


def test_simultaneous_replays_share_one_order_and_account(cashback):
    scenario(cashback, "paid")
    key = str(uuid4())
    with ThreadPoolExecutor(4) as pool:
        results = list(pool.map(lambda _: submit(cashback, key), range(4)))
    assert {r.status_code for r in results} <= {200, 202}, [r.text for r in results]
    assert len({r.json()["redemptionId"] for r in results}) == 1
    assert submit({**cashback, "accountNumber": "000002"}, key).status_code == 409
    assert submit(cashback, key).json()["status"] == "COMPLETED"
    bank = statement(cashback)
    assert len(bank) == 1 and bank[0]["requests"] == 1
    assert balance(cashback) == (0, 0)


def test_decline_returns_stock_and_points_once(cashback):
    scenario(cashback, "decline")
    key = str(uuid4())
    failed = submit(cashback, key)
    assert failed.status_code == 200 and failed.json()["status"] == "FAILED"
    assert submit(cashback, key).json() == failed.json()
    assert balance(cashback) == (100, 100)
    assert requests.get(f"{config.MOBILE_BFF}/rewards/{cashback['rewardId']}",
                        timeout=5).json()["inventoryRemaining"] == 1
    assert len(statement(cashback)) == 1 and statement(cashback)[0]["status"] == "DECLINED"


def test_last_unit_can_only_fund_one_payout(cashback):
    scenario(cashback, "paid")
    with ThreadPoolExecutor(2) as pool:
        results = list(pool.map(lambda _: submit(cashback, str(uuid4())), range(2)))
    assert sorted(r.status_code for r in results) == [200, 409]
    assert len(statement(cashback)) == 1
    assert balance(cashback) == (0, 0)


@pytest.fixture
def disposable_stack():
    if config.ASSUME_RUNNING and os.environ.get("E2E_ALLOW_RESTART") != "1":
        pytest.skip("process crash requires a disposable Compose project")


def crash_redemption():
    try:
        _compose("kill", "-s", "SIGKILL", "loyalty-redemption", timeout=30)
    finally:
        _compose("start", "loyalty-redemption", timeout=60)
        _wait_healthy()


@pytest.mark.parametrize("stage", ["hold", "payment", "commit"])
def test_process_loss_never_reissues_payment(cashback, stage, disposable_stack):
    scenario(cashback, "pause" if stage == "payment" else "paid")
    fault = f"{config.CORE_PROXY}/fault/{cashback['customerId']}/{stage}"
    if stage != "payment":
        requests.put(fault, timeout=3).raise_for_status()
    key = str(uuid4())
    with ThreadPoolExecutor(1) as pool:
        sending = pool.submit(submit, cashback, key)
        if stage == "payment":
            poll(lambda: statement(cashback), bool, interval=0.1, timeout_s=5, what="bank booking")
        else:
            poll(lambda: requests.get(fault, timeout=3).status_code, lambda code: code == 200,
                 interval=0.1, timeout_s=5, what=f"Core {stage}")
        bank = statement(cashback)
        assert not bank if stage == "hold" else len(bank) == 1 and bank[0]["status"] == "PAID"
        crash_redemption()
        scenario(cashback, "paid")
        try:
            sending.result()
        except requests.RequestException:
            pass
    saga = submit(cashback, key).json()
    if stage == "hold":
        poll(lambda: submit(cashback, key).json(), lambda r: r["status"] == "FAILED",
             timeout_s=15, what="cancel before disbursement")
        assert balance(cashback) == (100, 100) and statement(cashback) == []
        assert requests.get(f"{config.MOBILE_BFF}/rewards/{cashback['rewardId']}",
                            timeout=5).json()["inventoryRemaining"] == 1
        return
    settled = wait_for_payment(saga["redemptionId"])
    assert settled == submit(cashback, key).json()
    assert balance(cashback) == (0, 0)
    assert statement(cashback) == bank


def test_restart_before_pending_outbox_is_sent(cashback, bus, disposable_stack):
    # Start inside the E2E relay's initial delay. Verify the actual row before killing the process.
    _compose("restart", "loyalty-redemption", timeout=60)
    _wait_healthy()
    scenario(cashback, "paid")
    key = str(uuid4())
    result = submit(cashback, key).json()
    sid = int(result["redemptionId"])
    assert result["status"] == "COMPLETED"
    query = f"SELECT status FROM outbox WHERE payload::jsonb->>'redemptionId' = '{sid}'"
    assert snapshot("redemption", query) == [{"status": "PENDING"}]
    crash_redemption()
    event = bus.await_message("loyalty.redemption.completed.v1", lambda e: e.get("redemptionId") == sid,
                              timeout_s=35)
    assert event["eventId"] == f"redemption-completed-{sid}"
    assert submit(cashback, key).json() == result
    assert len(statement(cashback)) == 1 and statement(cashback)[0]["requests"] == 1
    poll(lambda: snapshot("redemption", query), lambda rows: rows == [{"status": "SENT"}],
         timeout_s=5, what="acknowledged terminal event")


def test_unreadable_receipt_escalates_without_releasing(cashback):
    scenario(cashback, "malformed")
    response = submit(cashback, str(uuid4()))
    assert response.status_code == 202
    sid = response.json()["redemptionId"]
    cases = poll(lambda: requests.get(config.REDEMPTION + "/reconciliation/cashback", timeout=3).json(),
                 lambda rows: any(row["redemptionId"] == sid and row["manualReview"] for row in rows),
                 timeout_s=40, what="manual queue after bounded lookups")
    case = next(row for row in cases if row["redemptionId"] == sid)
    assert case["attempts"] == 10 and case["orderId"] == statement(cashback)[0]["orderId"]
    assert case["reservationId"] and case["createdAt"] and case["nextCheck"] is None
    assert balance(cashback) == (100, 0) and statement(cashback)[0]["requests"] == 1


@pytest.mark.parametrize("scenario_name", ["legacy-reward", "missing-identity", "incomplete-receipt"])
def test_v2_cif_payout_contract(http, cashback, scenario_name):
    customer = cashback["customerId"]
    mode = "ref-only" if scenario_name == "incomplete-receipt" else "paid"
    headers = {"X-Identity-Source": "CIF", "X-External-Customer-Id": str(customer)}
    http.put(f"{config.PAYMENT_HUB}/scenario/{customer}", json={
        "source": "CIF", "externalId": str(customer), "accountNumber": "000001", "mode": mode},
        timeout=3).raise_for_status()
    if scenario_name == "missing-identity":
        http.put(f"{config.CORE_PROXY}/fault/{customer}/identity", timeout=3).raise_for_status()

    def request(account):
        return http.post(config.MOBILE_BFF + "/v2/redemptions",
                         headers={**headers, "Idempotency-Key": str(uuid4())},
                         json={"programId": 1, "rewardId": cashback["rewardId"], "accountNumber": account},
                         timeout=10)

    response = request("another" if scenario_name == "legacy-reward" else "000001")
    if scenario_name == "incomplete-receipt":
        assert response.status_code == 202, response.text
        assert balance(cashback) == (100, 0)
        scenario(cashback, "paid")
        wait_for_payment(response.json()["redemptionId"])
        assert balance(cashback) == (0, 0)
        assert [row["requests"] for row in statement(cashback)] == [1]
        return
    assert response.json()["status"] == "FAILED", response.text
    assert balance(cashback) == (100, 100)
    if scenario_name == "missing-identity":
        assert statement(cashback) == []
    else:
        assert [row["status"] for row in statement(cashback)] == ["DECLINED"]
    assert request("000001").json()["status"] == "COMPLETED"
