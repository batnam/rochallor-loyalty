"""Synthetic, disposable extension lab. Exercise Policy Studio via the real employee gateway."""
import json
import os
from pathlib import Path
import time
from uuid import uuid4

import pytest
from playwright.sync_api import expect, sync_playwright

import config
from control_cases import employee, issue, mobile
from simulator_cases import BANK, BANK_ID, DATA, IDENTITY, MOBILE, reconciled
from test_full_flow import poll, timestamp

ADMIN = config.ADMIN_BFF
MANAGER = "loyalty-campaign-manager"
CHECKER = "loyalty-cs-checker"
READER = "loyalty-readonly"


@pytest.fixture(scope="module")
def browser():
    with sync_playwright() as pw:
        chrome = pw.chromium.launch(channel="chrome")
        yield chrome
        chrome.close()


def embed(browser, headers):
    page = browser.new_page()
    page.set_default_timeout(8000)
    page.route(ADMIN + "/lab/bep", lambda route: route.fulfill(
        content_type="text/html", body='<iframe src="/policy-studio/index.html"></iframe>'))
    page.goto(ADMIN + "/lab/bep")
    frame = page.frame_locator("iframe")
    frame.locator("#token").fill(headers["Authorization"].removeprefix("Bearer "))
    return page, frame


def rule(http, rid):
    response = http.get(config.EARNING + f"/rules/{rid}", timeout=5)
    response.raise_for_status()
    return response.json()


def proof(http, req, version, decision="APPROVED", ttl=300):
    return issue(http, "approval", {"actor": "checker", "maker": req["requestedBy"], "decision": decision,
                 "requestId": req["requestId"], "type": req["type"], "payload": req["payload"],
                 "programId": req["payload"]["programId"], "version": version}, ttl)


@pytest.fixture(params=["OFF", "OBSERVE"])
def mode(request, http):
    route(http, request.param)
    yield request.param
    route(http, "OFF")


def record(section, data):
    if path := os.environ.get("EXTENSION_EVIDENCE"):
        with Path(path).open("a") as report:
            report.write(json.dumps({"section": section, "bank": BANK_ID, **data}) + "\n")


def test_bep_approval(browser, http, bus, mode):
    maker = employee(http, "maker", [MANAGER, CHECKER])
    checker = employee(http, "checker", [CHECKER])
    page, author = embed(browser, maker)
    other, review = embed(browser, checker)
    author.locator("#load").click()
    expect(author.locator("#status")).to_contain_text("Đã tải")
    author.get_by_label("points 1").fill("17")
    author.locator("#simulate").click()
    expect(author.locator("#summary")).to_contain_text("34 điểm đổi thưởng")
    prior = http.get(ADMIN + "/programs/1/rules", headers=maker, timeout=5).json()
    previous = [r["ruleId"] for r in prior if r["status"] == "ACTIVE" and r["dslJson"]["earnSource"] == "CARD_SPEND"]
    if previous:
        author.locator("#code").click()
        raw = author.locator("#json")
        raw.fill(json.dumps(dict(json.loads(raw.input_value()), previousRuleId=max(previous))))
    with page.expect_response(lambda r: r.url.endswith("/programs/1/rules") and r.request.method == "POST") as save:
        author.locator("#save").click()
    draft = save.value.json()
    rid = draft["ruleId"]
    started = time.monotonic()
    with page.expect_response(ADMIN + f"/rules/{rid}") as submit:
        author.locator("#submit").click()
    latency = round(1000 * (time.monotonic() - started))
    assert submit.value.status == 202
    req = submit.value.json()
    aid = req["requestId"]
    assert req["type"] == "RULE_ACTIVATION" and req["status"] == "PENDING"
    expect(author.locator("#status")).to_contain_text(f"#{aid} ")
    assert rule(http, rid)["status"] == "DRAFT"
    review.locator("#requests").click()
    review.locator("#request").select_option(str(aid))
    expect(review.locator("#detail")).to_contain_text('"maker": "maker"')
    detail = json.loads(review.locator("#detail").inner_text())
    assert detail["requestId"] == aid and detail["detail"]["programId"] == 1
    assert detail["detail"]["version"] == draft["version"] and detail["detail"]["dslJson"] == draft["dslJson"]
    review.locator("#approval").fill(proof(http, req, draft["version"]))
    review.locator("#approve").click()
    expect(review.locator("#status")).to_contain_text(f"#{aid} · APPLIED")
    expect(review.locator(f'#request option[value="{aid}"]')).to_have_count(0)
    assert rule(http, rid)["activationRequestId"] == aid
    auth = mobile(http)
    http.post(MOBILE + "/opt-in", headers=auth, json={"tcsVersion": 1}, timeout=5).raise_for_status()

    def balance():
        return http.get(MOBILE + "/balance", headers=auth, timeout=5).json()["redeemableBalance"]

    before = balance()
    event = "bep-" + uuid4().hex
    bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], {"schemaVersion": 2, "channel": "card_spend",
        **IDENTITY, "event": {"eventId": event, "occurredAt": timestamp(),
                             "amountMinor": DATA["purchaseMinor"], "currency": DATA["currency"]}})
    poll(balance, lambda n: n == before + 17, timeout_s=20, what="rule approved in BEP")
    if mode == "OBSERVE":
        trace = workflow(http, req, "MATCHED")
        assert trace["decision"] == "APPLIED" and trace["ruleId"] == rid and trace["instanceId"]
    record("WF-BEP-01", {"mode": mode, "proposalMs": latency, "request": aid, "rule": rid,
                         "decision": "APPLIED", "points": balance() - before,
                         "receipt": rule(http, rid)["activationRequestId"]})
    page.close()
    other.close()


def create_rule(http, source="BILL_PAYMENT", **changes):
    actor = employee(http, "maker", [MANAGER])
    base = ADMIN + "/programs/1"
    sources = http.get(base + "/earn-sources", headers=actor, timeout=5).json()
    sid = next(s["earnSourceId"] for s in sources if s["earnSourceCode"] == source)
    policy = dict({"dslVersion": 2, "earnSource": source, "groups": {"g": "STACK"}, "benefits": [
        {"key": "base", "group": "g", "priority": 0, "when": "true", "points": "5", "balance": "BOTH"}]}, **changes)
    response = http.post(base + "/rules", headers=actor, json={"earnSourceId": sid, "dslJson": policy}, timeout=5)
    response.raise_for_status()
    return response.json()


def propose(http, draft, key=None, actor="maker", expected=202):
    headers = employee(http, actor, [MANAGER])
    if key:
        headers["Idempotency-Key"] = key
    res = http.patch(ADMIN + f"/rules/{draft['ruleId']}", headers=headers,
                     json={"status": "ACTIVE", "expectedVersion": draft["version"]}, timeout=10)
    assert res.status_code == expected, res.text
    return res.json()


def confirm(http, req, token, decision="APPROVED", expected=200, actor=None):
    res = http.post(ADMIN + f"/approval-requests/{req['requestId']}/confirm",
                    headers=actor or employee(http, "checker", [CHECKER]),
                    json={"decision": decision, "bepApprovalRef": token}, timeout=10)
    assert res.status_code == expected, res.status_code
    return res.json() if expected == 200 else None


