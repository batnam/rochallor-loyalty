"""Run via run_profiles.py --controls. Credentials are synthetic and never copied into reports."""
import json
import os
import sys
from pathlib import Path

import pytest

import config
from database import psql
from simulator_cases import (BANK, BANK_ID, DATA, HEADERS, IDENTITY, MODE, MOBILE, complete_async, pending_ids,
                             reconciled)
from test_full_flow import poll, timestamp


def issue(http, kind, claims, ttl=300):
    response = http.post(f"http://{config.HOST}:{9304 + config.PORT_OFFSET}/fixture",
                         headers={"X-Service-Key": os.environ["LAB_IAM_FIXTURE"]},
                         json={"kind": kind, "claims": claims, "ttl": ttl}, timeout=4)
    response.raise_for_status()
    return response.json()["token"]


def employee(http, actor, roles, programs=(1,)):
    token = issue(http, "employee", {"actor": actor, "roles": roles, "programs": programs})
    return {"Authorization": "Bearer " + token}


def mobile(http, programs=(1,)):
    token = issue(http, "mobile", {**IDENTITY, "programs": programs})
    return {**HEADERS, "Authorization": "Bearer " + token}


def test_deny_untrusted_or_cross_program_access(http):
    assert http.get(MOBILE + "/balance", headers=HEADERS, timeout=4).status_code == 401
    wrong = mobile(http, [2])
    for path in ("/transactions", "/balance"):
        assert http.get(MOBILE + path, headers=wrong, timeout=4).status_code == 403
    assert http.get(MOBILE + "/balance", headers={**mobile(http), "X-External-Customer-Id": "other"},
                    timeout=4).status_code == 403
    assert http.get(config.MOBILE_BFF + "/redemptions/1", headers=wrong, timeout=4).status_code == 403
    operator = employee(http, "reader", ["loyalty-admin"], [2])
    for path in ("/programs/1/rewards", "/members/1/programs/1/ledger", "/fraud/alerts?programId=1",
                 "/fraud/alerts", "/programs/1/campaigns"):
        assert http.get(config.ADMIN_BFF + path, headers=operator, timeout=4).status_code == 403, path
    manager = employee(http, "manager", ["loyalty-campaign-manager"])
    campaign = http.post(config.ADMIN_BFF + "/programs/1/campaigns", headers=manager, json={
        "name": "Access test", "startsAt": timestamp(-1), "endsAt": timestamp(1)}, timeout=5)
    assert campaign.status_code == 201, campaign.text
    path = config.ADMIN_BFF + "/campaigns/" + str(campaign.json()["campaignId"])
    http.patch(path, headers=manager, json={"status": "LIVE"}, timeout=5).raise_for_status()
    result = http.post(path + "/drawings", headers=manager, json={
        "scheduledAt": timestamp(seconds=120), "entryWindowStart": timestamp(-1),
        "entryWindowEnd": timestamp(seconds=90), "selectionStrategy": "SEEDED_RNG",
        "prize": {"label": "Coffee"}}, timeout=5)
    assert result.status_code == 201, result.text
    winners = config.ADMIN_BFF + "/drawings/" + str(result.json()["drawingId"]) + "/winners"
    assert http.get(winners, headers=manager, timeout=4).status_code == 200
    assert http.get(winners, headers=operator, timeout=4).status_code == 403
    spoof = {"userId": "forged", "roles": "loyalty-admin"}
    url = config.ADMIN_BFF + "/programs/1/rules"
    assert http.get(url, params=spoof, timeout=4).status_code == 401
    assert http.get(url, params=spoof, headers=operator, timeout=4).status_code == 403


