"""Negative controls for FIN-08. No changes are made to actual saga, ledger or statement rows."""
from reconcile import compare_orders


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
                 [dict(order="in-flight", reservation_id=None, member_id=8, reward_id=3, program=2, points=20)],
                 [hold, {**hold, "reservation_id": 15, "idempotency_key": "cashback:in-flight"}]])
    monkeypatch.setattr(settlement_export, "snapshot", lambda *_: next(rows))
    monkeypatch.setattr(settlement_export, "get", lambda url: [
        {"customer": config.HUB_PROBE_CUSTOMER, "orderId": "probe"}] if url.endswith("/statement")
        else [{"order": "probe"}])
    result = settlement_export.capture("bank-b", "UTC")
    assert result["sagas"][0]["holdValid"]
    assert result["sagas"][0]["heldUntil"] == hold["held_until"]
    assert result["statement"] == []
    assert [row["order"] for row in result["unmatchedHolds"]] == ["missing"]
    assert "member_id" not in str(result)
