"""Negative controls for FIN-08. No changes are made to actual saga, ledger or statement rows."""
from reconcile import compare_entries, compare_orders


def test_only_one_matching_settled_entry_per_paid_drawing_saga():
    saga = dict(saga_id=7, member_id=15, program_id=2, ledger_entry_id=9, status="COMMITTED",
                reward_type_code="SWEEPSTAKES", external_ref="33", pending_drawing=False)
    entry = dict(saga_id=7, member_id=15, program_id=2, ledger_entry_id=9, settlement="COMMITTED", entry_id=33)
    assert compare_entries([saga], [entry]) == []
    assert compare_entries([saga], [])
    assert compare_entries([], [entry])
    assert compare_entries([saga], [entry, entry])
    for change in ({"program_id": 1}, {"settlement": "PENDING"}, {"ledger_entry_id": 11}, {"entry_id": 1}):
        assert compare_entries([saga], [{**entry, **change}])


def test_detects_corrupt_instruction_missing_debit_and_lost_event():
    saga = dict(saga_id=1, status="COMMITTED", reward_type_code="CASHBACK", reward_id=2, member_id=3,
                program_id=1, point_cost=100, order_id="order", reservation_id=4, ledger_entry_id=5,
                customer_id=6, payout_amount=5000, payout_currency="VND", payout_decision="PAID",
                payment_ref="ref", events=["RedemptionCompleted"], keys=1)
    hold = dict(reservation_id=4, member_id=3, program_id=1, reward_id=2, points=100, status="COMMITTED",
                entry_id=5, delta=-100)
    bank = dict(orderId="order", customer=6, amount=5000, currency="VND", requests=1, status="PAID", ref="ref")
    assert compare_orders([saga], [hold], [bank]) == []
    assert compare_orders([{**saga, "events": []}], [{**hold, "entry_id": None}], [{**bank, "amount": 5001}]) == [
        "saga 1 terminal event or idempotency key", "saga 1 ledger debit", "saga 1 instruction mismatch"]
    assert compare_orders([], [hold], [bank]) == ["unmatched bank order order", "unmatched reservation 4"]


def test_missing_saga_export_keeps_orphan_but_matches_hold_by_order_after_crash(monkeypatch):
    import config
    import settlement_export

    hold = dict(reservation_id=14, program_id=2, member_id=8, reward_id=3, status="RECONCILING",
                points=20, debit=None, held_until="2026-01-01T00:10:00Z", created_at="2026-01-01T00:00:00Z",
                idempotency_key="cashback:missing")
    rows = iter([[{"bank_id": "bank-b", "business_zone": "UTC"}],
                 [dict(order=order, reservation_id=None, member_id=8, reward_id=3, program=2, points=20,
                       unsubmitted=True) for order in ("in-flight", "cancelled", "sent")],
                 [hold, {**hold, "reservation_id": 15, "idempotency_key": "cashback:in-flight"}],
                 [dict(key="cashback:" + order, created=hold["created_at"]) for order in ("cancelled", "sent")]])
    monkeypatch.setattr(settlement_export, "snapshot", lambda *_: next(rows))
    monkeypatch.setattr(settlement_export, "get", lambda url: [
        {"customer": config.HUB_PROBE_CUSTOMER, "orderId": "probe"},
        {"customer": 13, "orderId": "sent"}] if url.endswith("/statement")
        else [{"order": "probe"}])
    result = settlement_export.capture("bank-b", "UTC")
    assert result["sagas"][0]["holdValid"]
    assert result["sagas"][0]["heldUntil"] == hold["held_until"]
    assert result["sagas"][0].get("fence") is None
    assert result["sagas"][1]["fence"]["key"] == "cashback:cancelled"
    assert result["sagas"][1]["holdStatus"] is None
    assert result["sagas"][1]["unsubmitted"]
    assert not result["sagas"][2]["unsubmitted"]
    assert result["statement"] == []
    assert [row["order"] for row in result["unmatchedHolds"]] == ["missing"]
    assert "member_id" not in str(result)


def test_cancellation_without_hold_requires_a_fence_and_no_ledger_entry():
    saga = dict(saga_id=10, status="FAILED", reward_type_code="CASHBACK", order_id="missing",
                reservation_id=None, ledger_entry_id=None, payout_decision="CANCELLED",
                payment_ref=None, events=["RedemptionFailed"], keys=1)
    assert compare_orders([saga], [], [])
    assert not compare_orders([saga], [], [], {"missing"})
    assert compare_orders([{**saga, "ledger_entry_id": 2}], [], [], {"missing"})
    assert compare_orders([{**saga, "payment_ref": "paid"}], [], [], {"missing"})
    assert compare_orders([saga], [], [{"orderId": "missing", "customer": 1}], {"missing"})