def test_bep_rejects_unverified_decisions(browser, http, mode):
    for actor, roles, programs, version, ttl, expected in [
        ("maker", [MANAGER, CHECKER], [1], 1, 90, 409), ("reader", [READER], [1], 1, 90, 403),
        ("checker", [CHECKER], [2], 1, 90, 403), ("checker", [CHECKER], [1], 99, 90, 403),
        ("checker", [CHECKER], [1], 1, -1, 403)
    ]:
        draft = create_rule(http)
        req = propose(http, draft)
        headers = employee(http, actor, roles, programs)
        page, review = embed(browser, headers)
        aid = req["requestId"]
        option = review.locator(f'#request option[value="{aid}"]')
        review.locator("#requests").click()
        expect(review.locator("#status")).to_contain_text("hồ sơ chờ duyệt")
        bad = proof(http, req, version, ttl=ttl)
        if programs == [2]:
            expect(option).to_have_count(0)
            confirm(http, req, bad, expected=expected, actor=headers)
        else:
            review.locator("#request").select_option(str(aid))
            expect(review.locator("#detail")).to_contain_text(f'"requestId": {aid}')
            review.locator("#approval").fill(bad)
            with page.expect_response(ADMIN + f"/approval-requests/{aid}/confirm") as result:
                review.locator("#approve").click()
            assert result.value.status == expected
            expect(review.locator("#status.error")).to_be_visible()
            expect(option).to_have_count(1)
        rejected = confirm(http, req, proof(http, req, draft["version"], "REJECTED"), "REJECTED")
        assert rejected["status"] == "REJECTED"
        review.locator("#requests").click()
        expect(option).to_have_count(0)
        review.locator("#program").fill("2")
        expect(review.locator("#detail")).to_be_empty()
        assert rule(http, draft["ruleId"])["status"] == "DRAFT"
        if mode == "OBSERVE":
            assert workflow(http, req, "MATCHED")["decision"] == "REJECTED"
        page.close()


def test_submission_survives_lost_response(http):
    from concurrent.futures import ThreadPoolExecutor
    import requests

    draft, key = create_rule(http), uuid4().hex
    with ThreadPoolExecutor(2) as pool:
        a, b = list(pool.map(lambda _: propose(requests, draft, key), range(2)))
    assert a["requestId"] == b["requestId"]
    propose(http, create_rule(http), key, expected=409)
    propose(http, draft, key, actor="other", expected=409)
    propose(http, dict(draft, version=99), key, expected=409)
    assert confirm(http, a, proof(http, a, draft["version"], "REJECTED"), "REJECTED")["status"] == "REJECTED"
    assert propose(http, draft, key)["status"] == "REJECTED"
    assert propose(http, draft, uuid4().hex)["requestId"] != a["requestId"]


def test_frozen_review_requirements(http):
    draft = create_rule(http, requiredApprovals=2)
    req = propose(http, draft, uuid4().hex)
    assert req["requirements"]["levels"] == 2
    assert req["requirements"]["revision"] == draft["version"]
    assert req["requirements"]["reason"] == "RULE_ACTIVATION"
    assert confirm(http, req, proof(http, req, draft["version"]))["status"] == "REVIEW"
    assert rule(http, draft["ruleId"])["status"] == "DRAFT"
    archived = create_rule(http)
    pending = propose(http, archived)
    http.patch(ADMIN + f"/rules/{archived['ruleId']}", headers=employee(http, "maker", [MANAGER]),
               json={"status": "ARCHIVED"}, timeout=5).raise_for_status()
    confirm(http, pending, proof(http, pending, archived["version"]), expected=409)
    assert rule(http, archived["ruleId"])["status"] == "ARCHIVED"


WORKFLOW = ADMIN + "/programs/1/workflows"


def route(http, mode="OBSERVE", owner="ROCHALLOR", version=1):
    result = http.put(WORKFLOW, headers=employee(http, "manager", ["loyalty-admin"]),
                      json={"mode": mode, "owner": owner, "version": version}, timeout=5)
    assert result.status_code == 200, result.status_code


def workflow(http, req, state, timeout=18):
    headers = employee(http, "reader", [READER])
    def lookup():
        res = http.get(WORKFLOW + "/" + str(req["requestId"]), headers=headers, timeout=5)
        res.raise_for_status()
        return res.json()
    return poll(lookup, lambda r: r["state"] == state, timeout_s=timeout, what=state)


def test_workflow_wait_survives_version_change(http):
    route(http)
    draft = create_rule(http)
    req = propose(http, draft, uuid4().hex)
    obs = workflow(http, req, "WAITING")
    assert obs["version"] == 1 and obs["owner"] == "ROCHALLOR" and obs["mode"] == "OBSERVE"
    assert obs["revision"] == draft["version"] and obs["policyVersion"] == req["requirements"]["policyVersion"]
    assert rule(http, draft["ruleId"])["status"] == "DRAFT"
    route(http, version=2)
    new = workflow(http, propose(http, create_rule(http), uuid4().hex), "WAITING")
    assert new["version"] == 2
    assert workflow(http, req, "WAITING")["instanceId"] == obs["instanceId"]
    route(http, "OFF")


def gateway(http, path, body=None):
    url = f"http://{config.HOST}:{9305 + config.PORT_OFFSET}/fixture" + path
    return http.request("GET" if body is None else "POST", url,
                        headers={"X-Service-Key": os.environ["LAB_WORKFLOW_FIXTURE"]}, json=body, timeout=5)


@pytest.fixture(scope="module", autouse=True)
def definitions(http):
    poll(lambda: gateway(http, "/readyz").status_code, lambda n: n == 200, timeout_s=40, what="Rochallor")
    for i in (1, 2):
        expected = json.loads((config.REPO_ROOT / "workflows/rule-activation" / f"v{i}.json").read_text())
        assert gateway(http, f"/v1/definitions/loyalty-rule/versions/{i}").json() == dict(expected, version=i)
    # The fault lab alone adds an interrupting timer to exercise unexpected completion.
    if gateway(http, "/v1/definitions/loyalty-rule/versions/3").status_code == 404:
        expected["name"] = "Rule review 3"
        expected["steps"][0]["boundaryEvents"] = [
            dict(type="TIMER", duration="PT4S", interrupting=True, targetStepId="done")]
        assert gateway(http, "/v1/definitions", expected).status_code == 201


def fault(http, action, owner="rochallor"):
    gateway(http, "/fault", {"action": action, "owner": owner}).raise_for_status()


@pytest.mark.parametrize("failure", ["lost-start", "conflict", "closed"])
def test_recover_instance(http, failure):
    route(http)
    try:
        draft, key = create_rule(http), uuid4().hex
        fault(http, failure)
        pending = propose(http, draft, key)
        found = workflow(http, pending, "REVIEW" if failure == "closed" else "WAITING", 8)
        assert propose(http, draft, key)["requestId"] == pending["requestId"]
        rows = gateway(http, "/v1/instances?definitionId=loyalty-rule&businessKey=" + found["businessKey"]).json()
        assert rows["total"] == 1
        assert rows["items"][0]["id"] == found["instanceId"]
        assert rows["items"][0]["status"] == ("CANCELLED" if failure == "closed" else "WAITING")
    finally:
        fault(http, "clear")
        route(http, "OFF")


