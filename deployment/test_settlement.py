import tempfile
import unittest
from pathlib import Path

from settlement import Cases, compare


class SettlementTest(unittest.TestCase):
    def setUp(self):
        self.cutoff = "2026-12-19T00:00:00Z"
        self.sagas = [{"order": f"o{n}", "program": n, "source": f"r{n}", "currency": "USD",
                       "amount": 100, "points": 20, "status": "COMMITTED", "debit": 20,
                       "decision": "PAID", "holdStatus": "COMMITTED", "holdValid": True,
                       "heldUntil": "2026-12-18T23:59:00Z", "created": "2026-12-18T22:00:00Z"}
                      for n in (1, 2, 3)]
        self.bank = [{"order": s["order"], "currency": "USD", "amount": 100, "status": "PAID",
                      "booked": "2026-12-18T22:00:10Z"} for s in self.sagas]

    def test_three_mismatches_have_stable_ids_and_require_a_review(self):
        clean = compare("bank-b", "America/New_York", self.cutoff, self.sagas, self.bank)
        self.assertEqual([], clean["issues"])
        self.assertEqual([1, 2, 3], [row["program"] for row in clean["totals"]])
        self.sagas[0]["debit"] = None
        self.bank[1]["amount"] = 90
        self.sagas[2].update(status="RESERVED", holdStatus="RECONCILING", decision=None, debit=None)
        self.bank.pop()
        bad = compare("bank-b", "America/New_York", self.cutoff, self.sagas, self.bank)
        self.assertEqual(["MISSING_DEBIT", "VALUE_MISMATCH", "OVERDUE_HOLD"],
                         [item["reason"] for item in bad["issues"]])
        self.assertEqual("2026-12-18", bad["totals"][0]["day"])
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "cases.db"
            with Cases(db) as work:
                ids = work.capture(bad, "ops")
                self.assertEqual(ids, work.capture(bad, "ops"))
                with self.assertRaises(ValueError):
                    work.close(ids[0], "ops", clean, "bank statement and correction")
                with self.assertRaises(ValueError):
                    work.close(ids[0], "reviewer", bad, "still incorrect")
                with self.assertRaises(ValueError):
                    work.close(ids[0], "reviewer", clean, "same snapshot")
                work.close(ids[0], "reviewer", {**clean, "cutoff": "2026-12-19T00:00:01Z"}, "verified reversal")
            with Cases(db) as work:
                self.assertEqual(["OPEN", "CLOSED"], [r["state"] for r in work.history(ids[0])])
                self.assertEqual(ids, work.capture(bad, "ops"))
                self.assertEqual("CLOSED", work.history(ids[0])[-1]["state"])
                work.capture({**bad, "cutoff": "2026-12-19T00:00:02Z"}, "ops")
                self.assertEqual("OPEN", work.history(ids[0])[-1]["state"])

    def test_waiting_not_overdue_future_payment_and_duplicate_statement(self):
        self.sagas[0].update(status="RECONCILING", decision=None, holdStatus="RECONCILING", debit=None, heldUntil="2026-12-19T01:00:00Z")
        self.bank[0]["booked"] = "2026-12-19T00:00:01Z"
        result = compare("bank-b", "America/New_York", self.cutoff, self.sagas, self.bank)
        self.assertEqual(1, result["waiting"])
        self.assertEqual([], result["issues"])
        with self.assertRaises(ValueError):
            compare("bank-b", "America/New_York", self.cutoff, self.sagas, self.bank + [self.bank[-1]])

    def test_decline_requires_a_receipt_and_release_of_matching_hold(self):
        saga = self.sagas[0]
        saga.update(status="FAILED", decision="DECLINED", debit=None, holdStatus="RELEASED")
        self.bank[0]["status"] = "DECLINED"

        def reasons(rows):
            return [r["reason"] for r in compare("bank-b", "UTC", self.cutoff, self.sagas, rows)["issues"]]

        self.assertEqual([], reasons(self.bank))
        self.assertEqual(["MISSING_RECEIPT"], reasons(self.bank[1:]))
        saga.update(holdStatus="RECONCILING")
        self.assertEqual(["HOLD_MISMATCH"], reasons(self.bank))
        saga.update(holdStatus="RELEASED", holdValid=False)
        self.assertEqual(["HOLD_MISMATCH"], reasons(self.bank))
        saga.update(holdValid=True, decision="CANCELLED")
        self.assertEqual(["OUTCOME_MISMATCH"], reasons(self.bank))
        self.assertEqual([], reasons(self.bank[1:]))
        saga.update(status="RESERVED", decision=None, holdStatus=None, heldUntil=None)
        self.assertEqual(["MISSING_HOLD"], reasons(self.bank[1:]))

    def test_latest_open_observation_prevents_closing_from_stale_clean_snapshot(self):
        clean = compare("bank-b", "UTC", self.cutoff, self.sagas, self.bank)
        self.sagas[0]["debit"] = 1
        bad = compare("bank-b", "UTC", "2026-12-18T23:59:59Z", self.sagas, self.bank)
        with Cases(":memory:") as cases:
            key, = cases.capture(bad, "ops")
            cases.capture({**bad, "cutoff": "2026-12-19T00:00:02Z"}, "other")
            cases.capture(bad, "ops")
            self.assertEqual(["ops", "ops"], [r["actor"] for r in cases.history(key)])
            with self.assertRaises(ValueError):
                cases.close(key, "reviewer", clean, "earlier")
            cases.close(key, "reviewer", {**clean, "cutoff": "2026-12-19T00:00:03Z"}, "new")
            self.assertEqual(20, clean["settled"][0]["debit"])

    def test_orphan_hold_without_saga_or_statement_is_not_lost(self):
        hold = {"order": "orphan", "program": 2, "heldUntil": "2026-12-18T23:59:00Z",
                "created": "2026-12-18T23:58:00Z", "points": 12, "debit": None, "holdStatus": "RECONCILING"}
        bad = compare("bank-b", "UTC", self.cutoff, [], [], [hold])
        self.assertEqual(["OVERDUE_HOLD"], [r["reason"] for r in bad["issues"]])
        self.assertEqual([], bad["settled"])
        hold["heldUntil"] = "2026-12-19T00:01:00Z"
        upcoming = compare("bank-b", "UTC", self.cutoff, [], [], [hold])
        self.assertEqual((1, []), (upcoming["waiting"], upcoming["issues"]))
