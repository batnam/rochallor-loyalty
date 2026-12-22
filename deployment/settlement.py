"""Compare frozen, non-PII lab extracts. This tool never adjusts money or points."""
import argparse
import json
import sqlite3
from collections import defaultdict
from datetime import datetime
from pathlib import Path
from uuid import NAMESPACE_URL, uuid5
from zoneinfo import ZoneInfo


def instant(value):
    result = datetime.fromisoformat(value)
    if result.utcoffset() is None:
        raise ValueError("a settlement timestamp must include an offset")
    return result


def indexed(rows, field, cutoff):
    result = {}
    for row in rows:
        if instant(row[field]) > cutoff:
            continue
        key = row["order"]
        if not key or key in result:
            raise ValueError("missing or duplicate order")
        if type(row["amount"]) is not int or row["amount"] <= 0:
            raise ValueError("expected positive integer minor units")
        result[key] = row
    return result


def compare(bank, zone, cutoff, sagas, statement, unmatchedHolds=()):
    """Inputs are as-of snapshots. Bucket both sides by the program's order creation day."""
    end = instant(cutoff)
    local = ZoneInfo(zone)
    orders = indexed(sagas, "created", end)
    booked = indexed(statement, "booked", end)
    groups = defaultdict(lambda: {"paid": 0, "paidMinor": 0, "committed": 0, "committedMinor": 0,
                                  "expectedPoints": 0, "debitedPoints": 0})
    issues, settled = [], []
    waiting = 0
    for key in sorted(orders.keys() | booked.keys()):
        saga, receipt = orders.get(key), booked.get(key)
        data = saga or receipt
        day = instant(data.get("created") or data["booked"]).astimezone(local).date().isoformat()
        program = data.get("program")
        source = data.get("source", key)
        paid = receipt and receipt["status"] == "PAID"
        if paid:
            total = groups[day, program, receipt["currency"]]
            total["paid"] += 1
            total["paidMinor"] += receipt["amount"]
        if saga:
            total = groups[day, program, saga["currency"]]
            if saga["status"] == "COMMITTED":
                total["committed"] += 1
                total["committedMinor"] += saga["amount"]
                total["expectedPoints"] += saga["points"]
            total["debitedPoints"] += saga["debit"] or 0
        reason = None
        if not saga:
            reason = "UNMATCHED_ORDER"
        elif receipt and (saga["currency"], saga["amount"]) != (receipt["currency"], receipt["amount"]):
            reason = "VALUE_MISMATCH"
        elif not saga["holdStatus"] or not saga["heldUntil"]:
            fence = saga.get("fence") or {}
            if not (saga["status"] == "FAILED" and saga["decision"] == "CANCELLED"
                    and saga.get("unsubmitted") is True and receipt is None and saga["debit"] is None
                    and saga["holdStatus"] is None and saga["heldUntil"] is None and saga["holdValid"] is False
                    and fence.get("key") == "cashback:" + key and fence.get("created")
                    and instant(saga["created"]) <= instant(fence["created"]) <= end):
                reason = "MISSING_HOLD"
        elif saga.get("fence"):
            reason = "HOLD_MISMATCH"
        elif not saga["holdValid"]:
            reason = "HOLD_MISMATCH"
        elif saga["status"] in ("RESERVED", "RECONCILING", "FULFILLING"):
            if instant(saga["heldUntil"]) > end:
                waiting += 1
                continue
            reason = "OVERDUE_HOLD"
        elif saga["status"] not in ("FAILED", "RELEASED", "COMMITTED"):
            reason = "UNKNOWN_STATUS"
        elif saga["holdStatus"] != ("COMMITTED" if saga["status"] == "COMMITTED" else "RELEASED"):
            reason = "HOLD_MISMATCH"
        elif not receipt and saga["decision"] != "CANCELLED":
            reason = "MISSING_RECEIPT"
        elif (saga["decision"] not in ("PAID", "DECLINED", "CANCELLED")
              or (receipt["status"] if receipt else "CANCELLED") != saga["decision"]
              or receipt and saga["decision"] == "CANCELLED"):
            reason = "OUTCOME_MISMATCH"
        elif paid and not saga["debit"]:
            reason = "MISSING_DEBIT"
        elif bool(paid) != (saga["status"] == "COMMITTED"):
            reason = "OUTCOME_MISMATCH"
        elif (saga["debit"] or 0) != (saga["points"] if paid else 0):
            reason = "POINTS_MISMATCH"
        scope = {"day": day, "order": key, "program": program, "source": source}
        if saga and saga.get("fence"):
            scope.update(fence=saga["fence"], unsubmitted=saga.get("unsubmitted"))
        scope.update(expectedMinor=saga and saga["amount"], bookedMinor=receipt and receipt["amount"],
                     currency=data["currency"], bankCurrency=receipt and receipt["currency"],
                     points=saga and saga["points"], debit=saga and saga["debit"],
                     decision=saga and saga["decision"], holdStatus=saga and saga["holdStatus"],
                     confirmation=receipt and receipt["status"])
        if reason:
            identifier = str(uuid5(NAMESPACE_URL, json.dumps([bank, program, key, reason])))
            issues.append({**scope, "id": identifier, "reason": reason})
        else:
            settled.append(scope)
    for hold in unmatchedHolds:
        if instant(hold["created"]) > end:
            continue
        pending = hold["holdStatus"] in ("HELD", "RECONCILING")
        if pending and instant(hold["heldUntil"]) > end:
            waiting += 1
            continue
        reason = "OVERDUE_HOLD" if pending else "MISSING_SAGA"
        key = [bank, hold["program"], hold["order"], reason]
        issues.append({**hold, "id": str(uuid5(NAMESPACE_URL, json.dumps(key))), "reason": reason,
                       "source": None, "day": instant(hold["created"]).astimezone(local).date().isoformat()})
    totals = [{"day": d, "program": p, "currency": c, **v}
              for (d, p, c), v in sorted(groups.items(), key=lambda item: (item[0][0], item[0][1] or 0, item[0][2]))]
    return {"bank": bank, "zone": zone, "cutoff": cutoff, "totals": totals,
            "waiting": waiting, "issues": issues, "settled": settled}