@pytest.mark.parametrize("failure", ["lost-signal", "before-signal-404", "before-signal-409", "before-signal-503"])
def test_wait_consumes_verified_decision_once(http, failure):
    route(http)
    try:
        draft = create_rule(http)
        req = propose(http, draft, uuid4().hex)
        fault(http, failure)
        token = proof(http, req, draft["version"], "REJECTED")
        for _ in range(2):
            assert confirm(http, req, token, "REJECTED")["status"] == "REJECTED"
        done = workflow(http, req, "MATCHED", 12)
        assert gateway(http, "/fault").json().get("rochallor") is None
        item = gateway(http, "/v1/instances/" + done["instanceId"]).json()
        assert item["status"] == "COMPLETED"
        assert item["variables"] == {"reference": done["businessKey"], "result": "REJECTED", "event": done["eventId"]}
        assert rule(http, draft["ruleId"])["status"] == "DRAFT"
    finally:
        fault(http, "clear")
        route(http, "OFF")


def test_workflow_cannot_decide_or_reopen(http):
    route(http)
    for action in ("cancel", "signals/decision"):
        draft = create_rule(http)
        req = propose(http, draft, uuid4().hex)
        active = workflow(http, req, "WAITING")
        url = "/v1/instances/" + active["instanceId"]
        assert gateway(http, url + "/signals/wrong", {"result": "APPLIED"}).status_code in (400, 404, 409)
        assert gateway(http, url + "/" + action, {} if action == "cancel" else {
            "result": "APPLIED", "actor": "checker", "program": 2, "version": 9}).ok
        assert gateway(http, url + "/signals/decision", {"result": "APPLIED"}).status_code in (404, 409)
        assert workflow(http, req, "REVIEW")["decision"] == "PENDING"
        assert rule(http, draft["ruleId"])["status"] == "DRAFT"
    route(http, "OFF")


def test_wait_timeout_and_cancellation_race(http):
    from concurrent.futures import ThreadPoolExecutor
    import requests
    route(http, version=3)
    try:
        draft = create_rule(http)
        req = propose(http, draft, uuid4().hex)
        current = workflow(http, req, "WAITING")
        path = "/v1/instances/" + current["instanceId"]
        poll(lambda: gateway(http, path).json()["status"], lambda state: state == "COMPLETED",
             timeout_s=25, what="WAIT interrupted by timer")
        assert gateway(http, path + "/signals/decision", {"result": "APPLIED"}).status_code in (404, 409)
        assert workflow(http, req, "REVIEW")["decision"] == "PENDING"
        assert rule(http, draft["ruleId"])["status"] == "DRAFT"
        route(http)
        other = create_rule(http)
        request = propose(http, other, uuid4().hex)
        path = "/v1/instances/" + workflow(http, request, "WAITING")["instanceId"]
        with ThreadPoolExecutor(2) as pool:
            race = list(pool.map(lambda suffix: gateway(requests, path + suffix, {}).status_code,
                                 ["/cancel", "/signals/decision"]))
        assert any(200 <= code < 300 for code in race)
        assert gateway(http, path).json()["status"] in ("CANCELLED", "COMPLETED")
        assert workflow(http, request, "REVIEW")["decision"] == "PENDING"
        assert rule(http, other["ruleId"])["status"] == "DRAFT"
        record("WF-T03", {"timer": "REVIEW", "race": race, "activations": 0})
    finally:
        route(http, "OFF")


def test_service_credentials_are_scoped(http):
    for key in ("LAB_ROCHALLOR_KEY", "LAB_BPM_KEY"):
        headers = {"X-Service-Key": os.environ[key], "X-Actor-Id": "service"}
        assert http.put(config.CORE + "/programs/1/workflows", headers=headers,
                        json={"mode": "OFF", "owner": "ROCHALLOR", "version": 1}, timeout=5).status_code == 403
        other = "bpm" if key == "LAB_ROCHALLOR_KEY" else "rochallor"
        url = f"http://{config.HOST}:{9305 + config.PORT_OFFSET}/{other}/v1/instances"
        assert http.get(url, headers=headers, timeout=5).status_code == 403
        assert http.get(config.EARNING + "/programs/1/modules", headers=headers, timeout=5).status_code == 403


def test_wrong_activation_receipt(http):
    draft = create_rule(http)
    request = propose(http, draft, uuid4().hex)
    http.put(config.CORE_PROXY + f"/fault/{draft['ruleId']}/wrong-receipt", timeout=4).raise_for_status()
    assert confirm(http, request, proof(http, request, draft["version"]))["status"] == "REVIEW"
    assert rule(http, draft["ruleId"])["status"] == "DRAFT"


def test_bep_submission_survives_reload(browser, http):
    draft = create_rule(http)
    headers = employee(http, "maker", [MANAGER])
    page, frame = embed(browser, headers)
    receipts = []
    url = ADMIN + "/rules/" + str(draft["ruleId"])

    def forward(call):
        response = call.fetch()
        assert response.status == 202
        receipts.append((call.request.headers["idempotency-key"], response.json()["requestId"]))
        if len(receipts) == 1:
            call.abort()
        else:
            call.fulfill(response=response)

    page.route(url, forward)
    for attempt in range(2):
        if attempt:
            page.reload()
            frame.locator("#token").fill(headers["Authorization"][7:])
        frame.locator("#load").click()
        expect(frame.locator("#status")).to_contain_text("Đã tải")
        frame.locator("#versions").select_option(str(draft["ruleId"]))
        frame.locator("#submit").click()
        expect(frame.locator("#status")).to_contain_text("Đã gửi" if attempt else "Failed to fetch")
    assert len(receipts) == 2 and receipts[0] == receipts[1]
    page.close()


def test_bep_recovers_activated_rule(http, browser):
    route(http)
    prior = http.get(ADMIN + "/programs/1/rules", headers=employee(http, "maker", [MANAGER]), timeout=5).json()
    versions = [r["ruleId"] for r in prior if r["status"] == "ACTIVE" and r["dslJson"]["earnSource"] == "TOPUP"]
    draft = create_rule(http, "TOPUP", previousRuleId=max(versions, default=None))
    req = propose(http, draft, uuid4().hex)
    token = proof(http, req, draft["version"])
    http.put(config.CORE_PROXY + f"/fault/{draft['ruleId']}/activated", timeout=4).raise_for_status()
    confirm(http, req, token, expected=503)
    from conftest import _wait_healthy
    from ops_cases import compose
    compose("restart", "loyalty-core")
    _wait_healthy()
    confirm(http, req, token, expected=403, actor=employee(http, "reader", [READER]))
    page, view = embed(browser, employee(http, "checker", [CHECKER]))
    view.locator("#queueState").select_option("APPLYING")
    view.locator("#requests").click()
    view.locator("#request").select_option(str(req["requestId"]))
    expect(view.locator("#detail")).to_contain_text("APPLYING")
    view.locator("#flow").click()
    expect(view.locator("#flowDetail")).to_contain_text("APPLYING")
    confirm(http, req, "wrong", expected=409)
    view.locator("#approval").fill(token)
    view.locator("#approve").click()
    expect(view.locator("#status")).to_contain_text("APPLIED")
    assert workflow(http, req, "MATCHED")["decision"] == "APPLIED"
    assert rule(http, draft["ruleId"])["activationRequestId"] == req["requestId"]
    route(http, "OFF")
    page.close()


