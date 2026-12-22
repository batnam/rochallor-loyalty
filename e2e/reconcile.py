"""Read-only FIN-08 check on a settled, disposable Compose stack. Exit 1 on unexplained differences."""
import json
import sys

import requests

import config
from database import snapshot


def get(url):
    response = requests.get(url, timeout=5)
    response.raise_for_status()
    return response.json()


def compare_orders(sagas, holds, statement, fences=frozenset()):
    issues = []
    orders = {r["orderId"]: r for r in statement if r["customer"] != config.HUB_PROBE_CUSTOMER}
    reservations = {r["reservation_id"]: r for r in holds}
    for saga in sagas:
        sid, status = saga["saga_id"], saga["status"]
        success = status == "COMMITTED"
        pending = status == "RECONCILING"
        expected = [] if pending else ["RedemptionCompleted" if success else "RedemptionFailed"]
        if saga["events"] != expected or saga["keys"] != 1:
            issues.append(f"saga {sid} terminal event or idempotency key")
        hold = reservations.pop(saga["reservation_id"], None)
        if not hold:
            if status != "FAILED" or saga["reservation_id"] is not None:
                issues.append(f"saga {sid} missing reservation")
        else:
            expected_state = "RECONCILING" if pending else ("COMMITTED" if success else "RELEASED")
            if (hold["status"] != expected_state or hold["points"] != saga["point_cost"]
                    or any(hold[field] != saga[field] for field in ("reward_id", "program_id", "member_id"))):
                issues.append(f"saga {sid} reservation")
            if (hold["entry_id"] != saga["ledger_entry_id"]
                    or success != (hold["entry_id"] is not None)
                    or success and hold["delta"] != -saga["point_cost"]):
                issues.append(f"saga {sid} ledger debit")
        if saga["reward_type_code"] != "CASHBACK":
            if status not in ("COMMITTED", "RELEASED", "FAILED"):
                issues.append(f"saga {sid} unresolved fulfilment")
            continue
        order = saga["order_id"]
        bank = orders.pop(order, None)
        cancelled_without_hold = (status == "FAILED" and saga["payout_decision"] == "CANCELLED"
                                  and saga["reservation_id"] is None)
        if (order in fences) != cancelled_without_hold or (
                cancelled_without_hold and (saga["ledger_entry_id"] is not None or saga["payment_ref"] is not None)):
            issues.append(f"saga {sid} invalid pre-dispatch cancellation")
        if status == "FAILED" and saga["payout_decision"] in ("CANCELLED", None):
            if bank:
                issues.append(f"saga {sid} unexpected bank instruction")
            continue
        if not order or not bank:
            issues.append(f"saga {sid} missing bank instruction")
            continue
        if (bank["customer"] != saga["customer_id"] or bank["currency"] != saga["payout_currency"]
                or bank["amount"] != saga["payout_amount"] or bank["requests"] != 1):
            issues.append(f"saga {sid} instruction mismatch")
        if not pending and (bank["status"] != ("PAID" if success else "DECLINED")
                            or bank["status"] != saga["payout_decision"] or bank["ref"] != saga["payment_ref"]):
            issues.append(f"saga {sid} bank outcome")
    issues.extend(f"unmatched bank order {oid}" for oid in orders)
    issues.extend(f"unmatched reservation {rid}" for rid in reservations)
    return issues


def compare_entries(sagas, entries):
    issues = []
    paid = {s["saga_id"]: s for s in sagas
            if s["reward_type_code"] == "SWEEPSTAKES" and s["status"] == "COMMITTED"}
    for entry in entries:
        saga = paid.pop(entry["saga_id"], None)
        if (not saga or entry["settlement"] != "COMMITTED" or saga["external_ref"] != str(entry["entry_id"])
                or any(saga[key] != entry[key] for key in ("program_id", "member_id", "ledger_entry_id"))):
            issues.append(f"drawing entry {entry['entry_id']} missing matching debit")
    if paid or any(s["pending_drawing"] for s in sagas):
        issues.append("unsettled drawing delivery")
    return issues