def test_activation_recovery_and_single_use_step_up(http, tmp_path):
    maker = employee(http, "maker", ["loyalty-campaign-manager", "loyalty-cs-checker"])
    checker = employee(http, "checker", ["loyalty-cs-checker"])
    user = mobile(http)
    http.post(MOBILE + "/opt-in", headers=user, json={"tcsVersion": 1}, timeout=5).raise_for_status()
    member = psql("core", "SELECT member_id FROM member WHERE program_id=1")
    http.post(config.CORE + "/ledger/earn", json={
        "sourceRef": "auth-setup:1", "memberId": int(member), "programId": 1, "qualifyingDelta": 500,
        "redeemableDelta": 500, "currency": DATA["currency"], "occurredAt": timestamp(), "earnSourceCode": "CARD_SPEND"
    }, timeout=6).raise_for_status()
    assert http.get(MOBILE + "/transactions", headers=user, timeout=4).status_code == 200
    account = DATA["accountNumber"]
    issue(http, "owner", {**IDENTITY, "account": account})
    issue(http, "owner", {**IDENTITY, "account": "wrong", "externalId": "unrelated-owner"})
    http.put(f"{config.PAYMENT_HUB}/scenario/{DATA['bankCustomer']}", json={
        **IDENTITY, "mode": "paid", "accountNumber": account}, timeout=4).raise_for_status()
    reward = http.post(config.ADMIN_BFF + "/programs/1/rewards", headers=maker, json={
        "name": "Authorized credit", "rewardTypeCode": "CASHBACK", "inventoryTotal": 2, "pointCost": 100,
        "fulfillmentParams": {"amountMinor": DATA["payoutMinor"], "currency": DATA["currency"]}}, timeout=8)
    assert reward.status_code == 201, reward.text
    rid = reward.json()["rewardId"]
    pending = http.patch(config.ADMIN_BFF + f"/rewards/{rid}", headers=maker, json={"status": "ACTIVE"}, timeout=8)
    assert pending.status_code == 202, pending.text
    req = pending.json()
    aid = req["requestId"]
    proof = {"actor": "checker", "maker": "maker", "decision": "APPROVED", "requestId": aid,
             "programId": 1, "type": req["type"], "payload": req["payload"], "version": reward.json()["rewardRevision"]}

    def decide(token, actor=checker, decision="APPROVED"):
        return http.post(config.ADMIN_BFF + f"/approval-requests/{aid}/confirm", headers=actor, timeout=10,
                         json={"decision": decision, "bepApprovalRef": token})

    valid = issue(http, "approval", proof)
    assert decide(valid, maker).status_code == 409
    assert decide(valid, employee(http, "checker", ["loyalty-readonly"])).status_code == 403
    assert decide(valid, employee(http, "checker", ["loyalty-cs-checker"], [2])).status_code == 403
    assert decide(issue(http, "approval", {**proof, "version": 99})).status_code == 403
    assert decide(issue(http, "approval", proof, ttl=-1)).status_code == 403
    fault = config.CORE_PROXY + f"/fault/{rid}/activated"
    http.put(fault, timeout=4).raise_for_status()
    lost = decide(valid)
    assert lost.status_code >= 500, lost.text
    assert http.get(fault, timeout=4).status_code == 200
    assert psql("core", f"SELECT status FROM approval_request WHERE approval_request_id={aid}") == "APPLYING"
    queue = config.ADMIN_BFF + "/approval-requests?status=APPLYING"
    for reader in (checker, employee(http, "reader", ["loyalty-readonly"])):
        pending = http.get(queue, headers=reader, timeout=4)
        assert [item["requestId"] for item in pending.json()] == [aid]
        assert pending.json()[0]["bepApprovalRef"] == f"approval-{aid}"
        assert valid not in pending.text
    stored = psql("core", f"SELECT bep_approval_ref FROM approval_request WHERE approval_request_id={aid}")
    assert stored.startswith("sha256:") and valid not in stored
    assert decide(stored).status_code == 409
    outsider = employee(http, "outsider", ["loyalty-cs-checker"], [2])
    assert http.get(queue, headers=outsider, timeout=4).json() == []
    assert int(psql("core", "SELECT count(*) FROM core_audit_log WHERE action='DECISION_BLOCKED'")) >= 3
    for _ in range(2):
        approved = decide(valid)
        assert approved.status_code == 200 and approved.json()["status"] == "APPLIED", approved.text
        assert valid not in approved.text
    assert decide(valid, decision="REJECTED").status_code == 409
    assert psql("redemption", f"SELECT activation_request_id FROM reward WHERE reward_id={rid}") == str(aid)
    assert http.get(MOBILE + "/rewards", headers=mobile(http, [2]), timeout=6).status_code == 403
    offers = http.get(MOBILE + "/rewards", headers=user, timeout=6).json()["items"]
    assert [(item["rewardId"], item["rewardRevision"], item["pointCost"]) for item in offers] == [(rid, 1, 100)]
    claims = {**IDENTITY, "account": account, "program": 1, "reward": rid, "points": 100,
              "currency": DATA["currency"], "amountMinor": DATA["payoutMinor"], "revision": 1}
    step = issue(http, "step", claims)

    def pay(proof=None, key="cash-1", target=account, program=1):
        headers = {**user, "Idempotency-Key": key}
        if proof:
            headers["X-Step-Up-Token"] = proof
        return http.post(config.MOBILE_BFF + "/v2/redemptions", headers=headers,
                         json={"accountNumber": target, "programId": program, "rewardId": rid}, timeout=10)

    for invalid in (None, issue(http, "step", claims, ttl=-1), issue(http, "step", {**claims, "amountMinor": 1})):
        assert pay(invalid).status_code == 403
    assert pay(step, target="wrong").status_code == 403
    wrong_owner = issue(http, "step", {**claims, "account": "wrong"})
    assert pay(wrong_owner, target="wrong").status_code == 403
    assert pay(step, program=2).status_code == 403
    assert psql("redemption", "SELECT count(*) FROM redemption_saga") == "0"
    assert http.get(config.PAYMENT_HUB + "/statement", timeout=4).json() == []
    accepted = pay(step)
    assert accepted.status_code in (200, 202), accepted.text
    sid = accepted.json()["redemptionId"]
    if MODE == "batch":
        key, = pending_ids()
        complete_async(key, tmp_path)
    status_url = MOBILE + f"/redemptions/{sid}"
    poll(lambda: http.get(status_url, headers=user, timeout=5).json().get("status"),
         lambda value: value == "COMPLETED", timeout_s=25, what="verified order visible to its owner")
    assert http.get(status_url, headers=mobile(http, [2]), timeout=4).status_code == 403
    assert pay(step).json()["redemptionId"] == sid
    assert pay(step, key="cash-2").status_code == 403
    assert psql("redemption", f"SELECT remaining FROM reward_inventory WHERE reward_id={rid}") == "1"
    assert http.get(MOBILE + "/balance", headers=user, timeout=5).json()["redeemableBalance"] == 400
    final = reconciled()
    from settlement_export import capture
    sys.path.insert(0, str(config.REPO_ROOT))
    from deployment.reconciliation.settlement import compare

    with pytest.raises(ValueError, match="bank and zone"):
        capture("wrong-bank", BANK["zone"])
    with pytest.raises(ValueError, match="bank and zone"):
        capture(BANK_ID, "UTC")
    settlement = compare(**capture(BANK_ID, BANK["zone"]))
    assert not settlement["issues"] and not settlement["waiting"], settlement
    row, = settlement["totals"]
    assert row["paid"] == row["committed"] == 1
    assert row["paidMinor"] == row["committedMinor"] == DATA["payoutMinor"]
    assert row["debitedPoints"] == row["expectedPoints"] == 100
    assert final["orders"] == final["sagas"] == 1
    Path(os.environ["E2E_SIMULATOR_REPORT"]).write_text(json.dumps(
        {"bank": BANK_ID, "iam": BANK["security"], "approvalRecovered": True,
         "settlement": settlement, "reconciliation": final}))