def test_one_coordinator_across_config_change_and_outage(http, browser):
    route(http, "COORDINATE", "BPM")
    draft = create_rule(http)
    req = propose(http, draft, uuid4().hex)
    old = workflow(http, req, "WAITING", 8)
    assert old["owner"] == "BPM"
    route(http, "COORDINATE")
    other = create_rule(http)
    fresh = propose(http, other, uuid4().hex)
    assert workflow(http, fresh, "WAITING")["owner"] == "ROCHALLOR"
    page, view = embed(browser, employee(http, "checker", [CHECKER]))
    view.locator("#requests").click()
    for item, owner in ((req, "BPM"), (fresh, "ROCHALLOR")):
        view.locator("#request").select_option(str(item["requestId"]))
        view.locator("#flow").click()
        expect(view.locator("#flowDetail")).to_contain_text(f'"owner": "{owner}"')
        assert json.loads(view.locator("#flowDetail").inner_text())["requestId"] == item["requestId"]
    page.close()
    token = proof(http, req, draft["version"], "REJECTED")
    fault(http, "offline", "bpm")
    try:
        confirm(http, req, token, "REJECTED", expected=409)
        assert workflow(http, req, "WAITING")["decision"] == "PENDING"
        route(http, "PAUSED")
        propose(http, create_rule(http), uuid4().hex, expected=409)
        assert confirm(http, fresh, proof(http, fresh, other["version"], "REJECTED"), "REJECTED")["status"] == "REJECTED"
        assert workflow(http, fresh, "MATCHED")["owner"] == "ROCHALLOR"
        assert gateway(http, "/v1/instances?businessKey=" + old["businessKey"]).json()["total"] == 0
    finally:
        fault(http, "clear", "bpm")
        route(http, "OFF")
    assert confirm(http, req, token, "REJECTED")["status"] == "REJECTED"
    assert workflow(http, req, "MATCHED")["instanceId"] == old["instanceId"]


def earn(http, bus, key, expected, **fields):
    headers = mobile(http)
    url = MOBILE + "/balance"
    def balance():
        return http.get(url, headers=headers, timeout=5).json()["redeemableBalance"]
    before = balance()
    started = time.monotonic()
    bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"],
                     {"schemaVersion": 2, "channel": "card_spend", **IDENTITY,
                      "event": {"eventId": key, "occurredAt": timestamp(), "amountMinor": DATA["purchaseMinor"],
                                "currency": DATA["currency"], **fields}})
    poll(balance, lambda b: b == before + expected, timeout_s=20, what="points after " + key)
    return round(1000 * (time.monotonic() - started))


@pytest.mark.parametrize("mode_name,owner", [("OFF", "ROCHALLOR"), ("OBSERVE", "ROCHALLOR"),
                                              ("COORDINATE", "ROCHALLOR"), ("COORDINATE", "BPM")])
def test_workflow_load_and_scope(http, bus, mode_name, owner):
    from concurrent.futures import ThreadPoolExecutor
    import requests

    route(http, mode_name, owner)
    drafts = [create_rule(http) for _ in range(6)]

    def send(draft):
        started = time.monotonic()
        req = propose(requests, draft, uuid4().hex)
        return req, round((time.monotonic() - started) * 1000)

    with ThreadPoolExecutor(6) as pool:
        cases = list(pool.map(send, drafts))
    latency = max(ms for _, ms in cases)
    assert latency < 5000
    if mode_name != "OFF":
        for req, _ in cases:
            trace = workflow(http, req, "WAITING")
            assert trace["owner"] == owner and trace["programId"] == 1
            assert all(field not in json.dumps(trace) for field in ("actor", "token", "accountNumber", "bepApprovalRef"))
        wrong_program = employee(http, "other", [READER], [2])
        lookup = WORKFLOW + "/" + str(cases[0][0]["requestId"])
        assert http.get(lookup, headers=wrong_program, timeout=5).status_code == 403
        assert http.get(lookup.replace("/1/", "/2/"), headers=wrong_program, timeout=5).status_code == 404
        assert http.put(WORKFLOW, headers=employee(http, "reader", [READER]), json={}, timeout=5).status_code == 403
        fault(http, "offline", owner.lower())
    try:
        elapsed = earn(http, bus, "load-" + uuid4().hex, 17)
    finally:
        fault(http, "clear", owner.lower())
    started = time.monotonic()
    for (req, _), draft in zip(cases, drafts):
        confirm(http, req, proof(http, req, draft["version"], "REJECTED"), "REJECTED")
    if mode_name != "OFF":
        for req, _ in cases:
            assert workflow(http, req, "MATCHED", 30)["decision"] == "REJECTED"
    recovery = round(1000 * (time.monotonic() - started))
    assert recovery < 30000
    record("WF-04", {"mode": mode_name, "owner": owner, "proposals": len(cases),
                     "submitP95Ms": latency, "earnDuringOutageMs": elapsed, "recoveryMs": recovery,
                     "reconciliation": reconciled()})
    route(http, "OFF")


def test_workflow_split_restart(http, browser):
    from conftest import _wait_healthy
    from ops_cases import compose
    route(http)
    draft, key = create_rule(http), uuid4().hex
    fault(http, "offline")
    try:
        req = propose(http, draft, key)
        view = workflow(http, req, "QUEUED", 5)
        proof_ref = proof(http, req, draft["version"], "REJECTED")
        assert confirm(http, req, proof_ref, "REJECTED")["status"] == "REJECTED"
        compose("restart", "loyalty-core")
        _wait_healthy()
        assert propose(http, draft, key)["requestId"] == req["requestId"]
        assert workflow(http, req, "QUEUED", 5)["overdue"]
    finally:
        fault(http, "clear")
        route(http, "OFF")
    started = time.monotonic()
    recovered = workflow(http, req, "MATCHED", 30)
    assert recovered["businessKey"] == view["businessKey"] and recovered["decision"] == "REJECTED"
    rows = gateway(http, "/v1/instances?definitionId=loyalty-rule&businessKey=" + view["businessKey"]).json()
    assert rows["total"] == 1 and rows["items"][0]["status"] == "COMPLETED"
    recovery = round(1000 * (time.monotonic() - started))
    route(http, "COORDINATE")
    item = create_rule(http)
    other = propose(http, item, uuid4().hex)
    trace = workflow(http, other, "WAITING")
    token = proof(http, other, item["version"], "REJECTED")
    route(http, "PAUSED")
    compose("stop", "-t", "1", "rochallor-engine")
    try:
        confirm(http, other, token, "REJECTED", expected=409)
        page, checker = embed(browser, employee(http, "checker", [CHECKER]))
        checker.locator("#requests").click()
        checker.locator("#request").select_option(str(other["requestId"]))
        checker.locator("#flow").click()
        expect(checker.locator("#flowDetail")).to_contain_text("UNAVAILABLE")
        page.close()
    finally:
        compose("start", "rochallor-engine")
    poll(lambda: gateway(http, "/readyz").status_code, lambda n: n == 200, timeout_s=30, what="engine recovery")
    assert confirm(http, other, token, "REJECTED")["status"] == "REJECTED"
    assert workflow(http, other, "MATCHED")["instanceId"] == trace["instanceId"]
    route(http, "OFF")
    record("WF-T10", {"recoveryMs": recovery, "restarts": ["core", "engine"], "reviewed": 2})


