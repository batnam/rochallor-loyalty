"""End-to-end "customer journey" across the whole loyalty platform, black-box against the live
docker stack with real Postgres + Kafka and WireMock standing in for the external Payment Hub /
voucher partner.

Run in file order against a clean stack. The tests share a member, a card-spend rule and a balance.
All authoring and approvals use the Admin BFF. Mobile always sees the bank customer identifier.
"""
from __future__ import annotations

import hashlib
import hmac
import json
import subprocess
import time
from datetime import datetime, timedelta, timezone

import pytest
import requests

import config
from database import psql


def timestamp(days=0, seconds=0):
    return (datetime.now(timezone.utc) + timedelta(days=days, seconds=seconds)).isoformat()


RUN = str(int(time.time()))
CARD_SPEND_EVENT_ID = f"e2e:cardspend:{RUN}"


def poll(fn, predicate, timeout_s=60.0, interval=1.0, what="condition"):
    """Re-call `fn` until `predicate(result)` is truthy; return that result or fail."""
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        last = fn()
        if predicate(last):
            return last
        time.sleep(interval)
    raise AssertionError(f"{what} not satisfied within {timeout_s:.0f}s; last={last!r}")


@pytest.fixture(scope="module")
def journey():
    """Mutable bag of ids discovered as the ordered steps run."""
    return {}


# --- step 1: author + activate the earning rule ------------------------------

def test_01_author_and_activate_card_spend_rule(http, journey):
    # Discover the CARD_SPEND earn source id via the admin facade.
    r = http.get(
        f"{config.ADMIN_BFF}/programs/{config.PROGRAM_ID}/earn-sources",
        params={"userId": config.ADMIN_USER, "roles": config.ADMIN_ROLE},
    )
    assert r.status_code == 200, r.text
    sources = {s["earnSourceCode"]: s["earnSourceId"] for s in r.json()}
    assert "CARD_SPEND" in sources, sources
    earn_source_id = sources["CARD_SPEND"]

    # Author the rule (DRAFT) through admin-bff: 1 point per 1 currency unit of card spend.
    dsl = {
        "dslVersion": 1,
        "earnSource": "CARD_SPEND",
        "rows": [{"when": {"amount": "*"}, "earn": {"type": "RATE", "perAmount": 1, "points": 1}}],
    }
    r = http.post(
        f"{config.ADMIN_BFF}/programs/{config.PROGRAM_ID}/rules",
        params={"userId": config.ADMIN_USER, "roles": config.ADMIN_ROLE},
        data=json.dumps(
            {"earnSourceId": earn_source_id, "dslJson": dsl,
             "effectiveFrom": timestamp(days=-1), "effectiveTo": None, "campaignId": None}
        ),
    )
    assert r.status_code == 201, r.text
    rule = r.json()
    rule_id = rule["ruleId"]
    assert rule["status"] == "DRAFT"

    pending = admin(http, "PATCH", f"/rules/{rule_id}", {"status": "ACTIVE"}, expected=202)
    assert pending["type"] == "RULE_ACTIVATION"
    assert decide(http, pending, "APPROVED")["appliedRef"] == rule_id
    rules = admin(http, "GET", f"/programs/{config.PROGRAM_ID}/rules")
    assert next(rule for rule in rules if rule["ruleId"] == rule_id)["status"] == "ACTIVE"
    request_id = int(pending["requestId"])
    poll(lambda: psql("core", f"""
        SELECT state FROM rule_workflow WHERE request_id={request_id} AND mode='OBSERVE'
          AND owner='ROCHALLOR' AND definition_version=1 AND instance_id IS NOT NULL
    """), lambda state: state == "MATCHED", timeout_s=25, what="observed rule activation")
    journey["rule_id"] = rule_id


# --- step 2: opt the customer into the program -------------------------------