def submit_policy(http, actor, policy):
    headers = employee(http, actor, ["loyalty-campaign-manager"])
    base = config.ADMIN_BFF + "/programs/1"
    sources = http.get(base + "/earn-sources", headers=headers, timeout=5)
    sources.raise_for_status()
    source = next(s for s in sources.json() if s["earnSourceCode"] == policy["earnSource"])
    draft = http.post(base + "/rules", headers=headers, timeout=5,
                      json={"earnSourceId": source["earnSourceId"], "dslJson": policy})
    assert draft.status_code == 201, draft.text
    rule = draft.json()
    response = http.patch(config.ADMIN_BFF + f"/rules/{rule['ruleId']}", headers=headers,
                          json={"status": "ACTIVE"}, timeout=5)
    assert response.status_code == 202, response.text
    pending = response.json()
    token = issue(http, "approval", {"actor": "checker", "maker": actor, "decision": "APPROVED",
                  "requestId": pending["requestId"], "programId": 1, "type": pending["type"],
                  "payload": pending["payload"], "version": rule["version"]})
    return rule["ruleId"], pending["requestId"], token


def confirm_policy(http, proposal, programs=(1,), expected=200):
    _, aid, proof = proposal
    headers = employee(http, "checker", ["loyalty-cs-checker"], programs)
    response = http.post(config.ADMIN_BFF + f"/approval-requests/{aid}/confirm", headers=headers,
                         json={"decision": "APPROVED", "bepApprovalRef": proof}, timeout=10)
    assert response.status_code == expected, response.text
    if expected == 200:
        return response.json()["status"]