def card_policy(reference, points=23):
    return {"dslVersion": 2, "earnSource": "CARD_SPEND", "module": reference, "groups": {"g": "STACK"},
            "limit": 50, "benefits": [{"key": "merchant", "group": "g", "priority": 0,
            "when": "moduleGroup == 'LOCAL'", "points": str(points), "balance": "BOTH"}]}


def package(version=1):
    import subprocess
    import sys
    sdk = Path(os.environ.get("LAB_MODULE_SDK", config.REPO_ROOT / "sdk" / "bank-module-sdk"))
    return json.loads(subprocess.check_output([sys.executable, "module_sdk.py", "build", "merchant.wat",
                                               BANK_ID, "maker", str(version)], cwd=sdk))


def modules(http, actor="maker", roles=(MANAGER,), program=1, action=None, body=None):
    url = ADMIN + f"/programs/{program}/modules" + ("/" + action if action else "")
    return http.request("GET" if body is None else "POST", url, headers=employee(http, actor, roles, [program]),
                        json=body, timeout=5)


def review(http, pkg, action, actor="operator", roles=("loyalty-admin",), program=1, status=200):
    a = pkg["artifact"]
    result = modules(http, actor, roles, program, action,
                     dict(id=a["id"], version=a["version"], digest=pkg["digest"], reason="LAB"))
    assert result.status_code == status, result.text
    return result.json()


def register(http, pkg):
    res = modules(http, body=pkg)
    assert res.status_code == 200, res.text
    return res.json()


def enable(http, pkg):
    state = register(http, pkg)["state"]
    if state == "SUBMITTED":
        state = review(http, pkg, "APPROVE", "checker", [CHECKER])["state"]
    if state == "APPROVED":
        state = review(http, pkg, "GRANT")["state"]
    assert state == "GRANTED"


def test_register_module(http):
    from concurrent.futures import ThreadPoolExecutor
    from database import snapshot
    pkg = package()
    with ThreadPoolExecutor(2) as pool:
        one, two = pool.map(lambda p: register(http, p), [pkg, pkg])
    assert one == two == register(http, pkg)
    assert one["package"] == pkg and one["maker"] == "maker" and one["tested"] == 2
    assert modules(http, body=dict(pkg, digest="f" * 64)).status_code == 409
    assert modules(http, actor="other", body=pkg).status_code == 403
    assert modules(http, body=alternate(1)).status_code == 409
    assert modules(http, body=dict(pkg, artifact=dict(pkg["artifact"], bank="outside"))).status_code == 403
    assert modules(http, body=dict(pkg, artifact=dict(pkg["artifact"], version=77, sdk="unsupported"))).status_code == 422
    assert modules(http, roles=[READER], body=pkg).status_code == 403
    review(http, pkg, "APPROVE", "maker", [CHECKER], status=403)
    review(http, dict(pkg, digest="a" * 64), "APPROVE", "checker", [CHECKER], status=409)
    review(http, pkg, "GRANT", "checker", [CHECKER], status=403)
    if one["state"] == "SUBMITTED":
        review(http, pkg, "GRANT", status=409)
        assert not modules(http, action="catalog").json()
        review(http, pkg, "APPROVE", "checker", [CHECKER])
        assert not modules(http, action="catalog").json()
        review(http, pkg, "GRANT")
    assert register(http, pkg)["checker"] == "checker"
    blocked = snapshot("earning", """
        select actor_keycloak_id as actor, after_json::jsonb as detail from earning_audit_log
          where action='ModuleBlocked' and entity_id is not null and actor_keycloak_id='maker'
        """)
    assert {"actor": "maker", "detail": {"program": 1, "operation": "APPROVE", "reason": "MODULE_FORBIDDEN"}} in blocked


def test_bep_module_simulation(browser, http):
    enable(http, package())
    headers = employee(http, "maker", [MANAGER], [p["id"] for p in BANK["programs"]])
    page, view = embed(browser, headers)
    view.locator("#load").click()
    expect(view.locator("#status")).to_contain_text("Đã tải")
    choice = view.locator("#module")
    expect(choice).to_be_visible()
    choice.select_option(label="merchant · v1")
    view.get_by_label("when 1").fill("moduleGroup == 'LOCAL'")
    view.get_by_label("points 1").fill("23")
    view.locator("#samples").fill(json.dumps([{"subject": "A", "facts": {"amount": 100, "mcc": m}}
                                                for m in ["5411", "7011"]]))
    view.locator("#simulate").click()
    expect(view.locator("#summary")).to_contain_text("23 điểm đổi thưởng")
    report = json.loads(view.locator("#result").inner_text())
    assert [r["grants"] for r in report["samples"]] == [{"base0": 23}, {}]
    assert [(m["version"], m["group"], m["reason"]) for m in report["modules"]] == [
        (1, "LOCAL", "PARTNER"), (1, "OTHER", "REGULAR")]
    record("MOD-BEP-01", {"grants": [r["grants"] for r in report["samples"]], "modules": report["modules"]})
    view.locator("#code").click()
    policy = json.loads(view.locator("#json").input_value())
    if len(BANK["programs"]) < 2:
        page.close()
        return
    # Hold a real P1 simulation response until the operator has moved to P2.
    delayed = []
    page.route(ADMIN + "/programs/1/policies/simulate", lambda route: delayed.append((route, route.fetch())))
    view.locator("#simulate").click()
    for _ in range(50):
        if delayed:
            break
        page.wait_for_timeout(100)
    call, response = delayed.pop()
    assert response.status == 200
    view.locator("#program").fill("2")
    call.fulfill(response=response)
    expect(view.locator("#status")).to_contain_text("Phiên đã thay đổi")
    view.locator("#load").click()
    expect(view.locator("#status")).to_contain_text("Đã tải")
    expect(choice.locator("option")).to_have_count(1)
    expect(view.locator("#result")).to_be_empty()
    res = http.post(ADMIN + "/programs/2/policies/simulate", headers=headers, timeout=5,
                    json={"policy": policy, "samples": [{"facts": {"mcc": "5411"}}]})
    assert res.status_code == 403, res.text
    sources = http.get(ADMIN + "/programs/2/earn-sources", headers=headers, timeout=5).json()
    source = next(s["earnSourceId"] for s in sources if s["earnSourceCode"] == "CARD_SPEND")
    saved = http.post(ADMIN + "/programs/2/rules", headers=headers, timeout=5,
                      json={"earnSourceId": source, "dslJson": policy})
    assert saved.status_code == 403, saved.text
    page.close()