def report(snapshot=snapshot):
    sagas = snapshot("redemption", """
        SELECT saga_id, status, reward_type_code, reward_id, member_id, program_id, point_cost,
               order_id, reservation_id, ledger_entry_id, customer_id, payout_amount, payout_currency,
               payout_decision, payment_ref, external_ref, drawing_params IS NOT NULL AS pending_drawing,
               (SELECT count(*) FROM redemption_idempotency k WHERE k.saga_id=s.saga_id) AS keys,
               ARRAY(SELECT event_type FROM outbox o WHERE o.payload::jsonb->>'redemptionId'=s.saga_id::text
                     ORDER BY o.id) AS events
        FROM redemption_saga s ORDER BY saga_id
    """)
    holds = snapshot("core", """
        SELECT r.reservation_id, r.member_id, r.program_id, r.reward_id, r.status, r.points,
               l.entry_id, l.redeemable_delta AS delta
        FROM point_reservation r LEFT JOIN point_ledger l ON l.source_ref='reservation-'||r.reservation_id
          AND l.entry_type='Redeemed' AND l.member_id=r.member_id AND l.program_id=r.program_id
    """)
    statement = get(config.PAYMENT_HUB + "/statement")
    # The bank owns its customer numbers. Compare the external pair via Core's reverse mapping.
    if any(row.get("source") for row in statement):
        identities = {(r["source"], r["external_id"]): r["customer_id"] for r in snapshot(
            "core", "SELECT source, external_id, customer_id FROM customer_identity")}
        for row in statement:
            if row.get("source"):
                row["customer"] = identities.get((row["source"], row["external_id"]))
    fences = snapshot("core", "SELECT substr(idempotency_key, 10) AS order_id FROM cashback_reservation_fence")
    issues = compare_orders(sagas, holds, statement, {f["order_id"] for f in fences})
    entries = snapshot("campaign", """
        SELECT e.entry_id, e.saga_id, e.member_id, d.program_id, e.ledger_entry_id, e.settlement
          FROM drawing_entry e JOIN drawing d USING (drawing_id) WHERE e.settlement <> 'CANCELLED'
    """)
    issues.extend(compare_entries(sagas, entries))
    stock = snapshot("redemption", """
        SELECT i.reward_id FROM reward_inventory i LEFT JOIN redemption_saga s
          ON s.reward_id=i.reward_id AND s.status IN ('RESERVED','RECONCILING','FULFILLING','COMMITTED')
        GROUP BY i.reward_id HAVING i.remaining <> i.total - count(s.saga_id)
    """)
    issues.extend(f"reward {row['reward_id']} inventory" for row in stock)
    members = snapshot("core", """
        WITH balances AS (
            SELECT m.member_id, m.program_id, m.redeemable_balance,
                   coalesce(sum(l.redeemable_delta),0) AS booked,
                   coalesce(sum(l.qualifying_delta) FILTER (WHERE coalesce(l.occurred_at,l.created_at) >=
                       CASE p.qualifying_metric WHEN 'CALENDAR_YEAR' THEN date_trunc('year',now(),
                         coalesce((SELECT business_zone FROM deployment_identity), 'UTC'))
                         WHEN 'ROLLING_12_MONTHS' THEN now()-interval '12 months'
                         ELSE '-infinity'::timestamptz END),0) AS qualifying
            FROM member m JOIN program p USING(program_id)
            LEFT JOIN point_ledger l ON l.member_id=m.member_id AND l.program_id=m.program_id
            GROUP BY m.member_id,p.qualifying_metric)
        SELECT b.*, (SELECT tier_code FROM tier t WHERE t.program_id=b.program_id
                      AND t.qualifying_threshold<=b.qualifying ORDER BY t.ordinal DESC LIMIT 1) AS tier,
               booked - (SELECT coalesce(sum(points),0) FROM point_reservation r WHERE r.member_id=b.member_id
                         AND (status='RECONCILING' OR (status='HELD' AND held_until>now())))
                      - (SELECT coalesce(sum(free),0) FROM free_cohorts(b.member_id, now())
                         WHERE expires_at <= now()) AS available
        FROM balances b ORDER BY member_id
    """)
    for row in members:
        mid, pid = row["member_id"], row["program_id"]
        view = get(f"{config.CORE}/members/{mid}/programs/{pid}/projection")
        if (row["booked"] != row["redeemable_balance"] or row["booked"] != view["redeemableBalance"]
                or row["available"] != view["effectiveRedeemableBalance"]
                or row["qualifying"] != view["qualifyingBalance"] or row["tier"] != view["tierCode"]):
            issues.append(f"member {mid} balance or tier")
    for service in ("core", "redemption", "earning", "campaign"):
        if snapshot(service, "SELECT id FROM outbox WHERE status <> 'SENT' LIMIT 1"):
            issues.append(f"{service} outbox backlog")
        if snapshot(service, f"""
            SELECT audit_id FROM (
                SELECT audit_id, prev_hash, lag(row_hash) OVER (ORDER BY audit_id) AS previous
                FROM {service}_audit_log
            ) chain WHERE nullif(prev_hash, '') IS DISTINCT FROM previous LIMIT 1
        """):
            issues.append(f"{service} audit chain discontinuity")
    deliveries = snapshot("earning", "SELECT event_id, program_id, member_id, pending_request IS NOT NULL AS pending FROM idempotency_key")
    receipts = snapshot("core", "SELECT event_id, program_id, member_id FROM payment_earn")
    if any(row["pending"] for row in deliveries):
        issues.append("undelivered earn request")
    def targets(rows):
        return sorted((r["event_id"], r["program_id"], r["member_id"]) for r in rows)

    if targets(deliveries) != targets(receipts):
        issues.append("earn keys and Core receipts differ")
    decisions = snapshot("earning", "SELECT event_id FROM earn_event_log WHERE resolution='NO_ELIGIBLE_MEMBERS'")
    no_targets = snapshot("core", "SELECT event_id FROM payment_without_target")
    if {r["event_id"] for r in decisions} != {r["event_id"] for r in no_targets}:
        issues.append("missing no-target decision")
    if snapshot("earning", """
        SELECT event_id FROM earn_event_log WHERE resolution IS NULL
            OR resolution NOT IN ('TARGETS','NO_ELIGIBLE_MEMBERS') LIMIT 1
    """):
        issues.append("unresolved earn source")
    if snapshot("core", "SELECT id FROM payment_refund WHERE status IN ('WAITING','REVIEW') LIMIT 1"):
        issues.append("outstanding refund")
    if snapshot("core", """
        SELECT entry_id FROM point_ledger l WHERE entry_type='Redeemed'
        AND NOT EXISTS (SELECT 1 FROM point_reservation r WHERE l.source_ref='reservation-'||r.reservation_id
                        AND l.member_id=r.member_id AND l.program_id=r.program_id) LIMIT 1
    """):
        issues.append("unmatched redemption debit")
    cases = get(config.REDEMPTION + "/reconciliation/cashback")
    if {c["redemptionId"] for c in cases if c["manualReview"]} != {
            s["saga_id"] for s in sagas if s["status"] in ("RECONCILING", "RESERVED")}:
        issues.append("untracked pending orders")
    return {"members": len(members), "sagas": len(sagas), "reservations": len(holds),
            "earnReceipts": len(receipts),
            "orders": sum(r["customer"] != config.HUB_PROBE_CUSTOMER for r in statement),
            "paymentsOps": cases, "voucherOps": get(config.REDEMPTION + "/reconciliation/vouchers"),
            "refunds": snapshot("core", """
                SELECT status,reason,conflicting_replay,count(*) FROM payment_refund
                GROUP BY status,reason,conflicting_replay ORDER BY status,reason,conflicting_replay
            """), "issues": issues}


if __name__ == "__main__":
    result = report()
    print(json.dumps(result, indent=2))
    sys.exit(bool(result["issues"]))