def test_02_opt_in_member(http, journey):
    r = http.post(
        f"{config.MOBILE_BFF}/me/programs/{config.PROGRAM_ID}/opt-in",
        data=json.dumps({"customerId": config.CUSTOMER_ID, "tcsVersion": config.TCS_VERSION}),
    )
    assert r.status_code == 200, r.text
    enrolled = r.json()
    assert enrolled["optInStatus"] in ("ACTIVE", "OPTED_IN", "ENROLLED"), enrolled
    assert (enrolled.get("redeemableBalance") or 0) == 0

    # This deliberately exercises distinct bank and loyalty identifiers.
    r = http.get(
        f"{config.CORE}/members/lookup",
        params={"programId": config.PROGRAM_ID, "customerId": config.CUSTOMER_ID},
    )
    assert r.status_code == 200, r.text
    member_id = r.json()["memberId"]
    assert member_id != config.CUSTOMER_ID
    journey["member_id"] = member_id
    programs = http.get(config.MOBILE_BFF + "/me/programs", params={"customerId": config.CUSTOMER_ID})
    assert programs.status_code == 200
    assert programs.json()["enrolledPrograms"][0]["programCode"] == enrolled["programCode"]
    acceptance = http.post(config.MOBILE_BFF + "/me/programs/1/tcs-acceptance",
                           json={"customerId": config.CUSTOMER_ID, "tcsVersion": config.TCS_VERSION})
    assert acceptance.status_code == 200 and acceptance.json()["tcsVersionAccepted"] == 1
    assert _balance(http) == 0


# --- step 3-5: ingress card spend -> translate -> earn -> balance + tier ------

def test_03_produce_card_spend_ingress_event(bus):
    event = {
        "eventId": CARD_SPEND_EVENT_ID,
        "customerId": config.CUSTOMER_ID,
        "occurredAt": timestamp(),
        "amount": config.CARD_SPEND_AMOUNT,
        "currency": "USD",
        "mcc": "5411",
        "merchantId": "M-E2E-001",
        "schemaVersion": 1,
    }
    bus.produce_json(
        config.TOPIC_INGRESS_CARD_SPEND,
        key=str(config.CUSTOMER_ID),
        value=event,
        headers={"source": "e2e-harness", "traceparent": "00-e2e0000000000000000000000000001-0000000000000001-01"},
    )


def test_04_bridge_translates_to_canonical_earn_event(bus):
    translated = bus.await_message(
        config.TOPIC_EARN_TRANSLATED,
        match=lambda m: m.get("eventId") == CARD_SPEND_EVENT_ID,
        timeout_s=60,
    )
    assert translated["source"] == "CARD_SPEND"
    assert translated["customerId"] == config.CUSTOMER_ID
    assert translated["payload"]["amount"] == config.CARD_SPEND_AMOUNT


def test_05_core_emits_points_earned_and_balance_and_tier(bus, http, journey):
    ledger_evt = bus.await_message(
        config.TOPIC_LEDGER,
        match=lambda m: m.get("eventType") == "PointsEarned"
        and str(m.get("sourceRef", "")).startswith(CARD_SPEND_EVENT_ID)
        and m.get("memberId") == journey["member_id"],
        timeout_s=60,
    )
    assert ledger_evt["redeemableDelta"] == config.EXPECTED_EARN_POINTS

    balance = poll(
        lambda: http.get(
            f"{config.MOBILE_BFF}/me/programs/{config.PROGRAM_ID}/balance",
            params={"customerId": config.CUSTOMER_ID},
        ).json(),
        predicate=lambda b: b.get("redeemableBalance") == config.EXPECTED_EARN_POINTS,
        what="mobile-bff redeemable balance reflects the earn",
    )
    assert balance["qualifyingBalance"] == config.EXPECTED_EARN_POINTS
    simulation = admin(http, "POST", f"/programs/1/rules/{journey['rule_id']}/dry-run",
                       {"eventReplayWindow": "P30D"})
    admin(http, "POST", f"/programs/1/rules/{journey['rule_id']}/dry-run",
          {"eventReplayWindow": "P-1D"}, expected=400)
    assert simulation["matchedEvents"] == 1
    assert simulation["totalRedeemable"] == config.EXPECTED_EARN_POINTS

    tier = http.get(
        f"{config.MOBILE_BFF}/me/programs/{config.PROGRAM_ID}/tier",
        params={"customerId": config.CUSTOMER_ID},
    ).json()
    assert tier["currentTier"]["name"] == "SILVER", tier
    assert tier["pointsToNextTier"] == 140_000 and tier["nextTier"]["name"] == "GOLD"
    assert balance["programCode"] == tier["programCode"] == "RDB_REWARDS"
    pending_expiry = http.get(config.MOBILE_BFF + "/me/programs/1/expiring-points",
                              params={"customerId": config.CUSTOMER_ID}).json()
    assert sum(cohort["amount"] for cohort in pending_expiry) == config.EXPECTED_EARN_POINTS


# --- step 6: CASHBACK redemption (sync, via WireMock Payment Hub) ------------