def ref(pkg):
    return {"id": pkg["artifact"]["id"], "version": pkg["artifact"]["version"], "digest": pkg["digest"]}


def balances(http):
    data = http.get(MOBILE + "/balance", headers=mobile(http), timeout=5).json()
    return data["qualifyingBalance"], data["redeemableBalance"]


def release(browser, http, policy, start=None):
    maker = employee(http, "maker", [MANAGER])
    page, view = embed(browser, maker)
    other, checker = embed(browser, employee(http, "checker", [CHECKER]))
    view.locator("#load").click()
    expect(view.locator("#status")).to_contain_text("Đã tải")
    rules = http.get(ADMIN + "/programs/1/rules", headers=maker, timeout=5).json()
    previous = [r["ruleId"] for r in rules if r["status"] == "ACTIVE" and r["dslJson"]["earnSource"] == "CARD_SPEND"]
    if previous:
        policy = dict(policy, previousRuleId=max(previous))
    view.locator("#code").click()
    view.locator("#json").fill(json.dumps(policy))
    if start:
        view.locator("#start").fill(start.astimezone().strftime("%Y-%m-%dT%H:%M:%S"))
    with page.expect_response(ADMIN + "/programs/1/rules") as save:
        view.locator("#save").click()
    assert save.value.status == 201, save.value.text()
    draft = save.value.json()
    with page.expect_response(ADMIN + f"/rules/{draft['ruleId']}") as submit:
        view.locator("#submit").click()
    req = submit.value.json()
    checker.locator("#requests").click()
    checker.locator("#request").select_option(str(req["requestId"]))
    expect(checker.locator("#detail")).to_contain_text(policy["module"]["digest"])
    checker.locator("#approval").fill(proof(http, req, draft["version"]))
    checker.locator("#approve").click()
    expect(checker.locator("#status")).to_contain_text("APPLIED")
    other.close()
    page.close()
    active = rule(http, draft["ruleId"])
    assert active["activationRequestId"] == req["requestId"]
    return active


def send_card(bus, mcc, when=None):
    event = {"schemaVersion": 2, "channel": "card_spend", **IDENTITY, "event": {
        "eventId": "mod-" + uuid4().hex, "occurredAt": when or timestamp(), "mcc": mcc,
        "amountMinor": DATA["purchaseMinor"], "currency": DATA["currency"]}}
    bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], event)
    return event


def decision(http, event, state="APPLIED"):
    headers = employee(http, "reader", [READER])
    def read():
        r = http.get(ADMIN + "/programs/1/policies/decisions", headers=headers,
                     params={"eventId": event["event"]["eventId"]}, timeout=5)
        assert r.status_code in (200, 404), r.text
        return r.json() if r.ok else {}
    return poll(read, lambda d: d.get("state") == state and not d["deliveryPending"], timeout_s=20, what=state)


def test_module_release(browser, http, bus):
    pkg = package()
    enable(http, pkg)
    http.post(MOBILE + "/opt-in", headers=mobile(http), json={"tcsVersion": 1}, timeout=5).raise_for_status()
    active = release(browser, http, dict(card_policy(ref(pkg)), reset=True))
    start = balances(http)
    receipts = reconciled()["earnReceipts"]
    paid = send_card(bus, "5411")
    zero = send_card(bus, "7011")
    for event, points, group in [(paid, 23, "LOCAL"), (zero, 0, "OTHER")]:
        trace = decision(http, event)
        assert trace["ruleId"] == active["ruleId"]
        assert trace["qualifying"] == trace["redeemable"] == points
        assert trace["module"]["digest"] == pkg["digest"] and trace["module"]["group"] == group
        assert event["event"]["mcc"] not in json.dumps(trace)
        bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], event)
    send_card(bus, "5411", "2020-01-01T00:00:00Z")
    assert reconciled()["earnReceipts"] == receipts + 2
    assert balances(http) == tuple(x + 23 for x in start)
    record("MOD-T03", {"points": 23, "zero": 0, "version": 1, "rule": active["ruleId"], "replayed": 2})


def score_policy(pkg):
    policy = card_policy(ref(pkg), 3)
    policy["facts"] = [dict(name="rating", type="NUMBER", version=1, source="scores", field="score",
                            unit="POINT", maxAgeSeconds=60)]
    policy["benefits"][0]["when"] = "moduleGroup == 'LOCAL' && rating >= 10"
    return policy


def score(http, at, program=1, key=None, **overrides):
    identity = http.post(config.CORE + "/v2/customer-identities/lookup", json=IDENTITY, timeout=5).json()
    data = dict(customerId=identity["customerId"], observedAt=at, fields={"score": 11},
                units={"score": "POINT"}, reference="REF-" + uuid4().hex)
    return http.post(config.EARNING + f"/programs/{program}/policies/facts/scores",
                     headers={"X-Service-Key": key or os.environ["LAB_SCORE_KEY"]},
                     json={**data, **overrides}, timeout=5)


def test_read_only_connector(http):
    for invalid in ({"reference": None}, {"reference": "raw data"}, {"fields": {"unknown": 11}},
                    {"fields": {"score": "11"}}, {"units": {}}, {"units": {"score": "USD"}}):
        r = score(http, timestamp(seconds=-30), **invalid)
        assert r.status_code == 400 and "raw data" not in r.text
    assert score(http, timestamp(seconds=5)).status_code == 400
    assert score(http, timestamp(), program=2).status_code == 403
    assert score(http, timestamp(), key="different-bank").status_code == 403
    when = timestamp(seconds=-60)
    assert score(http, when, reference="FEED-1").ok
    assert score(http, when, reference="FEED-2").status_code == 409