def test_two_makers_can_only_publish_one_successor(http):
    from concurrent.futures import ThreadPoolExecutor
    import requests

    policy = {"dslVersion": 2, "earnSource": "TOPUP", "groups": {"g": "STACK"}, "benefits": [
        {"key": "base", "group": "g", "priority": 0, "when": "true", "points": "1", "balance": "BOTH"}]}
    initial = submit_policy(http, "policy-maker", policy)
    assert confirm_policy(http, initial) == "APPLIED"
    drafts = [submit_policy(http, actor, dict(policy, previousRuleId=initial[0], limit=limit))
              for actor, limit in [("a-maker", 20), ("b-maker", 30)]]
    confirm_policy(http, drafts[0], programs=[2], expected=403)
    with ThreadPoolExecutor(max_workers=2) as pool:
        statuses = list(pool.map(lambda proposal: confirm_policy(requests, proposal), drafts))
    assert sorted(statuses) == ["APPLIED", "REVIEW"]
    winner = drafts[statuses.index("APPLIED")]
    assert confirm_policy(http, winner) == "APPLIED"
    assert psql("earning", f"""SELECT count(*) FROM earning_rule
              WHERE rule_id IN ({drafts[0][0]}, {drafts[1][0]}) AND status='ACTIVE'""") == "1"
    assert psql("earning", f"SELECT activation_request_id FROM earning_rule WHERE rule_id={winner[0]}") == str(winner[1])


