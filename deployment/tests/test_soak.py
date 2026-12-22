import json
import subprocess
import sys
import unittest
from pathlib import Path


class SoakTest(unittest.TestCase):
    def test_day_plan_requires_no_broker_and_cannot_start_load(self):
        script = Path(__file__).resolve().parents[1] / "performance/soak.py"
        plan = subprocess.check_output([sys.executable, script, "--seconds", "86400"], text=True, timeout=5)
        self.assertEqual(json.loads(plan), {"execute": False, "seconds": 86400, "customers": 20000,
                                           "events": 8640000, "grants": 12960000, "maxPerCustomer": 432})

    def test_receipts_cannot_cancel_out_duplicates_or_a_wrong_program(self):
        from deployment.performance.soak import Receipts
        samples = Receipts("r", 2)
        samples.sent(0, 1)
        samples.sent(1, 1)
        receipt = {"sourceEventId": "r-1", "programId": 2, "totalRedeemableDelta": 1, "totalQualifyingDelta": 1}
        samples.observe(receipt, 2)
        samples.observe(receipt, 3)
        samples.observe({**receipt, "sourceEventId": "r-0"}, 4)
        self.assertEqual(samples.summary()["missing"], 2)
        self.assertEqual(samples.summary()["duplicates"], 1)
        self.assertEqual(samples.summary()["invalid"], 1)
        samples.observe({**receipt, "programId": 1}, 8)
        samples.observe({**receipt, "programId": 1, "sourceEventId": "r-0"}, 12)
        self.assertEqual(samples.summary()["missing"], 0)
        self.assertEqual(samples.summary()["p95ms"], 11000)
        self.assertFalse(samples.passed())

    def test_out_of_order_completions_retain_original_latency(self):
        from deployment.performance.soak import Receipts
        samples = Receipts("run", 2)
        samples.sent(0, 0)
        samples.sent(1, 1)
        for index, program, when in [(1, 2, 2), (0, 1, 4), (1, 1, 8)]:
            samples.observe(dict(sourceEventId=f"run-{index}", programId=program,
                                 totalRedeemableDelta=1, totalQualifyingDelta=1), when)
        self.assertEqual(samples.summary()["p99ms"], 7000)
        self.assertTrue(samples.passed())
