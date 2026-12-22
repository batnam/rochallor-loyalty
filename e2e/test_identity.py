"""CFG-03. Exercise the identity API through its public HTTP contract on real PostgreSQL."""
import os
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4

import pytest
import requests

import config

URL = config.CORE + "/v2/customer-identities"


def resolve(source, external, *, create=True):
    return requests.post(URL if create else URL + "/lookup",
                         json={"source": source, "externalId": external}, timeout=5)


def test_concurrent_creation_and_reverse_lookup():
    external = str(uuid4())
    assert resolve("RETAIL", external, create=False).status_code == 404
    with ThreadPoolExecutor(8) as pool:
        replies = list(pool.map(lambda _: resolve("RETAIL", external), range(8)))
    assert {r.status_code for r in replies} == {200}
    ids = {r.json()["customerId"] for r in replies}
    assert len(ids) == 1
    customer = ids.pop()
    record = {"customerId": customer, "source": "RETAIL", "externalId": external}
    assert requests.get(f"{URL}/{customer}", timeout=5).json() == record
    assert resolve("RETAIL", external, create=False).json() == record
    assert resolve("SECOND", external).json()["customerId"] != customer


def test_future_terms_rejected_through_mobile(http):
    customer = 2_000_000_000 + uuid4().int % 100_000_000
    program = config.MOBILE_BFF + "/me/programs/1"
    future = {"customerId": customer, "tcsVersion": 99}
    assert http.post(program + "/opt-in", json=future, timeout=10).status_code == 409
    http.post(program + "/opt-in", json={**future, "tcsVersion": 1}, timeout=10).raise_for_status()
    assert http.post(program + "/tcs-acceptance", json=future, timeout=10).status_code == 409


def test_cif_is_lossless_and_legacy_member_keeps_its_key(http):
    cif = str(10**9 + uuid4().int % 10**8)
    http.post(config.MOBILE_BFF + "/me/programs/1/opt-in",
              json={"customerId": int(cif), "tcsVersion": 1}, timeout=10).raise_for_status()
    assert resolve("CIF", cif, create=False).json()["customerId"] == int(cif)
    assert resolve("CIF", cif).json()["customerId"] == int(cif)
    assert resolve("CIF", "00123").json()["customerId"] != resolve("CIF", "123").json()["customerId"]
    assert resolve("BRANCH", "C-00042").json()["customerId"] != resolve("BRANCH", "C-42").json()["customerId"]
    for source, value in [("", "123"), ("CIF", ""), ("CIF", 123), ("CIF", "123 "), ("CIF", "a" * 129)]:
        assert resolve(source, value).status_code == 400


def test_mapping_survives_core_restart():
    from conftest import _compose, _wait_healthy

    if config.ASSUME_RUNNING and os.getenv("E2E_ALLOW_RESTART") != "1":
        pytest.skip("requires the disposable E2E project")
    external = str(uuid4())
    first = resolve("RETAIL", external)
    first.raise_for_status()
    _compose("restart", "loyalty-core", timeout=60)
    _wait_healthy()
    assert resolve("RETAIL", external, create=False).json() == first.json()


def test_v1_cannot_address_an_opaque_identity(http):
    from test_full_flow import admin

    internal = resolve("RETAIL", str(uuid4())).json()["customerId"]
    assert internal < 0
    mobile = config.MOBILE_BFF
    assert http.post(mobile + "/me/programs/1/opt-in", json={"customerId": internal, "tcsVersion": 1},
                     timeout=5).status_code == 400
    assert http.get(mobile + "/me/programs", params={"customerId": internal}, timeout=5).status_code == 400
    assert http.post(mobile + "/redemptions", headers={"Idempotency-Key": str(uuid4())},
                     json={"customerId": internal, "programId": 1, "rewardId": 1}, timeout=5).status_code == 400
    admin(http, "GET", f"/members?customerId={internal}", checker=True, expected=400)


def test_v1_cannot_close_by_internal_key(bus):
    from test_full_flow import timestamp

    customer = resolve("RETAIL", str(uuid4())).json()["customerId"]
    event = {"eventId": str(uuid4()), "schemaVersion": 1, "occurredAt": timestamp(),
             "customerId": customer, "lifecycleType": "CUSTOMER_CLOSED"}
    topic = "loyalty.ingress.customer_lifecycle.v1"
    bus.produce_json(topic, str(customer), event)
    assert bus.await_message(topic + ".dlq", lambda item: item["eventId"] == event["eventId"],
                             timeout_s=10) == event


def test_late_closure_needs_review_and_an_independent_adjustment(http, bus):
    from test_full_flow import admin, decide, poll, timestamp

    customer = 10**9 + uuid4().int % 10**8
    http.post(config.MOBILE_BFF + "/me/programs/1/opt-in",
              json={"customerId": customer, "tcsVersion": 1}, timeout=10).raise_for_status()
    member = http.get(config.CORE + "/members/lookup", params={"programId": 1, "customerId": customer},
                      timeout=5).json()["memberId"]
    closed = timestamp()
    grant = http.post(config.CORE + "/ledger/earn", json={
        "programId": 1, "memberId": member, "earnSourceCode": "TOPUP", "sourceRef": f"{uuid4()}:1",
        "qualifyingDelta": 0, "redeemableDelta": 50, "currency": "USD", "occurredAt": timestamp(),
    }, timeout=5)
    grant.raise_for_status()
    bus.produce_json("loyalty.ingress.customer_lifecycle.v1", str(customer), {
        "eventId": str(uuid4()), "schemaVersion": 1, "occurredAt": closed,
        "customerId": customer, "lifecycleType": "CUSTOMER_CLOSED",
    })

    def reviews():
        cases = admin(http, "GET", "/approval-requests?status=REVIEW&type=CLOSURE_REVIEW", checker=True)
        return [case for case in cases if case["payload"]["memberId"] == member]

    def balance():
        return http.get(config.CORE + f"/members/{member}/programs/1/projection", timeout=5).json()["redeemableBalance"]

    case, = poll(reviews, bool, timeout_s=20, what="late closure review")
    assert case["payload"]["earnedEntryId"] == grant.json()["entryId"]
    proposal = http.post(config.ADMIN_BFF + "/approval-requests",
                         params={"userId": "e2e-maker", "roles": "loyalty-cs-maker"}, timeout=5,
                         json={"type": "ADJUSTMENT", "payload": {
                             "programId": 1, "memberId": member, "closureReviewId": case["requestId"],
                             "redeemableDelta": -50, "reason": "Closed before purchase"}})
    assert proposal.status_code == 201, proposal.text
    assert balance() == 50
    assert decide(http, proposal.json(), "APPROVED")["status"] == "APPLIED"
    assert balance() == 0 and reviews() == []