def test_returning_member_keeps_welcome_limit_and_requires_reverification(http, bus):
    customer = {"bank-a": "99013", "bank-b": "93b13680-c233-409a-a57b-100000000003", "bank-c": "C-00049"}[BANK_ID]
    identity = {**IDENTITY, "externalId": customer}
    auth = issue(http, "mobile", {**identity, "programs": [1]})
    headers = {**HEADERS, "X-External-Customer-Id": customer, "Authorization": "Bearer " + auth}

    def enroll(expected=200):
        response = http.post(MOBILE + "/opt-in", headers=headers, json={"tcsVersion": 1}, timeout=6)
        assert response.status_code == expected, response.text

    def card(key, expected):
        bus.produce_json("loyalty.ingress.v2", customer, {"schemaVersion": 2, "channel": "card_spend",
            **identity, "event": {"eventId": key, "occurredAt": timestamp(), "amountMinor": DATA["purchaseMinor"],
                                  "currency": DATA["currency"]}})
        poll(lambda: psql("core", f"SELECT count(*) FROM payment_earn WHERE event_id='{key}'"),
             lambda n: n == "1", timeout_s=20, what="final receipt " + key)
        assert http.get(MOBILE + "/balance", headers=headers, timeout=5).json()["redeemableBalance"] == expected

    policy = {"dslVersion": 2, "earnSource": "CARD_SPEND", "window": "LIFE", "groups": {"g": "STACK"},
              "benefits": [{"key": "welcome", "group": "g", "priority": 0, "maxUses": 1,
                            "when": "true", "points": "50000", "balance": "BOTH"},
                           {"key": "base", "group": "g", "priority": 1,
                            "when": "true", "points": "10", "balance": "BOTH"}]}

    def publish(wait):
        proposal = submit_policy(http, "welcome-maker", dict(policy, waitingHours=wait))
        assert confirm_policy(http, proposal) == "APPLIED"
        policy["previousRuleId"] = proposal[0]

    enroll()
    member = int(psql("core", "SELECT max(member_id) FROM member WHERE program_id=1"))
    cid = int(psql("core", f"SELECT customer_id FROM member WHERE member_id={member}"))
    publish(0)
    card("first-welcome", 50010)
    assert http.post(MOBILE + "/opt-out", headers=mobile(http, [2]), timeout=5).status_code == 403
    assert http.post(MOBILE + "/opt-out", headers=headers, timeout=5).status_code == 204
    publish(1)
    enroll()
    assert psql("core", f"SELECT current_tier_code FROM member WHERE member_id={member}") == "SILVER"
    card("during-wait", 50010)
    publish(0)
    card("after-return", 50020)
    bus.produce_json("loyalty.ingress.v2", customer, {"schemaVersion": 2, "channel": "customer_lifecycle",
        **identity, "event": {"eventId": "close-returning", "occurredAt": timestamp(), "lifecycleType": "CUSTOMER_CLOSED"}})
    poll(lambda: psql("core", f"SELECT status FROM member WHERE member_id={member}"),
         lambda status: status == "CLOSED", timeout_s=20, what="closing the rejoined member")
    enroll(409)
    proof = {"customerId": cid, "verifiedAt": timestamp(), "receipt": "test-returning-customer"}
    result = http.post(config.CORE + "/members/reverification", json=proof,
                       headers={"X-Service-Key": os.environ["LAB_REVERIFICATION"]}, timeout=5)
    result.raise_for_status()
    assert psql("core", f"SELECT status FROM member WHERE member_id={member}") == "CLOSED"
    enroll()
    card("after-verification", 50030)
    assert psql("core", f"SELECT member_id FROM member WHERE customer_id={cid} AND program_id=1") == str(member)
    path = Path(os.environ["E2E_SIMULATOR_REPORT"])
    report = json.loads(path.read_text())
    report.update(returningBalance=50030, reconciliation=reconciled())
    path.write_text(json.dumps(report))


@pytest.mark.skipif(os.environ.get("E2E_POLICY_BROWSER") != "1", reason="requires Chrome and playwright-core")
def test_standalone_and_embedded_studio_share_drafts_but_not_permissions(http):
    import subprocess

    data = {"origin": config.ADMIN_BFF,
            "maker": issue(http, "employee", {"actor": "author", "roles": ["loyalty-campaign-manager"], "programs": [1]}),
            "reader": issue(http, "employee", {"actor": "reader", "roles": ["loyalty-readonly"], "programs": [1]})}
    subprocess.run(["node", "policy_studio_bep.cjs"], input=json.dumps(data), text=True, check=True, timeout=60)