def test_bep_connector_as_of(browser, http, bus):
    from datetime import datetime, timedelta, timezone
    pkg = package()
    enable(http, pkg)
    policy = dict(score_policy(pkg), reset=True)
    active = release(browser, http, policy)
    start = datetime.now(timezone.utc).replace(microsecond=0) + timedelta(seconds=1)
    end = start + timedelta(seconds=2)
    time.sleep(max(0, (end - datetime.now(timezone.utc)).total_seconds()))
    def at(delta):
        return (start + timedelta(seconds=delta)).isoformat()
    assert score(http, at(-61)).ok
    assert score(http, at(1), reference="EXACT").ok
    late = send_card(bus, "5411", at(0))
    waiting = decision(http, late, "WAITING_FACTS")
    assert not waiting["observations"] and not waiting["qualifying"]
    assert score(http, at(-60), reference="BOUNDARY").ok
    bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], late)
    exact = send_card(bus, "5411", at(1))
    for event, reference in ((late, "BOUNDARY"), (exact, "EXACT")):
        d = decision(http, event)
        assert d["ruleId"] == active["ruleId"] and d["redeemable"] == 3
        evidence = d["observations"]["rating"]
        assert evidence["unit"] == "POINT" and evidence["reference"] == reference
        assert "value" not in evidence
    assert decision(http, late)["module"] == waiting["module"]
    before = balances(http), reconciled()
    page, view = embed(browser, employee(http, "reader", [READER]))
    view.locator("#code").click()
    view.locator("#json").fill(json.dumps(policy))
    view.locator("#mode").select_option("history")
    for field, value in (("#from", start), ("#to", end)):
        view.locator(field).fill(value.astimezone().strftime("%Y-%m-%dT%H:%M:%S"))
    view.locator("#simulate").click()
    expect(view.locator("#summary")).to_contain_text("6 điểm đổi thưởng")
    replay = http.post(ADMIN + f"/programs/1/rules/{active['ruleId']}/dry-run",
                       headers=employee(http, "reader", [READER]),
                       json={"eventReplayWindow": at(0) + "/" + at(2)}, timeout=6)
    assert replay.ok and replay.json()["totalRedeemable"] == 6, replay.text
    assert before == (balances(http), reconciled())
    record("MOD-T06", {"referenceRequired": True, "ageBoundarySeconds": 60, "recovered": True, "points": 6})
    page.close()


def alternate(version=2):
    from hashlib import sha256
    pkg = package(version)
    pkg["artifact"]["outputs"].reverse()
    pkg["digest"] = sha256(json.dumps(pkg["artifact"], sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    return pkg


def test_bep_review_and_compare(browser, http):
    old = package()
    enable(http, old)
    new = alternate()
    item = register(http, new)
    point_in_time = balances(http), reconciled()
    for action, actor, roles, before, after in [
            ("APPROVE", "checker", [CHECKER], "SUBMITTED", "APPROVED"),
            ("GRANT", "operator", ["loyalty-admin"], "APPROVED", "GRANTED")]:
        if item["state"] != before:
            continue
        page, view = embed(browser, employee(http, actor, roles))
        view.locator("#packages summary").click()
        view.locator("#inspect").click()
        view.locator("#inspection").select_option(new["digest"])
        detail = view.locator("#moduleDetail")
        expect(detail).to_contain_text(new["digest"])
        assert json.loads(detail.inner_text()) == item
        view.locator("#moduleAction").select_option(action)
        view.locator("#reason").fill("VERIFIED")
        view.locator("#reviewModule").click()
        expect(detail).to_contain_text('"state": "' + after + '"')
        item = json.loads(detail.inner_text())
        page.close()
    assert [h["by"] for h in item["history"]] == ["maker", "checker", "operator"]
    page, view = embed(browser, employee(http, "reader", [READER]))
    view.locator("#load").click()
    expect(view.locator("#status")).to_contain_text("Đã tải")
    view.locator("#module").select_option(old["digest"])
    view.get_by_label("when 1").fill("moduleGroup == 'LOCAL'")
    view.get_by_label("points 1").fill("10")
    view.locator("#limit").fill("10")
    view.locator("#samples").fill(json.dumps([{"subject": "A", "facts": {"mcc": mcc}}
                                               for mcc in ("5411", "7011")]))
    view.locator("#compareModule").select_option(new["digest"])
    view.locator("#compare").click()
    diff = view.locator("#comparison")
    expect(diff).to_contain_text("PARTNER")
    changes = json.loads(diff.inner_text())
    assert [r["delta"] for r in changes] == [-10, 10]
    assert [(r["before"]["group"], r["after"]["group"]) for r in changes] == [
        ("LOCAL", "OTHER"), ("OTHER", "LOCAL")]
    view.locator("#token").fill(employee(http, "other", [MANAGER], [99])["Authorization"][7:])
    expect(diff).to_be_empty()
    expect(view.locator("#module option")).to_have_count(1)
    expect(view.locator("#inspection option")).to_have_count(0)
    with page.expect_response(ADMIN + "/programs/1/modules/catalog") as outside:
        view.locator("#load").click()
    assert outside.value.status == 403
    assert point_in_time == (balances(http), reconciled())
    record("MOD-T02", {"version": 2, "history": [h["action"] for h in item["history"]], "changes": changes})
    page.close()


def scheduled_release(browser, http, policy):
    from datetime import datetime, timezone, timedelta
    start = (datetime.now(timezone.utc) + timedelta(seconds=5)).replace(microsecond=0)
    rule = release(browser, http, policy, start)
    assert datetime.fromisoformat(rule["effectiveFrom"]) == start
    assert datetime.now(timezone.utc) < start
    time.sleep((start - datetime.now(timezone.utc)).total_seconds() + 0.1)
    return rule, start


def test_module_switch(browser, http, bus):
    from datetime import timedelta
    old, new = package(), alternate()
    for pkg in (old, new):
        enable(http, pkg)
    first = release(browser, http, dict(card_policy(ref(old)), reset=True))
    receipts = reconciled()["earnReceipts"]
    before = balances(http)
    second, at = scheduled_release(browser, http, card_policy(ref(new)))
    on = send_card(bus, "7011", at.isoformat())
    late = send_card(bus, "5411", (at - timedelta(microseconds=1)).isoformat())
    after = send_card(bus, "7011")
    evidence = []
    for event, expected, amount in [(on, second, 23), (late, first, 23), (after, second, 4)]:
        d = decision(http, event)
        assert d["ruleId"] == expected["ruleId"] and d["epoch"] == first["ruleId"]
        assert d["qualifying"] == d["redeemable"] == amount
        evidence.append(d)
    for event, prior in zip([after, late, on], reversed(evidence)):
        bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], event)
        assert decision(http, event) == prior
    assert reconciled()["earnReceipts"] == receipts + 3
    assert balances(http) == tuple(x + 50 for x in before)
    record("MOD-T05", {"versions": [d["module"]["version"] for d in evidence],
                       "points": [d["redeemable"] for d in evidence], "cap": 50})


def simulate(http, policy, **facts):
    return http.post(ADMIN + "/programs/1/policies/simulate", headers=employee(http, "maker", [MANAGER]),
                     json={"policy": policy, "samples": [{"facts": facts}]}, timeout=5)


