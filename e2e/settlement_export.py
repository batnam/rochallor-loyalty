"""Export the isolated lab stack after writers stop. No customer data or raw tokens."""
import argparse
import json
from datetime import datetime, timezone

import config
from database import snapshot
from reconcile import get


def capture(bank, zone):
    if snapshot("core", "SELECT bank_id, business_zone FROM deployment_identity") != [
            {"bank_id": bank, "business_zone": zone}]:
        raise ValueError("settlement bank and zone must match Core")
    orders = snapshot("redemption", """
        SELECT order_id AS "order", saga_id AS source, program_id AS program, payout_currency AS currency,
               payout_amount AS amount, point_cost AS points, status, reservation_id, created_at AS created,
               member_id, reward_id, payout_decision AS decision,
               (reservation_id IS NULL AND payment_ref IS NULL AND external_ref IS NULL
                AND ledger_entry_id IS NULL AND failure_reason='CANCELLED_BEFORE_PAYOUT') AS unsubmitted
        FROM redemption_saga WHERE order_id IS NOT NULL AND reward_type_code='CASHBACK'
          AND NOT (status='FAILED' AND reservation_id IS NULL
                   AND payout_decision IS NULL AND payment_ref IS NULL AND external_ref IS NULL
                   AND ledger_entry_id IS NULL AND failure_reason IS DISTINCT FROM 'CANCELLED_BEFORE_PAYOUT')
    """)
    holds = snapshot("core", """
        SELECT r.reservation_id, r.held_until, r.created_at, r.status, r.member_id, r.program_id, r.reward_id,
               r.points, r.idempotency_key, -l.redeemable_delta AS debit
        FROM point_reservation r LEFT JOIN point_ledger l
          ON l.source_ref='reservation-'||r.reservation_id AND l.entry_type='Redeemed'
          AND l.member_id=r.member_id AND l.program_id=r.program_id
    """)
    fences = {row["key"]: row for row in snapshot("core", """
        SELECT idempotency_key AS key, created_at AS created FROM cashback_reservation_fence
    """)}
    instructions = get(config.PAYMENT_HUB + "/statement")
    submitted = {row["orderId"] for row in instructions}
    reservations = {row["reservation_id"]: row for row in holds}
    by_order = {row["idempotency_key"]: row for row in holds if row["idempotency_key"]}
    matched = set()
    for order in orders:
        rid = order.pop("reservation_id")
        key = "cashback:" + order["order"]
        if key in fences:
            order["fence"] = fences[key]
            order["unsubmitted"] = order["unsubmitted"] and order["order"] not in submitted
        hold = reservations.get(rid) if rid is not None else by_order.get(key)
        member, reward = order.pop("member_id"), order.pop("reward_id")
        valid = bool(hold and (hold["idempotency_key"], hold["member_id"], hold["program_id"], hold["reward_id"],
                               hold["points"]) == (key, member, order["program"], reward, order["points"]))
        if valid:
            matched.add(hold["reservation_id"])
        hold = hold or {}
        order.update(debit=hold.get("debit"), heldUntil=hold.get("held_until"), holdValid=valid,
                     holdStatus=hold.get("status"))
    unmatched = [{"order": key.removeprefix("cashback:"), "program": hold["program_id"],
                  "created": hold["created_at"], "heldUntil": hold["held_until"], "holdStatus": hold["status"],
                  "points": hold["points"], "debit": hold["debit"]}
                 for key, hold in by_order.items()
                 if key.startswith("cashback:") and hold["reservation_id"] not in matched]
    probe = {row["orderId"] for row in instructions if row["customer"] == config.HUB_PROBE_CUSTOMER}
    statement = [row for row in get(config.PAYMENT_HUB + "/settlements") if row["order"] not in probe]
    if any(not row["booked"] for row in statement):
        raise ValueError("bank extract lacks a booking time")
    return {"bank": bank, "zone": zone, "sagas": orders, "statement": statement,
            "unmatchedHolds": unmatched, "cutoff": datetime.now(timezone.utc).isoformat()}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bank", required=True)
    parser.add_argument("--zone", required=True)
    args = parser.parse_args()
    print(json.dumps(capture(args.bank, args.zone), indent=2))