def _eligible_rewards(http):
    r = http.get(
        f"{config.MOBILE_BFF}/me/programs/{config.PROGRAM_ID}/rewards",
        params={"customerId": config.CUSTOMER_ID},
    )
    assert r.status_code == 200, r.text
    return {item["rewardTypeCode"]: item for item in r.json()["items"]}


def _balance(http):
    return http.get(
        f"{config.MOBILE_BFF}/me/programs/{config.PROGRAM_ID}/balance",
        params={"customerId": config.CUSTOMER_ID},
    ).json()["redeemableBalance"]


def test_eligible_rewards_paginate_without_duplicates(http):
    url = config.MOBILE_BFF + "/me/programs/1/rewards"
    params = {"customerId": config.CUSTOMER_ID}
    all_ids = [r["rewardId"] for r in http.get(url, params=params).json()["items"]]
    assert len(all_ids) > 1
    cursor = None
    for expected in all_ids:
        page = http.get(url, params={**params, "limit": 1, "cursor": cursor}).json()
        assert [r["rewardId"] for r in page["items"]] == [expected]
        cursor = page["nextCursor"]
    assert cursor is None
    assert http.get(url, params={**params, "limit": 0}).status_code == 400


def test_06_cashback_redemption_commits(http, journey):
    rewards = _eligible_rewards(http)
    assert "CASHBACK" in rewards, rewards
    reward = rewards["CASHBACK"]
    before = _balance(http)

    r = http.post(
        f"{config.MOBILE_BFF}/redemptions",
        headers={"Idempotency-Key": f"e2e-cashback-{RUN}"},
        data=json.dumps(
            {"customerId": config.CUSTOMER_ID, "accountNumber": config.CASA_ACCOUNT,
             "programId": config.PROGRAM_ID, "rewardId": reward["rewardId"]}
        ),
    )
    assert r.status_code == 200, f"expected sync 200 commit, got {r.status_code}: {r.text}"
    body = r.json()
    assert body["status"] == "COMPLETED", body
    assert body["externalRef"], body  # Payment Hub disbursement ref (from WireMock)

    after = poll(lambda: _balance(http),
                 predicate=lambda b: b == before - reward["pointCost"],
                 what="balance drops by the cashback point cost")
    assert after == before - reward["pointCost"]
    journey["after_cashback_balance"] = after


# --- step 7: THIRD_PARTY_VOUCHER redemption (async, webhook-resumed) ---------

def _sign_webhook(body_str: str, timestamp: int) -> str:
    mac = hmac.new(
        config.VOUCHER_WEBHOOK_HMAC_SECRET.encode("utf-8"),
        f"{timestamp}.{body_str}".encode("utf-8"),
        hashlib.sha256,
    )
    return mac.hexdigest()


def send_voucher_ready(voucher_code, *, handle=config.VOUCHER_EXTERNAL_REF, status="READY"):
    body = json.dumps(
        {"jobHandle": handle, "status": status,
         "voucherCode": voucher_code, "partnerRef": f"PRT-{RUN}"}
    )
    ts = int(time.time())
    resp = requests.post(
        f"{config.BRIDGE}/webhooks/voucher",
        headers={"Content-Type": "application/json",
                 "X-Signature": _sign_webhook(body, ts), "X-Timestamp": str(ts)},
        data=body,
        timeout=10,
    )
    assert resp.status_code == 202, f"bridge rejected webhook: {resp.status_code} {resp.text}"


def verify_voucher_workflow(saga, branch):
    def completed():
        ref = psql("redemption", f"SELECT instance_id FROM voucher_workflow WHERE saga_id={int(saga)}")
        if not ref:
            return []
        assert ref.isalnum()
        query = f"""
            SELECT s.step_id FROM workflow_instance i JOIN step_execution s ON i.id=s.instance_id
            WHERE i.id='{ref}' AND i.definition_id='loyalty-voucher' AND i.definition_version=1
              AND i.status='COMPLETED' AND s.status='COMPLETED'
              AND (i.variables - 'reference' - 'result')='{{}}'::jsonb
        """
        return sorted(subprocess.check_output(config.compose_cmd(
            "exec", "-T", "workflow-db", "psql", "-U", "workflow", "-d", "workflow", "-Atc", query),
            text=True, env=config.compose_env(), timeout=10).splitlines())

    expected = sorted(["outcome", "settle", "done"] + ([branch] if branch else []))
    poll(completed, lambda steps: steps == expected, timeout_s=25, what=f"Rochallor voucher steps {expected}")