def test_module_outage(browser, http, bus):
    from ops_cases import compose
    pkg = alternate()
    enable(http, pkg)
    policy = dict(card_policy(ref(pkg), 11), reset=True)
    del policy["limit"]
    policy["groups"]["independent"] = "STACK"
    base = dict(key="base", group="independent", priority=1, when="true", points="2", balance="BOTH")
    policy["benefits"].append(base)
    independent = dict(dslVersion=2, earnSource="CARD_SPEND", groups={"independent": "STACK"}, benefits=[base])
    active = release(browser, http, policy)
    receipts = reconciled()["earnReceipts"]
    before = balances(http)
    compose("stop", "-t", "1", "module-runner")
    try:
        blocked = simulate(http, policy, mcc="7011", moduleGroup="LOCAL")
        assert blocked.status_code == 503 and "MODULE_UNAVAILABLE" == blocked.json()["code"]
        assert simulate(http, independent, amount=100).json()["totalRedeemable"] == 2
        event = send_card(bus, "7011")
        partial = decision(http, event, "WAITING_FACTS")
        assert partial["ruleId"] == active["ruleId"] and partial["module"]["reason"] == "MODULE_UNAVAILABLE"
        assert partial["qualifying"] == partial["redeemable"] == 2
        assert balances(http) == tuple(x + 2 for x in before)
        details = register(http, pkg)
        assert details["pending"] == 1 and active["ruleId"] in details["rules"]
        assert details["warnings"][0]["reason"] == "MODULE_UNAVAILABLE"
    finally:
        compose("start", "module-runner")
        poll(lambda: simulate(http, policy, mcc="7011").status_code, lambda status: status == 200,
             timeout_s=20, what="independent runner back online")
        bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], event)
    result = decision(http, event)
    assert result["qualifying"] == result["redeemable"] == 13
    assert result["module"]["elapsedMs"] <= 500 and result["module"]["fuel"] <= 10000
    assert reconciled()["earnReceipts"] == receipts + 1
    assert balances(http) == tuple(x + 13 for x in before)
    record("MOD-T04", {"partial": 2, "recovered": 11, "execution": result["module"]})


def test_module_revoke_restart_and_rollback(browser, http, bus):
    from ops_cases import compose
    from conftest import _wait_healthy
    from reconcile import report
    old, bad = package(), alternate()
    for pkg in (old, bad):
        enable(http, pkg)
    policy = dict(card_policy(ref(bad), 7), reset=True)
    active = release(browser, http, policy)
    start = balances(http)
    paid, zero = send_card(bus, "7011"), send_card(bus, "5411")
    historical = [decision(http, e) for e in (paid, zero)]
    assert [d["redeemable"] for d in historical] == [7, 0]
    receipts = reconciled()["earnReceipts"]
    draft = create_rule(http, "CARD_SPEND", **dict(policy, previousRuleId=active["ruleId"]))
    req = propose(http, draft)
    def executions():
        return compose("logs", "--no-color", "module-runner").count("classify " + bad["digest"])

    prior_calls = executions()
    assert prior_calls >= 2
    review(http, bad, "RETIRE", "reader", [READER], status=403)
    details = review(http, bad, "RETIRE")
    assert active["ruleId"] in details["rules"] and draft["ruleId"] in details["rules"]
    assert simulate(http, policy, mcc="7011").status_code == 403
    assert confirm(http, req, proof(http, req, draft["version"]))["status"] == "REVIEW"
    assert rule(http, draft["ruleId"])["status"] == "DRAFT"
    headers = employee(http, "maker", [MANAGER])
    res = http.post(ADMIN + "/programs/1/rules", headers=headers, timeout=5,
                    json={"earnSourceId": draft["earnSourceId"], "dslJson": policy})
    assert res.status_code == 403
    compose("stop", "-t", "1", "module-runner")
    try:
        pending = send_card(bus, "7011")
        assert decision(http, pending, "WAITING_FACTS")["module"]["reason"] == "MODULE_UNAVAILABLE"
        details = review(http, bad, "REVOKE")
        assert details["pending"] == 1 and details["state"] == "REVOKED"
        compose("restart", "loyalty-earning")
        _wait_healthy()
        bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], pending)
        alert = poll(lambda: register(http, bad)["warnings"][0], lambda w: w["review"],
                     timeout_s=20, what="revoked package under review")
        assert alert["reason"] == "MODULE_FORBIDDEN"
        assert simulate(http, policy, mcc="7011").status_code == 403
        page, view = embed(browser, employee(http, "reader", [READER]))
        for event, expected in zip((paid, zero), historical):
            key = event["event"]["eventId"]
            view.locator("#event").fill(key)
            view.locator("#lookup").click()
            expect(view.locator("#receipt")).to_contain_text(key)
            actual = json.loads(view.locator("#receipt").inner_text())
            assert actual == expected and actual["activationRequestId"] == active["activationRequestId"]
            assert not actual["evidenceMissing"] and actual["module"]["digest"] == bad["digest"]
            denied = http.get(ADMIN + "/programs/1/policies/decisions", params={"eventId": key},
                              headers=employee(http, "other", [READER], [2]), timeout=5)
            assert denied.status_code == 403
        view.locator("#program").fill("2")
        expect(view.locator("#receipt")).to_be_empty()
        page.close()
        assert balances(http) == tuple(x + 7 for x in start)
    finally:
        compose("start", "module-runner")
    assert simulate(http, policy, mcc="7011").status_code == 403
    rollback, boundary = scheduled_release(browser, http, card_policy(ref(old), 9))
    fresh = send_card(bus, "5411", boundary.isoformat())
    d = decision(http, fresh)
    assert d["module"]["version"] == 1 and d["ruleId"] == rollback["ruleId"] and d["redeemable"] == 9
    for event in [zero, paid, pending, fresh]:
        bus.produce_json("loyalty.ingress.v2", IDENTITY["externalId"], event)
    assert [decision(http, e) for e in (paid, zero)] == historical
    assert decision(http, pending, "WAITING_FACTS")["module"]["review"]
    end = poll(report, lambda r: r["issues"] == ["unresolved earn source"], timeout_s=20, what="one quarantined event")
    assert end["earnReceipts"] == receipts + 1 and end == report()
    assert balances(http) == tuple(x + 16 for x in start)
    assert register(http, bad)["pending"] == 1
    assert executions() == prior_calls
    record("MOD-T07", {"archivedVersion": bad["artifact"]["version"], "offlineLookups": 2, "points": [7, 0]})
    record("MOD-T08", {"rollbackVersion": 1, "newPoints": 9, "heldForReview": 1, "reconciliation": end})


def test_lab_logs_and_evidence_exclude_sensitive_values():
    from ops_cases import compose
    import re

    logs = compose("logs", "--no-color", "loyalty-admin-bff", "loyalty-core", "loyalty-earning",
                   "module-runner", "workflow-gateway", "rochallor-engine")
    evidence = Path(os.environ["EXTENSION_EVIDENCE"]).read_text()
    markers = [os.environ[key] for key in ("LAB_IAM_FIXTURE", "LAB_IAM_SERVICE", "LAB_WORKFLOW_SERVICE",
               "LAB_ROCHALLOR_KEY", "LAB_BPM_KEY", "LAB_WORKFLOW_FIXTURE", "LAB_MODULE_RUNNER",
               "LAB_MODULE_SERVICE", "LAB_SCORE_KEY")]
    markers += [json.dumps(IDENTITY["externalId"]), json.dumps(DATA["accountNumber"]), "Bearer "]
    if any(marker in logs or marker in evidence for marker in markers if marker):
        pytest.fail("sensitive fixture value in logs or evidence")
    if re.search(r'"(?:bepApprovalRef|accountNumber|externalId|token)"\s*:', evidence):
        pytest.fail("unexpected identity or credential field in evidence")
