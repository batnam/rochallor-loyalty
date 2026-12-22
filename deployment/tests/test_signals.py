import unittest
from deployment.monitoring.signals import LIMITS, alerts


class AlertTest(unittest.TestCase):
    def test_every_alarm_routes_and_clears_at_the_expected_threshold(self):
        baseline = dict.fromkeys(LIMITS, 0)
        self.assertEqual(alerts(baseline), [])
        for name, (threshold, owner) in LIMITS.items():
            self.assertEqual(alerts({**baseline, name: threshold - 1}), [])
            event, = alerts({**baseline, name: threshold})
            self.assertEqual((event["owner"], event["signal"]), (owner, name))
        with self.assertRaises(ValueError):
            alerts({})