def test_07_voucher_redemption_resumes_via_webhook_and_commits(http, journey):
    rewards = _eligible_rewards(http)
    assert "THIRD_PARTY_VOUCHER" in rewards, rewards
    reward = rewards["THIRD_PARTY_VOUCHER"]
    before = _balance(http)

    # Submit -> partner provisioning is async, so the saga parks at FULFILLING (HTTP 202).
    r = http.post(
        f"{config.MOBILE_BFF}/redemptions",
        headers={"Idempotency-Key": f"e2e-voucher-{RUN}"},
        data=json.dumps(
            {"customerId": config.CUSTOMER_ID, "accountNumber": config.CASA_ACCOUNT,
             "programId": config.PROGRAM_ID, "rewardId": reward["rewardId"]}
        ),
    )
    assert r.status_code == 202, f"expected async 202 FULFILLING, got {r.status_code}: {r.text}"
    submitted = r.json()
    assert submitted["status"] == "FULFILLING", submitted
    redemption_id = submitted["redemptionId"]

    # Held reservation must not have moved the (committed) balance yet.
    held = http.get(config.MOBILE_BFF + "/me/programs/1/balance",
                    params={"customerId": config.CUSTOMER_ID}).json()
    assert held["redeemableBalance"] == before
    assert held["effectiveRedeemableBalance"] == before - reward["pointCost"]

    # Act as the voucher partner: POST the HMAC-signed resume webhook to the bridge. jobHandle must
    # equal the correlation ref the WireMock /provision stub returned (the saga parked on it).
    voucher_code = f"VCH-E2E-{RUN}".ljust(256, "x")  # Maximum shared by Bridge, workflow, saga and Core.
    send_voucher_ready(voucher_code)

    # The bridge -> Kafka resume -> redemption ResumeConsumer -> saga commit is eventual.
    final = poll(
        lambda: http.get(f"{config.MOBILE_BFF}/redemptions/{redemption_id}").json(),
        predicate=lambda b: b.get("status") == "COMPLETED",
        timeout_s=60,
        what="voucher redemption commits after the resume webhook",
    )
    assert final["externalRef"] == voucher_code, final
    verify_voucher_workflow(redemption_id, "commit")

    after = poll(lambda: _balance(http),
                 predicate=lambda b: b == before - reward["pointCost"],
                 what="balance drops by the voucher point cost")
    assert after == before - reward["pointCost"]


def admin(http, method, path, body=None, *, checker=False, expected=200):
    actor = {"userId": "e2e-checker", "roles": "loyalty-cs-checker"} if checker else {
        "userId": config.ADMIN_USER, "roles": config.ADMIN_ROLE}
    r = http.request(method, config.ADMIN_BFF + path, params=actor, json=body, timeout=10)
    assert r.status_code == expected, r.text
    return r.json()


def decide(http, pending, decision):
    assert pending["status"] == "PENDING"
    key = pending["requestId"]
    return admin(http, "POST", f"/approval-requests/{key}/confirm",
                 {"decision": decision, "bepApprovalRef": f"BEP-{RUN}-{key}"}, checker=True)


def test_adjustment_decisions_are_final_and_rejection_never_posts(http, journey):
    before = _balance(http)
    change = {"type": "ADJUSTMENT", "payload": {"memberId": journey["member_id"],
              "programId": config.PROGRAM_ID, "qualifyingDelta": 0,
              "redeemableDelta": 123, "reason": "Customer service adjustment"}}
    maker = {"userId": "e2e-maker", "roles": "loyalty-cs-maker"}

    def request():
        r = http.post(config.ADMIN_BFF + "/approval-requests", params=maker, json=change)
        assert r.status_code == 201, r.text
        return r.json()

    pending = request()
    assert pending["requestedBy"] == maker["userId"]
    assert pending["requestId"] in [a["requestId"] for a in admin(
        http, "GET", "/approval-requests?type=ADJUSTMENT", checker=True)]
    path = f"/approval-requests/{pending['requestId']}/confirm"
    decision = {"decision": "APPROVED", "bepApprovalRef": f"self-{RUN}"}
    self_approval = http.post(config.ADMIN_BFF + path, json=decision,
                              params={"userId": maker["userId"], "roles": "loyalty-cs-checker"})
    assert self_approval.status_code == 409
    admin(http, "POST", path, decision, expected=403)
    admin(http, "POST", path, {"decision": "APPROVED"}, checker=True, expected=400)
    for bad in (None, "UNKNOWN"):
        admin(http, "POST", path, {"decision": bad, "bepApprovalRef": "invalid"}, checker=True, expected=400)
    assert decide(http, pending, "REJECTED")["status"] == "REJECTED"
    assert decide(http, pending, "REJECTED")["status"] == "REJECTED"
    admin(http, "POST", path, {"decision": "APPROVED", "bepApprovalRef": "late"}, checker=True, expected=409)
    assert _balance(http) == before
    accepted = request()
    result = decide(http, accepted, "APPROVED")
    assert result["status"] == "APPLIED" and result["appliedRef"]
    assert decide(http, accepted, "APPROVED")["appliedRef"] == result["appliedRef"]
    assert _balance(http) == before + 123


