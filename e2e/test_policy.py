"""Governed policy release through Admin, Kafka delivery, Core posting and v1 cutback."""
from uuid import uuid4

import config
from database import psql
from test_full_flow import admin, decide, poll, timestamp
from test_refunds import points, send, refund


def publish(http, policy):
    source = next(s for s in admin(http, "GET", "/programs/1/earn-sources")
                  if s["earnSourceCode"] == policy["earnSource"])
    draft = admin(http, "POST", "/programs/1/rules",
                  {"earnSourceId": source["earnSourceId"], "dslJson": policy}, expected=201)
    pending = admin(http, "PATCH", f"/rules/{draft['ruleId']}", {"status": "ACTIVE"}, expected=202)
    receipt = decide(http, pending, "APPROVED")
    assert receipt["appliedRef"] == draft["ruleId"], receipt
    assert decide(http, pending, "APPROVED")["appliedRef"] == draft["ruleId"]
    return draft["ruleId"]


def test_policy_preview_split_release_replay_and_cutback(http, bus):
    customer = uuid4().int % 10**14
    http.post(config.MOBILE_BFF + "/me/programs/1/opt-in",
              json={"customerId": customer, "tcsVersion": 1}, timeout=10).raise_for_status()
    policy = {"dslVersion": 2, "earnSource": "TOPUP", "limit": 100, "restoreCap": True, "split": "PROPORTIONAL",
              "groups": {"g": "STACK"}, "benefits": [
                  {"key": k, "group": "g", "priority": i, "balance": "BOTH", "proportional": True,
                   "when": "amount > 0", "points": "amount"} for i, k in enumerate("abc")]}
    preview = {"policy": policy, "samples": [{"facts": {"amount": 100}}] * 2}
    unbounded = dict(preview, policy=dict(policy, earnSource="CARD_SPEND"))
    report = admin(http, "POST", "/programs/1/policies/simulate", unbounded)
    assert report["samples"][0]["grants"] == {"a": 34, "b": 33, "c": 33}
    assert report["totalRedeemable"] == 100
    report = admin(http, "POST", "/programs/1/policies/simulate", preview)
    assert report["samples"][0]["grants"] == {"a": 5, "b": 5, "c": 5}
    assert report["totalRedeemable"] == 15
    assert points(http, {"customerId": customer}) == (0, 0)
    current = publish(http, policy)
    event = {"customerId": customer, "eventId": str(uuid4()), "occurredAt": timestamp(),
             "schemaVersion": 1, "amount": 100, "currency": "VND", "paymentType": "TOPUP"}
    try:
        send(bus, "payment", event)
        poll(lambda: points(http, event), lambda b: b == (15, 15), timeout_s=20, what="shared cap")
        trace = admin(http, "GET", f"/programs/1/policies/decisions?eventId={event['eventId']}")
        assert trace["state"] == "APPLIED" and trace["redeemable"] == 15 and "facts" not in trace
        cohort = int(psql("core", f"""select c.cohort_id from point_cohort c join point_ledger l using(entry_id)
                                     where l.source_ref like '{event["eventId"]}:%' order by c.cohort_id limit 1"""))
        plan = admin(http, "POST", "/programs/1/expiry-conversions",
                     {"cohortId": cohort, "months": 1, "graceDays": 7}, expected=201)
        assert plan["remaining"] == 5 and not plan["approved"]
        pending = next(p for p in admin(http, "GET", "/approval-requests?type=EXPIRY_CHANGE", checker=True)
                       if p["requestId"] == plan["requestId"])
        assert decide(http, pending, "REJECTED")["status"] == "REJECTED"
        assert not admin(http, "GET", f"/programs/1/expiry-conversions/{plan['requestId']}")["applied"]
        assert points(http, event) == (15, 15)
        send(bus, "payment", event)
        send(bus, "payment", dict(event, eventId=str(uuid4()), occurredAt=timestamp()))
        assert admin(http, "POST", "/programs/1/policies/simulate", preview) == report
    finally:
        publish(http, dict(policy, previousRuleId=current, shadow=True, restoreCap=False))
    send(bus, "payment", event)
    reversal = refund(event, 100)
    send(bus, "reversal", reversal)
    bus.await_message("loyalty.ledger.points_clawed_back.v1",
                      lambda e: e.get("reversalEventId") == reversal["eventId"], timeout_s=20)
    send(bus, "reversal", reversal)
    query = f"select sum(returned) from returnable_grant where event_id='{event['eventId']}';"
    poll(lambda: psql("earning", query), lambda total: total == "15", timeout_s=20, what="original cap restored")
    assert points(http, event) == (0, 0)


def test_shared_fact_upgrade_requires_separate_approval_and_keeps_other_drafts(http):
    name = "rate_" + uuid4().hex[:10]
    fact = {"name": name, "version": 1, "type": "NUMBER", "expression": "amount / 10"}
    policy = {"dslVersion": 2, "earnSource": "CARD_SPEND", "facts": [fact], "groups": {"g": "STACK"},
              "benefits": [{"key": "base", "group": "g", "priority": 1, "balance": "BOTH",
                            "when": "true", "points": name}]}
    source = next(s for s in admin(http, "GET", "/programs/1/earn-sources")
                  if s["earnSourceCode"] == "CARD_SPEND")
    drafts = [admin(http, "POST", "/programs/1/rules", {"earnSourceId": source["earnSourceId"],
              "dslJson": policy}, expected=201)["ruleId"] for _ in range(2)]
    path = "/programs/1/policies"
    deps = f"{path}/dependencies?fact={name}&version=1"
    assert {r["ruleId"] for r in admin(http, "GET", deps)} == set(drafts)
    change = {"previousVersion": 1, "replacement": dict(fact, version=2, expression="amount / 5"),
              "rules": [{"ruleId": drafts[0], "version": 1}]}
    plan = admin(http, "POST", path + "/upgrades", change, expected=201)
    assert plan["status"] == "DRAFT" and len(plan["items"]) == 1
    url = f"{path}/upgrades/{plan['upgradeId']}"
    pending = admin(http, "POST", url + "/submit", {}, expected=202)
    assert len(admin(http, "GET", deps)) == 2
    assert decide(http, pending, "APPROVED")["appliedRef"] == plan["upgradeId"]
    assert decide(http, pending, "APPROVED")["appliedRef"] == plan["upgradeId"]
    assert [r["ruleId"] for r in admin(http, "GET", deps)] == [drafts[1]]
    assert admin(http, "GET", url)["status"] == "ACTIVE"
    updated = admin(http, "GET", deps[:-1] + "2")
    assert [(r["ruleId"], r["version"], r["status"]) for r in updated] == [(drafts[0], 2, "DRAFT")]