class Cases:
    def __init__(self, path):
        self.db = sqlite3.connect(path)
        self.db.row_factory = sqlite3.Row
        self.db.execute("""CREATE TABLE IF NOT EXISTS event(
            seq INTEGER PRIMARY KEY, id TEXT, state TEXT, actor TEXT, payload TEXT,
            recorded TEXT DEFAULT CURRENT_TIMESTAMP)""")
        self.db.execute("CREATE INDEX IF NOT EXISTS case_events ON event(id,seq)")

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.db.close()

    def history(self, identifier):
        return [dict(r) for r in self.db.execute("SELECT * FROM event WHERE id=? ORDER BY seq", (identifier,))]

    def capture(self, report, owner):
        if not owner.strip():
            raise ValueError("owner required")
        ids = []
        with self.db:
            self.db.execute("BEGIN IMMEDIATE")
            for issue in report["issues"]:
                key = issue["id"]
                history = self.history(key)
                ids.append(key)
                last = history[-1] if history else None
                if last and instant(report["cutoff"]) <= instant(json.loads(last["payload"])["cutoff"]):
                    continue
                assigned = last["actor"] if last and last["state"] == "OPEN" else owner
                evidence = {"bank": report["bank"], "cutoff": report["cutoff"], **issue}
                self.db.execute("INSERT INTO event(id,state,actor,payload) VALUES (?,'OPEN',?,?)",
                                (key, assigned, json.dumps(evidence)))
        return ids

    def close(self, identifier, reviewer, report, evidence):
        with self.db:
            self.db.execute("BEGIN IMMEDIATE")
            history = self.history(identifier)
            if not history or history[-1]["state"] != "OPEN" or not evidence.strip() or not reviewer.strip():
                raise ValueError("open case, reviewer and evidence required")
            last = history[-1]
            before = json.loads(last["payload"])
            if last["actor"].strip().casefold() == reviewer.strip().casefold():
                raise ValueError("independent reviewer required")
            matches = [row for row in report["settled"] if row["order"] == before["order"]
                       and (before["program"] is None or row["program"] == before["program"]
                            and before["source"] in (None, row["source"]))]
            if (before["bank"] != report["bank"] or instant(report["cutoff"]) <= instant(before["cutoff"])
                    or any(item["order"] == before["order"] for item in report["issues"])
                    or len(matches) != 1):
                raise ValueError("matching clean result required")
            after = {"settled": matches[0], "cutoff": report["cutoff"], "evidence": evidence}
            self.db.execute("INSERT INTO event(id,state,actor,payload) VALUES (?,'CLOSED',?,?)",
                            (identifier, reviewer, json.dumps(after)))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("--cases", required=True)
    parser.add_argument("--owner", required=True)
    parser.add_argument("--close", metavar="CASE_ID")
    parser.add_argument("--evidence", default="")
    args = parser.parse_args()
    result = compare(**json.loads(args.snapshot.read_text()))
    with Cases(args.cases) as cases:
        if args.close:
            cases.close(args.close, args.owner, result, args.evidence)
        else:
            cases.capture(result, args.owner)
    print(json.dumps(result, indent=2, sort_keys=True))
    raise SystemExit(int(bool(result["issues"])))