def test_member_history_matches_admin_and_paginates(http, journey):
    mid = journey["member_id"]
    found = admin(http, "GET", f"/members?customerId={config.CUSTOMER_ID}", checker=True)
    assert [m["memberId"] for m in found] == [mid]
    detail = admin(http, "GET", f"/members/{mid}", checker=True)
    assert detail["programs"][0]["redeemableBalance"] == _balance(http)
    ledger = admin(http, "GET", f"/members/{mid}/programs/1/ledger", checker=True)["items"]
    adjustment = next(e for e in ledger if e["entryType"] == "Adjusted")
    assert (adjustment["makerUserId"], adjustment["checkerUserId"]) == ("e2e-maker", "e2e-checker")
    cursor = None
    ids = []
    for _ in range(len(ledger)):
        resp = http.get(config.MOBILE_BFF + "/me/programs/1/transactions",
                        params={"customerId": config.CUSTOMER_ID, "limit": 1, "cursor": cursor})
        assert resp.status_code == 200
        page = resp.json()
        assert len(page["items"]) == 1
        item = page["items"][0]
        assert "makerUserId" not in item and "sourceRef" not in item
        ids.append(item["entryId"])
        cursor = page["nextCursor"]
        if cursor is None:
            break
    assert ids == [e["entryId"] for e in ledger]
    assert cursor is None


def active_reward(http, kind, params, *, inventory=None, cost=100, eligibility=None):
    reward = admin(http, "POST", "/programs/1/rewards",
                   {"name": f"E2E {kind}", "rewardTypeCode": kind, "pointCost": cost,
                    "fulfillmentParams": params, "inventoryTotal": inventory, "eligibility": eligibility}, expected=201)
    rid = reward["rewardId"]
    pending = admin(http, "PATCH", f"/rewards/{rid}", {"status": "ACTIVE"}, expected=202)
    assert pending["type"] == "REWARD_CHANGE"
    assert decide(http, pending, "APPROVED")["appliedRef"] == rid
    return rid


def redeem(http, rid, key, expected=200):
    r = http.post(config.MOBILE_BFF + "/redemptions", headers={"Idempotency-Key": f"{RUN}-{key}"},
                  json={"customerId": config.CUSTOMER_ID, "programId": 1, "rewardId": rid})
    assert r.status_code == expected, r.text
    return r.json()


def test_engine_compensates_declined_voucher_once(http):
    rid = active_reward(http, "THIRD_PARTY_VOUCHER", {"sku": "E2E-DECLINED"}, inventory=1)
    before = _balance(http)
    sid = redeem(http, rid, "declined", expected=202)["redemptionId"]
    for _ in range(2):
        send_voucher_ready(None, handle="VPREF-DECLINED", status="FAILED")
    verify_voucher_workflow(sid, "release")
    assert http.get(f"{config.MOBILE_BFF}/redemptions/{sid}").json()["status"] == "FAILED"
    assert http.get(f"{config.MOBILE_BFF}/rewards/{rid}").json()["inventoryRemaining"] == 1
    assert _balance(http) == before


def test_voucher_timeout_returns_inventory_and_releases_points(http, bus):
    rid = active_reward(http, "THIRD_PARTY_VOUCHER", {"sku": "COFFEE-REGULAR"}, inventory=1)
    before = _balance(http)
    pending = redeem(http, rid, "timeout", expected=202)
    sid = pending["redemptionId"]
    assert pending["status"] == "FULFILLING"
    assert http.get(f"{config.MOBILE_BFF}/rewards/{rid}").json()["inventoryRemaining"] == 0
    failure = bus.await_message("loyalty.redemption.failed.v1", lambda e: e.get("redemptionId") == sid,
                                timeout_s=35)
    assert failure["reason"] == "RESERVATION_TTL_EXPIRED"
    verify_voucher_workflow(sid, None)
    assert http.get(f"{config.MOBILE_BFF}/redemptions/{sid}").json()["status"] == "FAILED"
    assert http.get(f"{config.MOBILE_BFF}/rewards/{rid}").json()["inventoryRemaining"] == 1
    send_voucher_ready(f"LATE-{RUN}")
    send_voucher_ready(f"LATE-{RUN}")
    cases = poll(lambda: http.get(config.REDEMPTION + "/reconciliation/vouchers", timeout=5).json(),
                 lambda rows: isinstance(rows, list) and any(r["redemptionId"] == sid for r in rows),
                 timeout_s=12, what="late voucher review")
    late = [row for row in cases if row["redemptionId"] == sid]
    assert len(late) == 1 and late[0]["lateDeliveryAt"]
    assert http.get(f"{config.MOBILE_BFF}/redemptions/{sid}").json()["status"] == "FAILED"
    assert http.get(f"{config.MOBILE_BFF}/rewards/{rid}").json()["inventoryRemaining"] == 1
    assert _balance(http) == before


def test_sweepstakes_entry_and_scheduled_winner(http, journey):
    campaign = admin(http, "POST", "/programs/1/campaigns",
                     {"name": f"Draw {RUN}", "startsAt": timestamp(-1), "endsAt": timestamp(1)},
                     expected=201)
    cid = campaign["campaignId"]
    admin(http, "PATCH", f"/campaigns/{cid}", {"status": "LIVE"})
    live = http.get(config.MOBILE_BFF + "/me/programs/1/campaigns").json()
    assert cid in [c["campaignId"] for c in live]
    scheduled = timestamp(seconds=16)
    drawing = admin(http, "POST", f"/campaigns/{cid}/drawings", {
        "scheduledAt": scheduled, "entryWindowStart": timestamp(-1), "entryWindowEnd": timestamp(seconds=14),
        "selectionStrategy": "SEEDED_RNG", "prize": {"label": "Coffee"}}, expected=201)
    did = drawing["drawingId"]
    assert drawing["scheduledAt"]
    rid = active_reward(http, "SWEEPSTAKES", {"drawingId": did})
    before = _balance(http)
    result = redeem(http, rid, "sweepstakes")
    assert result["status"] == "COMPLETED"
    assert _balance(http) == before - 100
    winners = poll(lambda: admin(http, "GET", f"/drawings/{did}/winners"), bool,
                   timeout_s=45, what="scheduled drawing")
    assert len(winners) == 1 and winners[0]["winnerId"]
    assert winners[0]["memberId"] == journey["member_id"] and winners[0]["winnerIndex"] == 0
    entries = http.get(config.MOBILE_BFF + "/me/programs/1/drawing-entries",
                       params={"customerId": config.CUSTOMER_ID}).json()
    entry = next(item for item in entries if item["drawingId"] == did)
    assert entry["campaignId"] == cid and entry["isWinner"] and entry["drawnAt"]


def send_earn(bus, topic, key, rule_id, amount, **fields):
    event = {"eventId": key, "customerId": config.CUSTOMER_ID, "occurredAt": timestamp(),
             "amount": amount, "currency": "USD", "schemaVersion": 1, **fields}
    bus.produce_json(topic, str(config.CUSTOMER_ID), event, headers={"source": "e2e-harness"})
    earned = bus.await_message(config.TOPIC_LEDGER,
                               lambda e: e.get("sourceRef") == f"{key}:{rule_id}"
                               and e.get("eventType") == "PointsEarned", timeout_s=25)
    return earned["redeemableDelta"]


def test_reversal_only_claws_back_exact_original_event(http, bus, journey):
    before = _balance(http)
    original = f"qa_{RUN}:12"
    for key, amount in ((original, 100), (original + ":part", 250)):
        assert send_earn(bus, config.TOPIC_INGRESS_CARD_SPEND, key, journey["rule_id"], amount) == amount
    reversal = f"reversal-{RUN}"
    bus.produce_json("loyalty.ingress.reversal.v1", str(config.CUSTOMER_ID),
                     {"eventId": reversal, "reversalEventId": reversal, "originalEventId": original,
                      "customerId": config.CUSTOMER_ID, "occurredAt": timestamp(), "schemaVersion": 1},
                     headers={"source": "e2e-harness"})
    event = bus.await_message("loyalty.ledger.points_clawed_back.v1",
                              lambda e: e.get("reversalEventId") == reversal, timeout_s=25)
    assert event["memberId"] == journey["member_id"] and event["originalEventId"] == original
    assert event["reversedRedeemable"] == event["reversedQualifying"] == -100
    assert len(event["entryIds"]) == 1
    assert _balance(http) == before + 250


def test_velocity_alert_is_visible_only_to_fraud_ops(http, journey):
    admin(http, "GET", "/fraud/alerts", expected=403)

    def alerts(program_id):
        r = http.get(config.ADMIN_BFF + "/fraud/alerts",
                     params={"userId": "fraud", "roles": "loyalty-fraud-ops",
                             "programId": program_id, "limit": 1})
        assert r.status_code == 200, r.text
        return r.json()["items"]

    alert, = poll(lambda: alerts(1), bool, timeout_s=20, what="velocity alert")
    assert alert["memberId"] == journey["member_id"]
    assert alert["anomalyType"] == "EARN_VELOCITY_SPIKE"
    assert alert["observedRate"] == 3 and alert["threshold"] == 2
    assert alerts(2) == []


def test_partial_award_preserves_unused_rule_cap(http, bus):
    source = "TERM_DEPOSIT_OPENED"
    sources = admin(http, "GET", "/programs/1/earn-sources")
    sid = next(s["earnSourceId"] for s in sources if s["earnSourceCode"] == source)
    dsl = {"dslVersion": 1, "earnSource": source, "caps": {"perMemberPerRule": 100},
           "rows": [{"when": {"amount": "*"}, "earn": {"type": "RATE", "perAmount": 1, "points": 1}}]}
    rule = admin(http, "POST", "/programs/1/rules", {
        "earnSourceId": sid, "dslJson": dsl, "effectiveFrom": timestamp(-2)}, expected=201)
    rid = rule["ruleId"]
    pending = admin(http, "PATCH", f"/rules/{rid}", {"status": "ACTIVE"}, expected=202)
    assert decide(http, pending, "APPROVED")["appliedRef"] == rid
    before = _balance(http)
    for day, amount in ((-1, 100), (0, 30)):
        assert send_earn(bus, "loyalty.ingress.term_deposit.v1", f"{RUN}:deposit:{day}", rid,
                         amount, termMonths=6, occurredAt=timestamp(day)) == 30
    assert _balance(http) == before + 60


@pytest.mark.parametrize("kind", ["MATERIAL_GOODS", "CHARITY_DONATION"])
def test_unconfigured_provider_cannot_debit_points(http, kind):
    rid = active_reward(http, kind, {}, inventory=1)
    before = _balance(http)
    assert redeem(http, rid, kind)["status"] == "FAILED"
    assert _balance(http) == before
    assert http.get(f"{config.MOBILE_BFF}/rewards/{rid}").json()["inventoryRemaining"] == 1


def test_tier_gate_uses_current_tier_for_catalogue_and_redemption(http):
    silver = active_reward(http, "TIER_BOOST", {"qualifyingDelta": 10}, eligibility={"minTierOrdinal": 2})
    gold = active_reward(http, "TIER_BOOST", {"qualifyingDelta": 10}, eligibility={"minTierOrdinal": 3})
    rewards = http.get(config.MOBILE_BFF + "/me/programs/1/rewards",
                       params={"customerId": config.CUSTOMER_ID}).json()["items"]
    ids = {r["rewardId"] for r in rewards}
    assert silver in ids and gold not in ids
    assert redeem(http, gold, "gold-only", expected=409)["code"] == "WRONG_TIER"
    assert redeem(http, silver, "silver-only")["status"] == "COMPLETED"


def test_program_code_matches_across_services(http):
    code = http.get(config.MOBILE_BFF + "/me/programs/1/balance",
                    params={"customerId": config.CUSTOMER_ID}).json()["programCode"]
    assert code
    for resource in ("rules", "rewards", "campaigns"):
        items = admin(http, "GET", f"/programs/1/{resource}")
        assert items and all(i["programCode"] == code for i in items), resource
    assert all(r["programCode"] == code for r in _eligible_rewards(http).values())


def test_tier_boost_commits_once(http):
    rid = active_reward(http, "TIER_BOOST", {"qualifyingDelta": 2000})

    def balance():
        return http.get(config.MOBILE_BFF + "/me/programs/1/balance",
                        params={"customerId": config.CUSTOMER_ID}).json()

    before = balance()
    result = redeem(http, rid, "tier-boost")
    assert result["status"] == "COMPLETED"
    assert result["programCode"] == before["programCode"]
    assert redeem(http, rid, "tier-boost")["redemptionId"] == result["redemptionId"]
    redeem(http, rid + 1, "tier-boost", expected=409)
    after = balance()
    assert after["redeemableBalance"] == before["redeemableBalance"] - 100
    assert after["qualifyingBalance"] == before["qualifyingBalance"] + 2000


@pytest.mark.parametrize("target", ["rules", "rewards"])
def test_approval_cannot_reactivate_archived_draft(http, target):
    if target == "rules":
        sources = admin(http, "GET", "/programs/1/earn-sources")
        sid = next(s["earnSourceId"] for s in sources if s["earnSourceCode"] == "CARD_SPEND")
        body = {"earnSourceId": sid, "effectiveFrom": timestamp(-1),
                "dslJson": {"dslVersion": 1, "earnSource": "CARD_SPEND",
                            "rows": [{"when": {"amount": "*"}, "earn": {"type": "FIXED", "points": 5}}]}}
        field = "ruleId"
    else:
        body = {"name": "Archived reward", "rewardTypeCode": "TIER_BOOST",
                "pointCost": 100, "fulfillmentParams": {"qualifyingDelta": 5}}
        field = "rewardId"
    target_id = admin(http, "POST", f"/programs/1/{target}", body, expected=201)[field]
    path = f"/{target}/{target_id}"
    request = admin(http, "PATCH", path, {"status": "ACTIVE"}, expected=202)
    assert admin(http, "PATCH", path, {"status": "ARCHIVED"})["status"] == "ARCHIVED"
    admin(http, "POST", f"/approval-requests/{request['requestId']}/confirm",
          {"decision": "APPROVED", "bepApprovalRef": f"stale-{RUN}"}, checker=True, expected=409)
    assert decide(http, request, "REJECTED")["status"] == "REJECTED"


def test_opt_out_and_reactivate_same_membership(http, journey):
    customer = {"customerId": config.CUSTOMER_ID}
    base = config.MOBILE_BFF + "/me/programs"
    before = _balance(http)
    assert http.post(base + "/1/opt-out", params=customer).status_code == 204
    assert http.get(base, params=customer).json()["enrolledPrograms"][0]["optInStatus"] == "OPTED_OUT"
    rid = active_reward(http, "TIER_BOOST", {"qualifyingDelta": 10})
    error = redeem(http, rid, "opted-out", expected=409)
    assert error["code"] == "MEMBER_INACTIVE"
    assert not _eligible_rewards(http)
    reactivated = http.post(base + "/1/opt-in", json={**customer, "tcsVersion": config.TCS_VERSION})
    assert reactivated.json()["optInStatus"] == "ACTIVE"
    assert _balance(http) == before
    assert admin(http, "GET", f"/members?customerId={config.CUSTOMER_ID}",
                 checker=True)[0]["memberId"] == journey["member_id"]


def test_documented_welcome_bonus_pays_once_on_two_distinct_purchases(http, bus, journey):
    example = config.REPO_ROOT / "docs/dsl/examples/welcome-bonus-onetime.json"
    dsl = json.loads(example.read_text())
    sources = admin(http, "GET", "/programs/1/earn-sources")
    source = next(s for s in sources if s["earnSourceCode"] == dsl["earnSource"])
    draft = admin(http, "POST", "/programs/1/rules", {
        "earnSourceId": source["earnSourceId"], "dslJson": dsl, "effectiveFrom": timestamp(-1)}, expected=201)
    path = f"/rules/{draft['ruleId']}"
    pending = admin(http, "PATCH", path, {"status": "ACTIVE"}, expected=202)
    assert decide(http, pending, "APPROVED")["appliedRef"] == draft["ruleId"]
    try:
        def balances():
            return http.get(config.MOBILE_BFF + "/me/programs/1/balance",
                            params={"customerId": config.CUSTOMER_ID}, timeout=5).json()

        before = balances()
        for n in (1, 2):
            # The existing base rule posts 10 points on each purchase in the same Core batch.
            assert send_earn(bus, config.TOPIC_INGRESS_CARD_SPEND, f"welcome:{RUN}:{n}",
                             journey["rule_id"], 10) == 10
            current = balances()
            assert current["redeemableBalance"] == before["redeemableBalance"] + 10 * n + 1000
            assert current["qualifyingBalance"] == before["qualifyingBalance"] + 10 * n
    finally:
        admin(http, "PATCH", path, {"status": "ARCHIVED"})
